package eu.kanade.tachiyomi.core.translate.provider.opus

import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads OPUS-MT model files from HuggingFace into the storage directory
 * managed by [OpusModelStorage]. Sequential per-file with byte-level progress
 * propagated through the given [progress] flow as a 0..1 ratio across the
 * whole pair (i.e. all 4 files counted together).
 */
internal class OpusModelDownloader(
    private val storage: OpusModelStorage,
    private val client: OkHttpClient = defaultClient(),
) {

    /**
     * Download all required files for [spec]. Skips any file already on disk
     * with matching size from the HEAD response. Progress is reported as a
     * cumulative ratio across all 4 files.
     */
    suspend fun download(
        spec: OpusModelSpec,
        progress: MutableStateFlow<Float>,
    ) = withContext(Dispatchers.IO) {
        tlog(TAG) { "starting download for ${spec.pairKey}" }

        // First pass: HEAD each file to compute the total payload size, so we
        // can report cumulative progress meaningfully. The .onnx model files
        // live under the repo's onnx/ dir; the tokenizer files at the root.
        val plan = storage.requiredFiles.map { filename ->
            val url = if (filename.endsWith(".onnx")) {
                spec.fileUrl(filename)
            } else {
                spec.tokenizerUrl(filename)
            }
            val target = storage.fileFor(spec, filename)
            val remoteSize = head(url)
            Triple(url, target, remoteSize)
        }
        val total = plan.sumOf { it.third.coerceAtLeast(0L) }
        tlog(TAG) { "${spec.pairKey} total payload ${total / 1024 / 1024} MB across ${plan.size} files" }

        var downloadedSoFar = 0L
        for ((url, target, expectedSize) in plan) {
            if (target.exists() && expectedSize > 0 && target.length() == expectedSize) {
                tlog(TAG) { "skip ${target.name} (already on disk)" }
                downloadedSoFar += expectedSize
                progress.value = if (total > 0) downloadedSoFar.toFloat() / total else -1f
                continue
            }
            downloadOne(url, target, expectedSize) { bytesInFile ->
                val current = downloadedSoFar + bytesInFile
                progress.value = if (total > 0) current.toFloat() / total else -1f
            }
            downloadedSoFar += target.length()
            progress.value = if (total > 0) downloadedSoFar.toFloat() / total else -1f
        }

        tlog(TAG) { "download complete for ${spec.pairKey}" }
    }

    private fun head(url: String): Long {
        val req = Request.Builder().url(url).head().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                resp.header("Content-Length")?.toLongOrNull() ?: -1L
            }
        }.getOrDefault(-1L)
    }

    private fun downloadOne(
        url: String,
        target: File,
        expectedSize: Long,
        onProgress: (Long) -> Unit,
    ) {
        val tmp = File(target.parentFile, target.name + ".part")
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code} fetching $url")
            }
            val body = resp.body
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var transferred = 0L
                body.byteStream().use { src ->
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
        if (expectedSize > 0 && tmp.length() != expectedSize) {
            tmp.delete()
            error("size mismatch for $url: got ${tmp.length()}, expected $expectedSize")
        }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            error("failed to commit ${target.name}")
        }
    }

    companion object {
        private const val TAG = "OpusModelDownloader"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
