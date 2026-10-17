package eu.kanade.tachiyomi.core.translate.provider.opus

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * ONNX Runtime wrapper for OPUS-MT inference. Owns one encoder and one
 * decoder session, loaded eagerly on construction.
 *
 * Decoder protocol follows the **merged decoder** export convention from
 * Xenova's HuggingFace mirrors:
 *
 *   Inputs:
 *     input_ids                            : (batch, seq) int64
 *     encoder_attention_mask               : (batch, enc_seq) int64
 *     encoder_hidden_states                : (batch, enc_seq, hidden) float32
 *     use_cache_branch                     : (1,) bool
 *     past_key_values.N.decoder.{key,value}: (batch, heads, past_len, head_dim) float32
 *     past_key_values.N.encoder.{key,value}: (batch, heads, enc_seq, head_dim) float32
 *
 *   Outputs:
 *     logits                               : (batch, seq, vocab) float32
 *     present.N.decoder.{key,value}        : updated decoder cache
 *     present.N.encoder.{key,value}        : passthrough encoder cache
 *
 * On the first step `use_cache_branch=false`, all `past_*` inputs are zero-
 * sized tensors, and `input_ids` is the full prompt (just decoder_start_id).
 * On subsequent steps `use_cache_branch=true`, `input_ids` is only the most
 * recently generated token, and `past_key_values` is the updated cache.
 *
 * Greedy decode runs argmax over the last position's logits each step, stops
 * at EOS or [maxTokens].
 */
