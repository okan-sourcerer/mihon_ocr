package eu.kanade.tachiyomi.ui.deeplink

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.update
import mihon.core.viewmodel.StateViewModel
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetMangaByTrackerEntry
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Resolves an incoming `mihon://track` deep link to the library entries linked
 * to that tracker entry. See [TrackerDeepLinkScreen] for how each outcome is
 * presented.
 */
class TrackerDeepLinkViewModel(
    private val trackerId: Long,
    private val remoteId: Long,
    private val title: String,
    private val getMangaByTrackerEntry: GetMangaByTrackerEntry = Injekt.get(),
) : StateViewModel<TrackerDeepLinkViewModel.State>(State.Loading) {

    companion object {
        val TRACKER_ID_KEY = CreationExtras.Key<Long>()
        val REMOTE_ID_KEY = CreationExtras.Key<Long>()
        val TITLE_KEY = CreationExtras.Key<String>()

        val Factory = viewModelFactory {
            initializer {
                TrackerDeepLinkViewModel(
                    trackerId = get(TRACKER_ID_KEY)!!,
                    remoteId = get(REMOTE_ID_KEY)!!,
                    title = get(TITLE_KEY).orEmpty(),
                )
            }
        }
    }

    init {
        viewModelScope.launchIO {
            val manga = getMangaByTrackerEntry.await(trackerId, remoteId, title)
            mutableState.update { State.Result(manga) }
        }
    }

    sealed interface State {
        @Immutable
        data object Loading : State

        /** Empty when nothing in the library is tracked against this entry. */
        @Immutable
        data class Result(val manga: List<Manga>) : State
    }
}
