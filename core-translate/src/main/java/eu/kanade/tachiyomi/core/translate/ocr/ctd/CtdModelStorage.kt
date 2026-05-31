package eu.kanade.tachiyomi.core.translate.ocr.ctd

import android.content.Context
import java.io.File

/**
 * On-disk location for the Comic Text Detector ONNX model — a single
 * ~95 MB language-agnostic file under filesDir/ctd.
 */
internal class CtdModelStorage(context: Context) {

    private val dir: File = File(context.filesDir, "ctd").apply { mkdirs() }
    val modelFile: File = File(dir, FILE)

    fun isInstalled(): Boolean = modelFile.length() > 0
    fun bytesOnDisk(): Long = if (modelFile.exists()) modelFile.length() else 0L
    fun delete() {
        modelFile.delete()
    }

    companion object {
        const val FILE = "comic-text-detector.onnx"
        const val URL =
            "https://huggingface.co/mayocream/comic-text-detector-onnx/resolve/main/comic-text-detector.onnx"
    }
}
