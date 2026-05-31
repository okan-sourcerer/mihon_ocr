package eu.kanade.tachiyomi.core.translate.provider.opus

/**
 * Per-pair model metadata for OPUS-MT.
 *
 * Files are sourced from Xenova's HuggingFace mirrors, which ship the
 * encoder/decoder/decoder-with-past as separate ONNX files plus the tokenizer
 * data.
 *
 * **Quantization note:** the INT8 quantized variants (`*_quantized.onnx`)
 * collapse to pad-emission on the merged decoder branch for any input longer
 * than ~5 tokens — verified via top-5 logit dumps showing pad's logit at
 * exactly 0.00 with all other tokens negative. Cumulative quantization error
 * across the encoder produces degenerate hidden states. We use the FP32
 * exports instead. Trade-off: ~300 MB per pair on disk vs ~80 MB for the
 * quantized variants. Quality matters more.
 *
 * Files we download per pair (4 total):
 *  - encoder_model.onnx
 *  - decoder_model_merged.onnx
 *  - source.spm
 *  - tokenizer.json   (for special tokens / token IDs)
 */
internal data class OpusModelSpec(
    val sourceLang: String,
    val targetLang: String,
    val hfRepo: String,
) {
    val pairKey: String get() = "$sourceLang-$targetLang"
    fun fileUrl(filename: String): String =
        "https://huggingface.co/$hfRepo/resolve/main/onnx/$filename"
    fun tokenizerUrl(filename: String): String =
        "https://huggingface.co/$hfRepo/resolve/main/$filename"

    companion object {
        val SUPPORTED: List<OpusModelSpec> = listOf(
            OpusModelSpec("ja", "en", "Xenova/opus-mt-ja-en"),
            OpusModelSpec("ko", "en", "Xenova/opus-mt-ko-en"),
            OpusModelSpec("zh", "en", "Xenova/opus-mt-zh-en"),
        )

        fun find(source: String, target: String): OpusModelSpec? =
            SUPPORTED.firstOrNull { it.sourceLang == source && it.targetLang == target }

        const val SOURCE_SPM = "source.spm"
        const val TOKENIZER_JSON = "tokenizer.json"
    }
}

/**
 * A downloadable flavor of the OPUS-MT models. The encoder/decoder ONNX files
 * differ between the full-precision (FP32) and INT8-quantized exports, but the
 * tokenizer files and HF repos are identical — so the whole pipeline is shared
 * and only these file names + the on-disk directory change per flavor.
 *
 * The quantized flavor is ~⅓ the size on disk and faster, at some quality cost.
 * (Earlier pad-emission on quantized was a missing pad-token mask, since fixed —
 * not a quantization defect — so quantized is a viable lighter option.)
 */
internal data class OpusVariant(
    val id: String,
    val displayName: String,
    val storageDir: String,
    val encoderFile: String,
    val decoderFile: String,
) {
    /** All files that must be on disk for a pair, in this flavor. */
    val requiredFiles: List<String>
        get() = listOf(encoderFile, decoderFile, OpusModelSpec.SOURCE_SPM, OpusModelSpec.TOKENIZER_JSON)

    companion object {
        val FP32 = OpusVariant(
            id = "opus",
            displayName = "OPUS-MT",
            storageDir = "opus-mt",
            encoderFile = "encoder_model.onnx",
            decoderFile = "decoder_model_merged.onnx",
        )
        val QUANTIZED = OpusVariant(
            id = "opus-light",
            displayName = "OPUS-MT Light (quantized)",
            storageDir = "opus-mt-quantized",
            encoderFile = "encoder_model_quantized.onnx",
            decoderFile = "decoder_model_merged_quantized.onnx",
        )
    }
}
