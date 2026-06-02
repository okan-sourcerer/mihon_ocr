package mihon.core.archive

import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.concurrent.Volatile
import mihon.core.archive.ArchiveEntry as MihonArchiveEntry

internal class ArchiveInputStream(buffer: Long, size: Long) : InputStream() {
    private val lock = Any()

    @Volatile
    private var isClosed = false

    private val archive = Archive.readNew()

    init {
        try {
            Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            Archive.readOpenMemoryUnsafe(archive, buffer, size)
        } catch (e: ArchiveException) {
            close()
            throw e
        }
    }

    private val oneByteBuffer = ByteBuffer.allocateDirect(1)

    override fun read(): Int {
        oneByteBuffer.clear()
        Archive.readData(archive, oneByteBuffer)
        oneByteBuffer.flip()
        return if (oneByteBuffer.hasRemaining()) oneByteBuffer.get().toUByte().toInt() else -1
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        // Honor off/len: read only into the caller's window. The previous version
        // called ByteBuffer.clear(), which reset position/limit to the array's full
        // capacity — discarding `off`/`len`. That let read() return MORE bytes than
        // requested (and write at index 0 instead of `off`). Partial-read consumers
        // like BitmapFactory.decodeStream (its JavaInputStreamAdaptor requests fixed
        // chunks) then overran Skia's destination buffer → native SIGSEGV in
        // __memmove when decoding archive-backed (downloaded CBZ) pages.
        val buffer = ByteBuffer.wrap(b, off, len)
        Archive.readData(archive, buffer)
        val bytesRead = buffer.position() - off
        return if (bytesRead > 0) bytesRead else -1
    }

    override fun close() {
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
        }

        Archive.readFree(archive)
    }

    fun getNextEntry(): MihonArchiveEntry? {
        return Archive.readNextHeader(archive).takeUnless { it == 0L }?.let { entry ->
            val name = ArchiveEntry.pathnameUtf8(entry) ?: ArchiveEntry.pathname(entry)?.decodeToString() ?: return null
            val isFile = ArchiveEntry.filetype(entry) == ArchiveEntry.AE_IFREG
            MihonArchiveEntry(name, isFile)
        }
    }
}
