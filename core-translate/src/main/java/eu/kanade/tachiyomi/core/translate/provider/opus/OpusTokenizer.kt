package eu.kanade.tachiyomi.core.translate.provider.opus

import eu.kanade.tachiyomi.core.translate.tlog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Normalizer
import kotlin.math.max

/**
 * Pure-Kotlin SentencePiece **Unigram** tokenizer, parsed from a HuggingFace
 * `tokenizer.json` (Xenova / OPUS-MT export format).
 *
 * Why pure Kotlin: DJL's SentencePiece JAR ships native binaries only for
 * x86_64 Linux/Mac/Windows and crashes on Android with "Cannot copy jni
 * files". We don't need the native lib — the Unigram model is just a vocab
 * of subwords with per-token log-probability scores, and tokenization is a
 * straightforward dynamic-programming best-path search over substrings.
 *
 * The decode side is even simpler: look IDs up in the vocab, concatenate
 * subwords, and turn the "▁" word-boundary marker back into spaces.
 *
 * Limits relative to the C++ SentencePiece:
 * - NFKC via java.text.Normalizer stands in for SentencePiece's precompiled
 *   `nmt_nfkc` charsmap (the export ships it as null anyway).
 * - We don't implement n-best sampling. We only use the 1-best segmentation,
 *   which is what greedy translation needs.
 */
