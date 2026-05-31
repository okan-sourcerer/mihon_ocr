package eu.kanade.tachiyomi.core.translate.ocr.ctd

import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads the single Comic Text Detector ONNX file with byte-level progress.
 * Mirrors the OPUS downloader's commit-via-.part approach.
 */
internal class CtdModelDownloader(
    private val storage: CtdModelStorage,
    private val client: OkHttpClient = defaultClient(),
) {

    /** Download the model unless already present. [progress] is a 0..1 ratio (or -1 if size unknown). */
    suspend fun download(progress: MutableStateFlow<Float>) = withContext(Dispatchers.IO) {
        if (storage.isInstalled()) {
            progress.value = 1f
            return@withContext
        }
        val target = storage.modelFile
        val expected = head(CtdModelStorage.URL)
        tlog(TAG) { "downloading CTD model (${expected / 1024 / 1024} MB)" }

        val tmp = File(target.parentFile, target.name + ".part")
        val req = Request.Builder().url(CtdModelStorage.URL).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} fetching CTD model")
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var transferred = 0L
                resp.body.byteStream().use { src ->
                    while (true) {
                        val n = src.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        transferred += n
                        progress.value = if (expected > 0) transferred.toFloat() / expected else -1f
                    }
                }
            }
        }
        if (expected > 0 && tmp.length() != expected) {
            tmp.delete()
            error("size mismatch for CTD model: got ${tmp.length()}, expected $expected")
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            error("failed to commit CTD model")
        }
        progress.value = 1f
        tlog(TAG) { "CTD model download complete" }
    }

    private fun head(url: String): Long {
        val req = Request.Builder().url(url).head().build()
        return runCatching {
            client.newCall(req).execute().use { it.header("Content-Length")?.toLongOrNull() ?: -1L }
        }.getOrDefault(-1L)
    }

    companion object {
        private const val TAG = "CtdDownloader"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
