package eu.kanade.tachiyomi.core.translate.provider.opus

import android.content.Context
import java.io.File

/**
 * Resolves on-disk locations for downloaded OPUS-MT model files. One
 * directory per source-target pair, holding the files required by [variant].
 * Each [OpusVariant] (FP32 / quantized) uses its own [OpusVariant.storageDir]
 * so the two flavors never collide on disk.
 *
 * Lives under the app's filesDir so it survives across launches but is
 * cleared on app uninstall.
 */
internal class OpusModelStorage(context: Context, val variant: OpusVariant) {

    private val root: File = File(context.filesDir, variant.storageDir).apply { mkdirs() }

    val requiredFiles: List<String> get() = variant.requiredFiles

    fun pairDir(spec: OpusModelSpec): File =
        File(root, spec.pairKey).apply { mkdirs() }

    fun fileFor(spec: OpusModelSpec, filename: String): File =
        File(pairDir(spec), filename)

    fun isPairComplete(spec: OpusModelSpec): Boolean =
        requiredFiles.all { fileFor(spec, it).length() > 0 }

    fun deletePair(spec: OpusModelSpec) {
        pairDir(spec).deleteRecursively()
    }

    fun totalBytesOnDisk(spec: OpusModelSpec): Long =
        requiredFiles.sumOf { fileFor(spec, it).length() }
}
