package eu.kanade.tachiyomi.core.translate.ocr.paddle

/**
 * Per-language model metadata for the PaddleOCR (PP-OCRv5) recognizer.
 *
 * Models come from the `monkt/paddleocr-onnx` HuggingFace repo, which ships
 * one recognition model per **language group** plus its character dictionary:
 *
 *   languages/{group}/rec.onnx     — PP-OCRv5 recognition model
 *   languages/{group}/dict.txt     — CTC character dictionary (one char/line)
 *
 * Crucially the `chinese` group is a multilingual CJK model covering **both
 * Chinese and Japanese**, so `ja` and `zh` share one download; `ko` is a
 * separate, much smaller model. Storage keys on the [PaddleGroup] (not the
 * language) so the shared model is fetched once.
 *
 * Sizes (as published): chinese ~85 MB, korean ~13 MB.
 *
 * **UNVERIFIED** until an on-device run: exact remote paths, that `rec.onnx`
 * really takes a dynamic-width `(1,3,32,W)` input, and the dict/CTC layout
 * (blank at index 0, optional trailing space) — see [PaddleRecognizerSession],
 * which logs the real shapes and adapts.
 */
internal enum class PaddleGroup(val dirName: String) {
    /** PP-OCRv5 multilingual model — Chinese (simp/trad) + Japanese. */
    CHINESE("chinese"),

    /** PP-OCRv5 Korean model. */
    KOREAN("korean"),
}

internal object PaddleModelSpec {

    private const val HF_REPO = "monkt/paddleocr-onnx"

    const val REC_FILE = "rec.onnx"
    const val DICT_FILE = "dict.txt"

    /** Source language → model group. ja+zh both use the CJK ("chinese") model. */
    private val LANG_GROUP: Map<String, PaddleGroup> = mapOf(
        "ja" to PaddleGroup.CHINESE,
        "zh" to PaddleGroup.CHINESE,
        "ko" to PaddleGroup.KOREAN,
    )

    /** Languages the recognizer offers downloadable models for. */
    val SUPPORTED_LANGS: List<String> = LANG_GROUP.keys.toList()

    /** All distinct model groups (the unit of download/storage). */
    val GROUPS: List<PaddleGroup> = PaddleGroup.entries

    fun groupFor(lang: String): PaddleGroup? = LANG_GROUP[lang]

    fun fileUrl(group: PaddleGroup, filename: String): String =
        "https://huggingface.co/$HF_REPO/resolve/main/languages/${group.dirName}/$filename"
}
