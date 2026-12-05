package eu.kanade.tachiyomi.core.translate.ocr

/**
 * How a language's page text is found and read: one ML Kit pass that does
 * both, or Comic Text Detector boxes read by a recognizer.
 */
enum class TextReader(
    val id: String,
    val displayName: String,
    internal val detectorId: String,
    internal val recognizerId: String,
) {
    MLKIT("mlkit", "ML Kit", MlKitOcrEngine.ID, MlKitRecognizer.ID),
    CTD_MLKIT("ctd-mlkit", "Comic Text Detector + ML Kit", CtdOcrEngine.ID, MlKitRecognizer.ID),
    CTD_PADDLE("ctd-paddle", "Comic Text Detector + PaddleOCR", CtdOcrEngine.ID, PaddleRecognizer.ID),
}