internal class OpusInferenceEngine private constructor(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val decoder: OrtSession,
    private val tokenizer: OpusTokenizer,
    private val numLayers: Int,
    private val numHeads: Int,
    private val headDim: Int,
) : AutoCloseable {

    private val inferenceMutex = Mutex()

    fun translate(text: String, maxTokens: Int = 256): String = runBlocking {
        // ONNX Runtime sessions are nominally thread-safe but the merged
        // decoder's If-branch state appears to corrupt under concurrent calls
        // from the parallel cluster-translation coroutines. Serialize all
        // inference through this engine so only one decode loop runs at a
        // time.
        inferenceMutex.withLock { translateInternal(text, maxTokens) }
    }

    private fun translateInternal(text: String, maxTokens: Int): String {
        if (text.isBlank()) return text
        val srcIds = tokenizer.encode(text)
        val unkCount = srcIds.count { it == tokenizer.unkId }
        val subwords = srcIds.map { id -> tokenizer.tokenFor(id) }
        tlog(TAG) {
            "encode: ${srcIds.size} tokens (unk=$unkCount) for input «$text»\n" +
                "  ids=${srcIds.toList()}\n" +
                "  subwords=$subwords"
        }

        // ─── Encoder ─────────────────────────────────────────────────────
        val srcLen = srcIds.size
        val encInputIds = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(LongArray(srcLen) { srcIds[it].toLong() }),
            longArrayOf(1, srcLen.toLong()),
        )
        val encAttn = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(LongArray(srcLen) { 1L }),
            longArrayOf(1, srcLen.toLong()),
        )

        val encOutputs = encoder.run(
            mapOf(
                "input_ids" to encInputIds,
                "attention_mask" to encAttn,
            ),
        )
        val encHidden = encOutputs.get(0) as OnnxTensor // (1, srcLen, hidden)
        val hiddenShape = encHidden.info.shape
        tlog(TAG) { "encoder output[0] shape=${hiddenShape.joinToString(",")}" }
        val hiddenSize = hiddenShape[hiddenShape.size - 1].toInt()

        // We'll pass `encAttn` through repeatedly to the decoder; it stays
        // alive until the loop ends.

        // ─── Decoder loop ────────────────────────────────────────────────
        // Key insight from output-shape logging: the merged decoder's
        // use_cache_branch=true path does NOT pass through encoder K/V
        // correctly — present.N.encoder.* on step 1+ has malformed shape
        // (0,8,1,64). The intent is that the encoder cache is computed once
        // on step 0 and the caller keeps using that same set for every later
        // step. We therefore pin step 0's Result as the encoder source for
        // the entire loop, and only swap the decoder cache between steps.
        val outIds = ArrayList<Int>(64)
        var nextTokenId: Int = tokenizer.padId // MarianMT decoder_start_token_id = pad
        var encoderCacheResult: OrtSession.Result? = null // pinned, step 0's outputs
        var prevDecResult: OrtSession.Result? = null // most recent step's outputs
        val zeroPasts = mutableListOf<OnnxTensor>() // step 0 placeholders

        try {
            for (step in 0 until maxTokens) {
                val inputIdsTensor = OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(longArrayOf(nextTokenId.toLong())),
                    longArrayOf(1, 1),
                )
                val useCacheTensor = OnnxTensor.createTensor(
                    env,
                    java.nio.ByteBuffer.allocateDirect(1).put(0, if (step == 0) 0.toByte() else 1.toByte()),
                    longArrayOf(1),
                    OnnxJavaType.BOOL,
                )

                val inputs = HashMap<String, OnnxTensor>()
                inputs["input_ids"] = inputIdsTensor
                inputs["encoder_attention_mask"] = encAttn
                inputs["encoder_hidden_states"] = encHidden
                inputs["use_cache_branch"] = useCacheTensor

                for (layer in 0 until numLayers) {
                    val decKeyName = "past_key_values.$layer.decoder.key"
                    val decValName = "past_key_values.$layer.decoder.value"
                    val encKeyName = "past_key_values.$layer.encoder.key"
                    val encValName = "past_key_values.$layer.encoder.value"

                    if (step == 0) {
                        // All zero-length past. use_cache_branch=false → ignored.
                        inputs[decKeyName] = emptyKvTensor(0).also(zeroPasts::add)
                        inputs[decValName] = emptyKvTensor(0).also(zeroPasts::add)
                        inputs[encKeyName] = emptyKvTensor(0).also(zeroPasts::add)
                        inputs[encValName] = emptyKvTensor(0).also(zeroPasts::add)
                    } else {
                        // Decoder cache from MOST RECENT step.
                        inputs[decKeyName] = lookupTensor(prevDecResult!!, "present.$layer.decoder.key")
                        inputs[decValName] = lookupTensor(prevDecResult!!, "present.$layer.decoder.value")
                        // Encoder cache from STEP 0 (pinned). The merged
                        // decoder's "true" branch reuses these.
                        inputs[encKeyName] = lookupTensor(encoderCacheResult!!, "present.$layer.encoder.key")
                        inputs[encValName] = lookupTensor(encoderCacheResult!!, "present.$layer.encoder.value")
                    }
                }

                if (step == 0) {
                    tlog(TAG) { "step 0 decoder inputs we are passing:" }
                    for ((name, tensor) in inputs) {
                        tlog(TAG) { "  $name: shape=${tensor.info.shape.joinToString(",")}" }
                    }
                }

                val decOutputs = decoder.run(inputs)

                val logitsTensor = decOutputs.get("logits").orElseThrow {
                    IllegalStateException("decoder has no 'logits' output")
                } as OnnxTensor
                val logits = readLogits(logitsTensor)
                // MarianMT suppresses the pad token during generation
                // (config ships bad_words_ids=[[pad]], and HF forces its logit
                // to -inf). The raw ONNX graph does NOT apply this, and Marian
                // zeroes the pad embedding row + bias, so pad's logit is exactly
                // 0.0 — which beats every real token whenever the distribution
                // is diffuse (i.e. long inputs). Mask it ourselves before argmax
                // or the decode collapses to immediate pad-emission.
                logits[tokenizer.padId] = Float.NEGATIVE_INFINITY
                // Block repeating n-grams. Greedy decoding degenerates into loops
                // ("the Holy Spirit, the Holy Spirit, …") on garbled / out-of-
                // distribution input; forbidding any token that would re-create an
                // already-emitted n-gram is the standard cure (HF
                // no_repeat_ngram_size). seq = [decoder_start] + tokens so far.
                if (outIds.size >= NO_REPEAT_NGRAM) {
                    val seq = ArrayList<Int>(outIds.size + 1).apply {
                        add(tokenizer.padId)
                        addAll(outIds)
                    }
                    for (banned in bannedNextTokens(seq, NO_REPEAT_NGRAM)) {
                        logits[banned] = Float.NEGATIVE_INFINITY
                    }
                }
                nextTokenId = argmax(logits)
                if (step == 0) {
                    tlog(TAG) {
                        val top5 = logits.indices
                            .sortedByDescending { logits[it] }
                            .take(5)
                            .map { id -> "$id(${"%.2f".format(logits[id])})" }
                        "step 0 top5 logits: $top5"
                    }
                }
                tlog(TAG) { "step $step → token $nextTokenId" }

                if (step <= 2) {
                    tlog(TAG) {
                        val dk = (decOutputs.get("present.0.decoder.key").get() as OnnxTensor).info.shape
                        val ek = (decOutputs.get("present.0.encoder.key").get() as OnnxTensor).info.shape
                        "step $step outputs: present.0.decoder.key=${dk.joinToString(",")} " +
                            "present.0.encoder.key=${ek.joinToString(",")}"
                    }
                }

                // Cache management:
                //  - On step 0: pin this Result as both encoderCacheResult AND
                //    prevDecResult. It must stay alive for the rest of the loop.
                //  - On step N>0: replace prevDecResult only if it's not the
                //    pinned encoderCacheResult (otherwise we'd free the
                //    encoder cache we still need).
                if (step == 0) {
                    encoderCacheResult = decOutputs
                    prevDecResult = decOutputs
                } else {
                    if (prevDecResult !== encoderCacheResult) {
                        prevDecResult?.close()
                    }
                    prevDecResult = decOutputs
                }

                if (nextTokenId == tokenizer.eosId) break
                outIds.add(nextTokenId)

                inputIdsTensor.close()
                useCacheTensor.close()
            }
        } finally {
            if (prevDecResult !== encoderCacheResult) prevDecResult?.close()
            encoderCacheResult?.close()
            zeroPasts.forEach { runCatching { it.close() } }
            encHidden.close()
            encAttn.close()
            encInputIds.close()
        }

        val result = tokenizer.decode(outIds.toIntArray())
        tlog(TAG) { "decode: «$result»" }
        return result
    }

    private fun addPastKeyValues(
        inputs: HashMap<String, OnnxTensor>,
        decoderCache: Array<OnnxTensor>?,
        encoderCache: Array<OnnxTensor>?,
        srcLen: Int,
        isFirstStep: Boolean,
    ) {
        for (layer in 0 until numLayers) {
            val decKeyName = "past_key_values.$layer.decoder.key"
            val decValName = "past_key_values.$layer.decoder.value"
            val encKeyName = "past_key_values.$layer.encoder.key"
            val encValName = "past_key_values.$layer.encoder.value"

            if (isFirstStep || decoderCache == null) {
                // Step 0: use_cache_branch=false → model computes encoder K/V
                // fresh from encoder_hidden_states. Past tensors are unused on
                // that branch; pass zero-sequence-length for ALL four, matching
                // transformers.js convention. Passing a non-zero seq for the
                // encoder side trips a reshape that's only valid when seq=0.
                inputs[decKeyName] = emptyKvTensor(0)
                inputs[decValName] = emptyKvTensor(0)
                inputs[encKeyName] = emptyKvTensor(0)
                inputs[encValName] = emptyKvTensor(0)
            } else {
                inputs[decKeyName] = decoderCache[layer * 2]
                inputs[decValName] = decoderCache[layer * 2 + 1]
                inputs[encKeyName] = encoderCache!![layer * 2]
                inputs[encValName] = encoderCache[layer * 2 + 1]
            }
        }
    }

    private fun emptyKvTensor(seqLen: Int): OnnxTensor {
        val shape = longArrayOf(1, numHeads.toLong(), seqLen.toLong(), headDim.toLong())
        val totalElems = shape.fold(1L) { acc, v -> acc * v }.toInt()
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(totalElems)), shape)
    }

    private fun lookupTensor(result: OrtSession.Result, name: String): OnnxTensor =
        result.get(name).orElseThrow {
            IllegalStateException("decoder has no '$name' output")
        } as OnnxTensor

    private fun readLogits(tensor: OnnxTensor): FloatArray {
        // shape (1, seq, vocab) — for greedy step seq=1; flatten
        val shape = tensor.info.shape
        val vocab = shape[2].toInt()
        val arr = FloatArray(vocab)
        val buf = tensor.floatBuffer
        buf.position((shape[1].toInt() - 1) * vocab)
        buf.get(arr, 0, vocab)
        return arr
    }

    private fun argmax(logits: FloatArray): Int {
        var bestId = 0
        var bestVal = Float.NEGATIVE_INFINITY
        for (i in logits.indices) {
            if (logits[i] > bestVal) {
                bestVal = logits[i]
                bestId = i
            }
        }
        return bestId
    }

    /**
     * Tokens that must NOT be emitted next because doing so would repeat an
     * [n]-gram already present in [seq]. For the current (n-1)-token suffix,
     * collect every token that followed that same suffix earlier in [seq].
     */
    private fun bannedNextTokens(seq: List<Int>, n: Int): Set<Int> {
        val prefixLen = n - 1
        if (seq.size < prefixLen) return emptySet()
        val prefixStart = seq.size - prefixLen
        val banned = HashSet<Int>()
        var i = 0
        while (i <= seq.size - n) {
            var match = true
            for (j in 0 until prefixLen) {
                if (seq[i + j] != seq[prefixStart + j]) {
                    match = false
                    break
                }
            }
            if (match) banned.add(seq[i + prefixLen])
            i++
        }
        return banned
    }

    override fun close() {
        runCatching { encoder.close() }
        runCatching { decoder.close() }
    }

    companion object {
        private const val TAG = "OpusInference"

        /** Size of n-grams forbidden from repeating during greedy decode. */
        private const val NO_REPEAT_NGRAM = 3

        /**
         * Load encoder + decoder ONNX sessions for [spec]. Probes the decoder's
         * input metadata to derive layer count / head count / head dim, which
         * vary per model.
         */
        fun load(
            env: OrtEnvironment,
            spec: OpusModelSpec,
            storage: OpusModelStorage,
            tokenizer: OpusTokenizer,
        ): OpusInferenceEngine {
            val sessOpts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                // Inputs vary in shape run to run; the default arena grows to fit each
                // one and never shrinks, which pushed a single page past 2 GB.
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
                // Pre-packing keeps a second, reordered copy of every weight matrix
                // (faster matmuls); for ~400 MB of FP32 weights that copy alone
                // costs as much as the model.
                addConfigEntry("session.disable_prepacking", "1")
            }
            val encoder = env.createSession(
                storage.fileFor(spec, storage.variant.encoderFile).absolutePath,
                sessOpts,
            )
            val decoder = env.createSession(
                storage.fileFor(spec, storage.variant.decoderFile).absolutePath,
                sessOpts,
            )

            // Infer dims from one of the past_key_values input shapes.
            val (layers, heads, headDim) = probeDecoderDims(decoder)
            tlog(TAG) { "loaded ${spec.pairKey}: layers=$layers heads=$heads headDim=$headDim" }

            // Diagnostic: dump every decoder input the model expects, with
            // its declared shape (dynamic dims show as -1). Lets us compare
            // against what we actually pass on step 0.
            tlog(TAG) { "decoder declared inputs:" }
            for ((name, info) in decoder.inputInfo) {
                tlog(TAG) { "  $name: shape=${(info.info as ai.onnxruntime.TensorInfo).shape.joinToString(",")}" }
            }
            tlog(TAG) { "decoder declared outputs:" }
            for ((name, info) in decoder.outputInfo) {
                tlog(TAG) { "  $name: shape=${(info.info as ai.onnxruntime.TensorInfo).shape.joinToString(",")}" }
            }
            tlog(TAG) { "encoder declared outputs:" }
            for ((name, info) in encoder.outputInfo) {
                tlog(TAG) { "  $name: shape=${(info.info as ai.onnxruntime.TensorInfo).shape.joinToString(",")}" }
            }

            return OpusInferenceEngine(env, encoder, decoder, tokenizer, layers, heads, headDim)
        }

        private fun probeDecoderDims(decoder: OrtSession): Triple<Int, Int, Int> {
            val names = decoder.inputNames
            val layerNames = names.filter { it.startsWith("past_key_values.") && it.endsWith(".decoder.key") }
            val numLayers = layerNames.size
            val sample = decoder.inputInfo[layerNames.first()]
                ?: error("decoder missing past_key_values.0.decoder.key metadata")
            // Shape (batch, heads, seq, head_dim) — seq dim is dynamic so don't trust it.
            val shape = (sample.info as ai.onnxruntime.TensorInfo).shape
            val numHeads = shape[1].toInt()
            val headDim = shape[3].toInt()
            return Triple(numLayers, numHeads, headDim)
        }
    }
}
