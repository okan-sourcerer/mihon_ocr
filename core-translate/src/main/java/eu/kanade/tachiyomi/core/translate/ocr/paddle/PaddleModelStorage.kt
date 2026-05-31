package eu.kanade.tachiyomi.core.translate.ocr.paddle

import android.content.Context
import java.io.File

/**
 * On-disk locations for the PaddleOCR recognition models. One directory per
 * [PaddleGroup] under filesDir/paddle-ocr, each holding `rec.onnx` + `dict.txt`.
 * Survives launches, cleared on uninstall.
 */
internal class PaddleModelStorage(context: Context) {

    private val root: File = File(context.filesDir, DIR).apply { mkdirs() }

    private fun groupDir(group: PaddleGroup): File =
        File(root, group.dirName).apply { mkdirs() }

    fun recFile(group: PaddleGroup): File = File(groupDir(group), PaddleModelSpec.REC_FILE)
    fun dictFile(group: PaddleGroup): File = File(groupDir(group), PaddleModelSpec.DICT_FILE)

    fun isInstalled(group: PaddleGroup): Boolean =
        recFile(group).length() > 0 && dictFile(group).length() > 0

    fun bytesOnDisk(group: PaddleGroup): Long =
        recFile(group).length() + dictFile(group).length()

    fun totalBytesOnDisk(): Long = PaddleModelSpec.GROUPS.sumOf { bytesOnDisk(it) }

    fun delete(group: PaddleGroup) {
        groupDir(group).deleteRecursively()
    }

    companion object {
        const val DIR = "paddle-ocr"
    }
}
