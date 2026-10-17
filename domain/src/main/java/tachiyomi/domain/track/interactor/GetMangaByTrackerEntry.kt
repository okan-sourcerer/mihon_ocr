package tachiyomi.domain.track.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.track.repository.TrackRepository

/**
 * Resolves a tracker entry back to the library entries linked to it — the
 * reverse of the usual "which tracker entry does this manga have?" direction.
 *
 * Used when another app deep links into a series by tracker identity rather
 * than by source URL. The mapping is genuinely one-to-many: the same remote
 * entry can be tracked against several library entries (typically the same
 * series added from different sources), so callers must handle a list.
 */
@Inject
class GetMangaByTrackerEntry(
    private val trackRepository: TrackRepository,
    private val mangaRepository: MangaRepository,
) {

    /**
     * @param trackerId the tracker's own id, matching `Tracker.id` (and the
     * `sync_id` column) — e.g. 2 for AniList.
     * @param remoteId the series id on that tracker.
     * @param title optional; when the tracker link resolves to nothing, entries
     * with this exact title are returned instead.
     */
    suspend fun await(trackerId: Long, remoteId: Long, title: String? = null): List<Manga> {
        val tracked = trackRepository.getMangaIdsByRemoteId(trackerId, remoteId)
            .mapNotNull { mangaId ->
                runCatching { mangaRepository.getMangaById(mangaId) }.getOrNull()
            }
        if (tracked.isNotEmpty() || title.isNullOrBlank()) return tracked

        // Nothing is linked to the tracker entry, but the series may still exist
        // locally — read once from a source and never added to the library, so
        // never tracked. Matching on title keeps that entry (and its reading
        // history) instead of sending the user to a fresh source search.
        return mangaRepository.getMangaByTitle(title)
    }
}
