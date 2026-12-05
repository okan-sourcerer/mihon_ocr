package eu.kanade.tachiyomi.data.track.mymangalist

import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.TrackerDependencies
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import tachiyomi.i18n.MR
import tachiyomi.domain.track.model.Track as DomainTrack

/**
 * Local tracker that mirrors reading progress into the companion MyMangaList app via its
 * [ContentProvider][MmlApi]. Unlike the enhanced (single-source) trackers, this is a plain
 * [BaseTracker]: the user links each library entry manually through the normal track sheet, so it
 * works across every source and across legacy MyMangaList entries that predate MangaUpdates ids.
 *
 * There is no remote account — "login" just stores placeholder credentials so the tracker reports
 * itself as enabled. Type anything in the login dialog to turn it on.
 */
@Inject
@SingleIn(AppScope::class)
class MyMangaList(
    dependencies: TrackerDependencies,
) : BaseTracker(TrackerManager.MY_MANGA_LIST, "MyMangaList", dependencies) {

    private val api = MmlApi(id, dependencies.context)

    override fun getLogo(): Int = R.drawable.brand_mymangalist

    override fun getStatusList(): List<Long> = listOf(READING, COMPLETED, WANT_TO_READ, WAITING)

    override fun getStatus(status: Long): StringResource? = when (status) {
        READING -> MR.strings.reading
        COMPLETED -> MR.strings.completed
        WANT_TO_READ -> MR.strings.plan_to_read
        WAITING -> MR.strings.on_hold
        else -> null
    }

    override fun getReadingStatus(): Long = READING

    override fun getRereadingStatus(): Long = -1

    override fun getCompletionStatus(): Long = COMPLETED

    override val supportsReview: Boolean = true

    override fun getScoreList(): ImmutableList<String> = SCORE_LIST

    override fun indexToScore(index: Int): Double =
        if (index == 0) 0.0 else SCORE_LIST[index].toDouble()

    // get10PointScore is left to BaseTracker: MyMangaList already rates out of 10,
    // so the stored score needs no conversion.

    override fun displayScore(track: DomainTrack): String =
        if (track.score <= 0.0) UNSET_SCORE else track.score.toString()

    override suspend fun update(track: Track, didReadChapter: Boolean): Track {
        // Keep Mihon's own track status sensible for display; this status is NOT pushed to MyMangaList.
        if (track.status != COMPLETED && didReadChapter) {
            track.status = if (track.total_chapters > 0 && track.last_chapter_read.toLong() == track.total_chapters) {
                COMPLETED
            } else {
                READING
            }
        }
        api.setProgress(track.remote_id, track.last_chapter_read.toInt(), track.score, track.review)
        return track
    }

    override suspend fun bind(track: Track, hasReadChapters: Boolean): Track {
        api.setProgress(track.remote_id, track.last_chapter_read.toInt(), track.score, track.review)
        return track
    }

    override suspend fun search(query: String): List<TrackSearch> = api.search(query)

    override suspend fun refresh(track: Track): Track {
        val remote = api.getById(track.remote_id) ?: return track
        track.total_chapters = remote.total_chapters
        // Pull progress back only if MyMangaList is further ahead (e.g. updated from another source).
        if (remote.last_chapter_read > track.last_chapter_read) {
            track.last_chapter_read = remote.last_chapter_read
        }
        // Rating is owned by MyMangaList, so take it as-is rather than max-merging: an edit there
        // (including lowering it) should win, and this is what keeps a rating set outside Mihon
        // from being invisible here.
        track.score = remote.score
        track.review = remote.review
        return track
    }

    // No remote account, so nothing to refresh
    override suspend fun updateUserConfig() = Unit

    override suspend fun login(username: String, password: String) {
        // No remote account: store placeholders so the tracker reports as logged in.
        saveCredentials(username.ifBlank { "local" }, password.ifBlank { "local" })
    }

    companion object {
        const val READING = 1L
        const val COMPLETED = 2L
        const val WANT_TO_READ = 3L
        const val WAITING = 4L

        private const val UNSET_SCORE = "-"

        /**
         * MyMangaList rates 1-10 and accepts decimals, so this quantizes to half
         * points: fine enough not to lose much of a typed value, short enough to
         * stay usable in a picker. Index 0 is "unset", matching the other trackers.
         */
        private val SCORE_LIST: ImmutableList<String> = (
            listOf(UNSET_SCORE) + (2..20).map { (it / 2.0).toString() }
            ).toImmutableList()

        // MyMangaList user-status strings (see ContentConstants.UserContent in that app).
        // Read-only: used solely to display a sensible status in Mihon's bind sheet. Mihon never
        // writes status back to MyMangaList — chapter progress is the only thing synced outward.
        private const val MML_COMPLETED = "Completed"
        private const val MML_WANT_TO_READ = "Want to read"
        private const val MML_WAITING_FOR_MORE = "Waiting for more"
        private const val MML_WAITING_NEW_SEASON = "Waiting new season"

        fun mmlToTrackStatus(status: String?): Long = when (status) {
            MML_COMPLETED -> COMPLETED
            MML_WANT_TO_READ -> WANT_TO_READ
            MML_WAITING_FOR_MORE, MML_WAITING_NEW_SEASON -> WAITING
            else -> READING
        }
    }
}
