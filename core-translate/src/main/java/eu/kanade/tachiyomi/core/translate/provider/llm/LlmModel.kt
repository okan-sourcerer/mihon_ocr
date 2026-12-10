package eu.kanade.tachiyomi.core.translate.provider.llm

import android.content.Context
import eu.kanade.tachiyomi.core.translate.tlog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal class LlmModel(context: Context) {

    private val client: OkHttpClient = defaultClient()

    private val directory = File(context.filesDir, DIRECTORY_NAME)
    val file = File(directory, FILE_NAME)
    private val partialFile = File(directory, FILE_NAME + PART_SUFFIX)

    val isComplete: Boolean
        get() = file.exists() && file.length() == SIZE_BYTES

    val bytesOnDisk: Long
        get() = file.length() + partialFile.length()

    fun delete() {
        file.delete()
        partialFile.delete()
    }

    suspend fun download(onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (isComplete) {
            onProgress(1f)
            return@withContext
        }
        directory.mkdirs()
        var offset = partialFile.length()
        if (offset > SIZE_BYTES) {
            partialFile.delete()
            offset = 0L
        }
        if (offset < SIZE_BYTES) {
            val remaining = SIZE_BYTES - offset
            val usable = directory.usableSpace
            if (usable < remaining) {
                throw IOException("need $remaining bytes for $FILE_NAME but only $usable available")
            }
            fetch(offset, onProgress)
        }
        verifyChecksum()
        if (!partialFile.renameTo(file)) {
            throw IOException("failed to commit $FILE_NAME")
        }
        onProgress(1f)
        tlog(TAG) { "model ready at ${file.absolutePath}" }
    }

    private suspend fun fetch(offset: Long, onProgress: (Float) -> Unit) {
        val builder = Request.Builder().url(URL).get()
        if (offset > 0) {
            builder.header("Range", "bytes=$offset-")
        }
        client.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} fetching $URL")
            }
            val body = response.body
            val append = offset > 0 && response.code == HTTP_PARTIAL_CONTENT
            if (!append) {
                partialFile.delete()
            }
            var position = if (append) offset else 0L
            var lastReported = position.toFloat() / SIZE_BYTES
            FileOutputStream(partialFile, append).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        position += read
                        val progress = position.toFloat() / SIZE_BYTES
                        if (progress - lastReported >= PROGRESS_STEP) {
                            lastReported = progress
                            onProgress(progress)
                        }
                    }
                }
                out.flush()
            }
            if (position != SIZE_BYTES) {
                throw IOException("short body for $URL: got $position of $SIZE_BYTES bytes")
            }
        }
    }

    private fun verifyChecksum() {
        val digest = MessageDigest.getInstance("SHA-256")
        partialFile.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != SHA256) {
            partialFile.delete()
            throw IOException("checksum mismatch for $FILE_NAME: $actual")
        }
    }

    companion object {
        private const val TAG = "LlmModel"
        private const val DIRECTORY_NAME = "translategemma"
        private const val FILE_NAME = "translategemma-4b-it.Q4_K_M.gguf"
        private const val PART_SUFFIX = ".part"
        private const val URL = "https://huggingface.co/mradermacher/translategemma-4b-it-GGUF/" +
            "resolve/d37868f759d2f817a43d28dd80cf9f982ffa62fd/translategemma-4b-it.Q4_K_M.gguf"
        const val SIZE_BYTES = 2_489_909_760L
        private const val SHA256 = "81200d03e843d2ec1ece6eeafe7d13cb6e5211e1fcd336ade55790b683a08330"
        private const val BUFFER_SIZE = 64 * 1024
        private const val PROGRESS_STEP = 0.001f
        private const val HTTP_PARTIAL_CONTENT = 206

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
