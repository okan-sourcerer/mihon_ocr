package eu.kanade.tachiyomi.data.track.mymangalist

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Talks to the MyMangaList app's [content provider][AUTHORITY] over IPC.
 *
 * No network: this is a local ContentResolver bridge. Access is gated by a signature-level
 * permission declared by MyMangaList, so it only works when both apps are co-signed.
 */
class MmlApi(private val trackId: Long) {

    private val context: Application by lazy { Injekt.get() }

    /** Fuzzy candidate search used by the tracker bind sheet. */
    suspend fun search(query: String): List<TrackSearch> = withIOContext {
        val uri = entriesUri().buildUpon()
            .appendQueryParameter("q", query)
            .build()
        queryEntries(uri)
    }

    /** Single entry lookup, used by refresh(). */
    suspend fun getById(localId: Long): TrackSearch? = withIOContext {
        queryEntries(entryUri(localId)).firstOrNull()
    }

    /** Push chapter progress only (no status). Max-merge / never-regress is handled provider-side. */
    suspend fun setProgress(localId: Long, lastChapterRead: Int): Unit = withIOContext {
        val values = ContentValues().apply {
            put(VAL_LAST_READ, lastChapterRead)
        }
        try {
            context.contentResolver.update(entryUri(localId), values, null, null)
        } catch (e: Exception) {
            // Provider missing / not co-signed / dead — don't let a background sync crash anything.
            logcat(LogPriority.WARN, e) { "MyMangaList sync update failed; is the app installed and co-signed?" }
        }
        Unit
    }

    private fun queryEntries(uri: Uri): List<TrackSearch> {
        val results = mutableListOf<TrackSearch>()
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(COL_LOCAL_ID)
                val nameIdx = c.getColumnIndexOrThrow(COL_NAME)
                val latestIdx = c.getColumnIndexOrThrow(COL_LATEST)
                val lastReadIdx = c.getColumnIndexOrThrow(COL_LAST_READ)
                val coverIdx = c.getColumnIndexOrThrow(COL_COVER)
                val statusIdx = c.getColumnIndexOrThrow(COL_USER_STATUS)
                while (c.moveToNext()) {
                    val localId = c.getLong(idIdx)
                    val latest = c.getString(latestIdx)?.toDoubleOrNull() ?: 0.0
                    val lastRead = c.getString(lastReadIdx)?.toDoubleOrNull() ?: 0.0
                    results += TrackSearch.create(trackId).apply {
                        remote_id = localId
                        title = c.getString(nameIdx).orEmpty()
                        cover_url = c.getString(coverIdx).orEmpty()
                        total_chapters = latest.toLong()
                        last_chapter_read = lastRead
                        tracking_url = "$AUTHORITY/entries/$localId"
                        summary = ""
                        status = MyMangaList.mmlToTrackStatus(c.getString(statusIdx))
                    }
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "MyMangaList sync query failed; is the app installed and co-signed?" }
        }
        return results
    }

    private fun entriesUri(): Uri = Uri.parse("content://$AUTHORITY/entries")

    private fun entryUri(localId: Long): Uri = Uri.parse("content://$AUTHORITY/entries/$localId")

    companion object {
        const val AUTHORITY = "com.example.mymangalist.sync"

        const val COL_LOCAL_ID = "local_id"
        const val COL_NAME = "content_name"
        const val COL_LATEST = "latest_chapter"
        const val COL_LAST_READ = "last_read_chapter"
        const val COL_COVER = "cover_url"
        const val COL_USER_STATUS = "user_status"

        const val VAL_LAST_READ = "last_read_chapter"
    }
}