internal class OpusTokenizer private constructor(
    private val tokens: Array<String>, // index = id → subword
    private val tokenIds: Map<String, Int>,
    private val scores: FloatArray, // log-prob, higher = more likely
    private val maxTokenLen: Int,
    val padId: Int,
    val eosId: Int,
    val unkId: Int,
) {

    fun encode(text: String): IntArray {
        if (text.isEmpty()) return intArrayOf(eosId)
        val normalized = normalize(text)
        val ids = viterbi(normalized)
        return IntArray(ids.size + 1).also {
            for (i in ids.indices) it[i] = ids[i]
            it[ids.size] = eosId
        }
    }

    /** Inverse lookup: id → subword string. For diagnostics. */
    fun tokenFor(id: Int): String =
        if (id in tokens.indices) tokens[id] else "<oor:$id>"

    fun decode(ids: IntArray): String {
        val sb = StringBuilder()
        for (id in ids) {
            if (id == padId || id == eosId) continue
            if (id < 0 || id >= tokens.size) continue
            sb.append(tokens[id])
        }
        // SentencePiece "▁" (U+2581) marks word boundaries → spaces.
        return sb.toString().replace(WORD_BOUNDARY, ' ').trim()
    }

    /**
     * Mirror the export's normalizer + pre-tokenizer: NFKC (SentencePiece's
     * `nmt_nfkc`), whitespace runs collapsed, then ▁ before every word.
     *
     * NFKC matters: the OPUS vocabularies hold only the half-width forms of
     * `！？～`, `…` (as "...") and full-width Latin, so without it each of those
     * (everywhere in manga) became an `<unk>`.
     */
    private fun normalize(text: String): String {
        val nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val words = nfkc.split(WHITESPACE).filter { it.isNotEmpty() }
        val sb = StringBuilder(nfkc.length + words.size)
        for (word in words) {
            sb.append(WORD_BOUNDARY)
            sb.append(word)
        }
        return sb.toString()
    }

    /**
     * 1-best Unigram segmentation via forward DP. For position i in the
     * input, dp[i] is the best cumulative score reaching that index, and
     * back[i] is the token id consumed to get there (with its length).
     */
    private fun viterbi(text: String): IntArray {
        val n = text.length
        val dp = FloatArray(n + 1) { if (it == 0) 0f else Float.NEGATIVE_INFINITY }
        val bestTokenId = IntArray(n + 1) { -1 }
        val bestPrev = IntArray(n + 1) { -1 }

        for (end in 1..n) {
            val startMin = max(0, end - maxTokenLen)
            for (start in startMin until end) {
                if (dp[start] == Float.NEGATIVE_INFINITY) continue
                val sub = text.substring(start, end)
                val id = tokenIds[sub]
                val score: Float
                val pickedId: Int
                if (id != null) {
                    score = dp[start] + scores[id]
                    pickedId = id
                } else if (end - start == 1) {
                    // Fall back to single-codepoint UNK with a heavy penalty
                    score = dp[start] + UNK_PENALTY
                    pickedId = unkId
                } else {
                    continue
                }
                if (score > dp[end]) {
                    dp[end] = score
                    bestTokenId[end] = pickedId
                    bestPrev[end] = start
                }
            }
        }

        // Backtrack
        val outRev = ArrayList<Int>(16)
        var pos = n
        while (pos > 0 && bestTokenId[pos] >= 0) {
            outRev.add(bestTokenId[pos])
            pos = bestPrev[pos]
        }
        outRev.reverse()
        return outRev.toIntArray()
    }

    companion object {
        private const val WORD_BOUNDARY = '▁' // ▁
        private val WHITESPACE = Regex("\\s+")
        private const val UNK_PENALTY = -10f

        fun load(spec: OpusModelSpec, storage: OpusModelStorage): OpusTokenizer {
            val tokenizerJson = storage.fileFor(spec, OpusModelSpec.TOKENIZER_JSON)
            require(tokenizerJson.exists()) { "tokenizer.json missing for ${spec.pairKey}" }
            return parse(tokenizerJson)
        }

        /**
         * Parse a HuggingFace Unigram tokenizer.json. The model section is
         * shaped as `{ type: "Unigram", unk_id: N, vocab: [[token, score], ...] }`,
         * where the array index is the token's ID.
         */
        private fun parse(file: File): OpusTokenizer {
            val root = JSONObject(file.readText())
            val model = root.optJSONObject("model")
                ?: error("tokenizer.json has no model")
            val vocabArr: JSONArray = model.optJSONArray("vocab")
                ?: error("tokenizer.json model has no vocab array")
            val n = vocabArr.length()

            // Xenova / HuggingFace places special tokens like <pad> in the
            // top-level `added_tokens` array, NOT in model.vocab. Their IDs
            // can be >= n (the regular vocab size). Pre-scan added_tokens so
            // we can:
            //   (a) size our tokens/scores arrays to include them, and
            //   (b) resolve pad/eos/unk IDs correctly.
            val addedArr = root.optJSONArray("added_tokens")
            val added = HashMap<String, Int>()
            var maxAddedId = -1
            if (addedArr != null) {
                for (i in 0 until addedArr.length()) {
                    val obj = addedArr.getJSONObject(i)
                    val content = obj.optString("content")
                    val id = obj.optInt("id", -1)
                    if (content.isNotEmpty() && id >= 0) {
                        added[content] = id
                        if (id > maxAddedId) maxAddedId = id
                    }
                }
            }

            val totalVocabSize = maxOf(n, maxAddedId + 1)
            val tokens = arrayOfNulls<String>(totalVocabSize)
            val scores = FloatArray(totalVocabSize)
            val tokenIds = HashMap<String, Int>(totalVocabSize)
            var maxLen = 1
            for (i in 0 until n) {
                val entry = vocabArr.getJSONArray(i)
                val tok = entry.getString(0)
                val score = entry.optDouble(1, 0.0).toFloat()
                tokens[i] = tok
                scores[i] = score
                tokenIds[tok] = i
                if (tok.length > maxLen) maxLen = tok.length
            }
            // Plant special tokens into their actual IDs.
            for ((content, id) in added) {
                tokens[id] = content
                tokenIds[content] = id
                // scores stays 0f — fine for decode-only lookups.
            }
            // Fill any holes with empty strings to avoid nulls in the array.
            for (i in tokens.indices) {
                if (tokens[i] == null) tokens[i] = ""
            }

            val unkId = added["<unk>"] ?: tokenIds["<unk>"] ?: model.optInt("unk_id", 1)
            val padId = added["<pad>"] ?: tokenIds["<pad>"] ?: (totalVocabSize - 1)
            val eosId = added["</s>"] ?: tokenIds["</s>"] ?: 0
            tlog("OpusTokenizer") {
                "specials: pad=$padId eos=$eosId unk=$unkId vocab=$totalVocabSize (regular=$n added=${added.size})"
            }

            @Suppress("UNCHECKED_CAST")
            return OpusTokenizer(
                tokens = tokens as Array<String>,
                tokenIds = tokenIds,
                scores = scores,
                maxTokenLen = maxLen,
                padId = padId,
                eosId = eosId,
                unkId = unkId,
            )
        }
    }
}
