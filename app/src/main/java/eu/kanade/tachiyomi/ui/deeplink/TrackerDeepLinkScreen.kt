package eu.kanade.tachiyomi.ui.deeplink

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.manga.components.BaseMangaListItem
import mihon.core.navigation.GlobalSearchRoute
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.MangaRoute
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen

/**
 * Landing screen for a `mihon://track` deep link — opens the library entry
 * linked to a tracker entry.
 *
 * The tracker-to-library mapping is one-to-many, so this handles three
 * outcomes: exactly one match goes straight to the series (the common case, and
 * the screen isn't left on the back stack); several show a picker; none falls
 * back to a global search on [fallbackQuery] when the sender supplied a title,
 * so a series that isn't in the library yet is still actionable.
 */
@Composable
fun TrackerDeepLinkScreen(trackerId: Long, remoteId: Long, fallbackQuery: String) {
    val navigator = LocalNavigator.current

    val viewModel = assistedMetroViewModel<TrackerDeepLinkViewModel, TrackerDeepLinkViewModel.Factory> {
        create(trackerId = trackerId, remoteId = remoteId, title = fallbackQuery)
    }
    val state by viewModel.state.collectAsState()

    Scaffold(
        topBar = { scrollBehavior ->
            AppBar(
                title = stringResource(MR.strings.track_deeplink_title),
                navigateUp = navigator::pop,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { contentPadding ->
        when (val current = state) {
            is TrackerDeepLinkViewModel.State.Loading -> {
                LoadingScreen(Modifier.padding(contentPadding))
            }
            is TrackerDeepLinkViewModel.State.Result -> {
                val manga = current.manga
                when {
                    // Navigated away in the effect below
                    manga.size == 1 || (manga.isEmpty() && fallbackQuery.isNotBlank()) -> {
                        LoadingScreen(Modifier.padding(contentPadding))
                    }
                    manga.isEmpty() -> {
                        EmptyScreen(
                            stringRes = MR.strings.track_deeplink_not_found,
                            modifier = Modifier.padding(contentPadding),
                        )
                    }
                    else -> {
                        LazyColumn(
                            contentPadding = contentPadding,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            items(manga, key = { it.id }) {
                                BaseMangaListItem(
                                    manga = it,
                                    onClickItem = {
                                        navigator.replace(MangaRoute(it.id, true))
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(state) {
        val manga = (state as? TrackerDeepLinkViewModel.State.Result)?.manga ?: return@LaunchedEffect
        when {
            manga.size == 1 -> navigator.replace(MangaRoute(manga.first().id, true))
            manga.isEmpty() && fallbackQuery.isNotBlank() -> navigator.replace(GlobalSearchRoute(fallbackQuery))
        }
    }
}
