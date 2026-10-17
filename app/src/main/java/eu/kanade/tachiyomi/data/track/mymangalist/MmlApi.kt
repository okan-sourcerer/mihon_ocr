package eu.kanade.tachiyomi.data.track.mymangalist

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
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
    suspend fun search(query: String): List<TrackSearch> = withContext(Dispatchers.IO) {
        val uri = entriesUri().buildUpon()
            .appendQueryParameter("q", query)
            .build()
        queryEntries(uri)
    }

    /** Single entry lookup, used by refresh(). */
    suspend fun getById(localId: Long): TrackSearch? = withContext(Dispatchers.IO) {
        queryEntries(entryUri(localId)).firstOrNull()
    }

    /**
     * Push chapter progress, and the user's rating when there is one. Status is never pushed —
     * MyMangaList owns it. Max-merge / never-regress on progress is handled provider-side.
     *
     * A null or non-positive [rating] is omitted from the write rather than sent as a clear: a
     * freshly bound track has score 0, and sending that on every chapter sync would wipe a rating
     * set inside MyMangaList itself. The cost is that a rating can be changed from Mihon but not
     * cleared there; clearing stays a MyMangaList action.
     */
    suspend fun setProgress(
        localId: Long,
        lastChapterRead: Int,
        rating: Double? = null,
        review: String? = null,
    ): Unit = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put(VAL_LAST_READ, lastChapterRead)
            rating?.takeIf { it > 0.0 }?.let { put(VAL_RATING, it) }
            // Unlike rating, an empty review is sent: clearing one has to be
            // possible, and unlike a score there is no "0 means untouched"
            // ambiguity to trip over.
            review?.let { put(VAL_COMMENT, it) }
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
                // Tolerated as missing so this build still works against a MyMangaList
                // that predates the rating column.
                val ratingIdx = c.getColumnIndex(COL_RATING)
                val commentIdx = c.getColumnIndex(COL_COMMENT)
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
                        score = if (ratingIdx >= 0) c.getDouble(ratingIdx) else 0.0
                        review = if (commentIdx >= 0) c.getString(commentIdx)?.takeIf { it.isNotBlank() } else null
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

        // Mirrors MmlSyncProvider's cursor columns; both sides must agree.
        const val COL_LOCAL_ID = "local_id"
        const val COL_NAME = "content_name"
        const val COL_LATEST = "latest_chapter"
        const val COL_LAST_READ = "last_read_chapter"
        const val COL_COVER = "cover_url"
        const val COL_USER_STATUS = "user_status"
        const val COL_RATING = "content_rating"
        const val COL_COMMENT = "content_comment"

        const val VAL_LAST_READ = "last_read_chapter"
        const val VAL_RATING = "content_rating"
        const val VAL_COMMENT = "content_comment"
    }
}
