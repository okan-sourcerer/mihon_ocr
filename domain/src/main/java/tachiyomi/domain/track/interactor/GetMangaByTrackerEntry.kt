package tachiyomi.domain.track.interactor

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
class GetMangaByTrackerEntry(
    private val trackRepository: TrackRepository,
    private val mangaRepository: MangaRepository,
) {

    /**
     * @param trackerId the tracker's own id, matching `Tracker.id` (and the
     * `sync_id` column) — e.g. 2 for AniList.
     * @param remoteId the series id on that tracker.
     */
    suspend fun await(trackerId: Long, remoteId: Long): List<Manga> {
        return trackRepository.getMangaIdsByRemoteId(trackerId, remoteId)
            .mapNotNull { mangaId ->
                runCatching { mangaRepository.getMangaById(mangaId) }.getOrNull()
            }
    }
}
