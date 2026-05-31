package eu.kanade.tachiyomi.core.translate.ocr.paddle

import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads a PaddleOCR group's `rec.onnx` + `dict.txt` with cumulative
 * byte-level progress. Mirrors the OPUS/CTD downloaders' commit-via-.part flow.
 */
internal class PaddleModelDownloader(
    private val storage: PaddleModelStorage,
    private val client: OkHttpClient = defaultClient(),
) {

    /** Download [group]'s files unless already on disk. [progress] is a 0..1 ratio. */
    suspend fun download(
        group: PaddleGroup,
        progress: MutableStateFlow<Float>,
    ) = withContext(Dispatchers.IO) {
        if (storage.isInstalled(group)) {
            progress.value = 1f
            return@withContext
        }
        val plan = listOf(
            PaddleModelSpec.REC_FILE to storage.recFile(group),
            PaddleModelSpec.DICT_FILE to storage.dictFile(group),
        ).map { (name, target) ->
            val url = PaddleModelSpec.fileUrl(group, name)
            Triple(url, target, head(url))
        }
        val total = plan.sumOf { it.third.coerceAtLeast(0L) }
        tlog(TAG) { "downloading Paddle ${group.dirName} (${total / 1024 / 1024} MB)" }

        var done = 0L
        for ((url, target, expected) in plan) {
            if (target.exists() && expected > 0 && target.length() == expected) {
                done += expected
                progress.value = if (total > 0) done.toFloat() / total else -1f
                continue
            }
            downloadOne(url, target, expected) { inFile ->
                progress.value = if (total > 0) (done + inFile).toFloat() / total else -1f
            }
            done += target.length()
            progress.value = if (total > 0) done.toFloat() / total else -1f
        }
        progress.value = 1f
        tlog(TAG) { "Paddle ${group.dirName} download complete" }
    }

    private fun downloadOne(url: String, target: File, expected: Long, onProgress: (Long) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".part")
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} fetching $url")
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var transferred = 0L
                resp.body.byteStream().use { src ->
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        transferred += n
                        onProgress(transferred)
                    }
                }
            }
        }
        if (expected > 0 && tmp.length() != expected) {
            tmp.delete()
            error("size mismatch for $url: got ${tmp.length()}, expected $expected")
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            error("failed to commit ${target.name}")
        }
    }

    private fun head(url: String): Long {
        val req = Request.Builder().url(url).head().build()
        return runCatching {
            client.newCall(req).execute().use { it.header("Content-Length")?.toLongOrNull() ?: -1L }
        }.getOrDefault(-1L)
    }

    companion object {
        private const val TAG = "PaddleDownloader"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
