package eu.kanade.tachiyomi.ui.deeplink

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.track.interactor.GetMangaByTrackerEntry

/**
 * Resolves an incoming `mihon://track` deep link to the library entries linked
 * to that tracker entry. See [TrackerDeepLinkScreen] for how each outcome is
 * presented.
 */
@AssistedInject
class TrackerDeepLinkViewModel(
    @Assisted private val trackerId: Long,
    @Assisted private val remoteId: Long,
    @Assisted private val title: String,
    private val getMangaByTrackerEntry: GetMangaByTrackerEntry,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow<State>(State.Loading)

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(trackerId: Long, remoteId: Long, title: String): TrackerDeepLinkViewModel
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val manga = getMangaByTrackerEntry.await(trackerId, remoteId, title)
            state.value = State.Result(manga)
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
