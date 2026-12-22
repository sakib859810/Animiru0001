package eu.kanade.tachiyomi.ui.browse.source.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.navigation3.runtime.result.ResultEffect
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.anime.DuplicateAnimeDialog
import eu.kanade.presentation.browse.BrowseSourceContent
import eu.kanade.presentation.browse.MissingSourceScreen
import eu.kanade.presentation.browse.components.BrowseSourceToolbar
import eu.kanade.presentation.browse.components.RemoveAnimeDialog
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter as SourceModelFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Listing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import mihon.core.navigation.AnimeRoute
import mihon.core.navigation.CategoryRoute
import mihon.core.navigation.LocalAssistUrl
import mihon.core.navigation.LocalNavigator
import mihon.core.navigation.MigrateSeasonSelectRoute
import mihon.core.navigation.SourcePreferencesRoute
import mihon.core.navigation.WebViewRoute
import mihon.feature.migration.dialog.MigrateAnimeDialog
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.FilterList
import mihon.icons.materialsymbols.rounded.Verified
import mihon.icons.materialsymbols.roundedfilled.Favorite
import mihon.presentation.core.util.collectAsLazyPagingItems
import tachiyomi.core.common.Constants
import tachiyomi.domain.source.model.StubSource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.source.local.LocalSource

@Composable
fun BrowseSourceScreen(
    sourceId: Long,
    listingQuery: String?,
) {
    val viewModel = assistedMetroViewModel<BrowseSourceViewModel, BrowseSourceViewModel.Factory> {
        create(sourceId = sourceId, listingQuery = listingQuery)
    }
    val state by viewModel.state.collectAsState()

    val navigator = LocalNavigator.current
    val setAssistUrl = LocalAssistUrl.current
    val navigateUp: () -> Unit = {
        when {
            !state.isUserQuery && state.toolbarQuery != null -> viewModel.setToolbarQuery(null)
            else -> navigator.pop()
        }
    }

    val source = state.source
    if (source == null) {
        LoadingScreen()
        return
    }

    if (source is StubSource) {
        MissingSourceScreen(
            source = source,
            navigateUp = navigateUp,
        )
        return
    }

    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val uriHandler = LocalUriHandler.current
    val snackbarHostState = remember { SnackbarHostState() }

    val onHelpClick = { uriHandler.openUri(LocalSource.HELP_URL) }
    val onWebViewClick = f@{
        val httpSource = source as? AnimeHttpSource ?: return@f
        navigator.push(
            WebViewRoute(
                url = httpSource.getHomeUrl(),
                initialTitle = httpSource.name,
                sourceId = httpSource.id,
            ),
        )
    }

    LaunchedEffect(source) {
        setAssistUrl((source as? AnimeHttpSource)?.getHomeUrl())
    }

    // AY -->
    var topBarHeight by remember { mutableIntStateOf(0) }
    // <-- AY
    val tabScrollState = rememberScrollState()
    Scaffold(
        topBar = {
            Column(
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surface)
                    .pointerInput(Unit) {}
                    // AY -->
                    .onSizeChanged { topBarHeight = it.height },
                // <-- AY
            ) {
                BrowseSourceToolbar(
                    searchQuery = state.toolbarQuery,
                    onSearchQueryChange = viewModel::setToolbarQuery,
                    source = source,
                    displayMode = viewModel.displayMode,
                    onDisplayModeChange = { viewModel.displayMode = it },
                    navigateUp = navigateUp,
                    onWebViewClick = onWebViewClick,
                    onHelpClick = onHelpClick,
                    onSettingsClick = { navigator.push(SourcePreferencesRoute(sourceId)) },
                    onSearch = viewModel::search,
                )

                // Dynamic top tab bar: listing modes + top-level filter categories
                Row(
                    modifier = Modifier
                        .horizontalScroll(tabScrollState)
                        .padding(horizontal = MaterialTheme.padding.small),
                    horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                ) {
                    val tabs = computeSourceTabs(state.listing, state.filters, source, viewModel)
                    tabs.forEach { tab ->
                        FilterChip(
                            selected = tab.selected,
                            onClick = tab.onClick,
                            leadingIcon = {
                                tab.icon?.let {
                                    Icon(
                                        imageVector = it,
                                        contentDescription = null,
                                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                                    )
                                }
                            },
                            label = { Text(text = tab.label) },
                        )
                    }
                }

                HorizontalDivider()
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { paddingValues ->
        BrowseSourceContent(
            source = source,
            animeList = viewModel.animePagerFlowFlow.collectAsLazyPagingItems(),
            columns = viewModel.getColumnsPreference(LocalConfiguration.current.orientation),
            // AY -->
            entries = viewModel.getColumnsPreferenceForCurrentOrientation(LocalConfiguration.current.orientation),
            topBarHeight = topBarHeight,
            // <-- AY
            displayMode = viewModel.displayMode,
            snackbarHostState = snackbarHostState,
            contentPadding = paddingValues,
            onWebViewClick = onWebViewClick,
            onHelpClick = { uriHandler.openUri(Constants.URL_HELP) },
            onLocalSourceHelpClick = onHelpClick,
            onAnimeClick = { navigator.push(AnimeRoute(it.id, true)) },
            onAnimeLongClick = { anime ->
                scope.launch(Dispatchers.IO) {
                    val match = viewModel.getDuplicateLibraryAnime(anime)
                    when {
                        anime.favorite -> viewModel.setDialog(BrowseSourceViewModel.Dialog.RemoveAnime(anime))
                        match.hasMatches -> viewModel.setDialog(
                            BrowseSourceViewModel.Dialog.AddDuplicateAnime(anime, match),
                        )

                        else -> viewModel.addFavorite(anime)
                    }
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                }
            },
        )
    }

    val onDismissRequest = { viewModel.setDialog(null) }
    when (val dialog = state.dialog) {
        is BrowseSourceViewModel.Dialog.Filter -> {
            SourceFilterDialog(
                onDismissRequest = onDismissRequest,
                filters = state.filters,
                onReset = viewModel::resetFilters,
                onFilter = { viewModel.search(filters = state.filters) },
                onUpdate = viewModel::setFilters,
            )
        }

        is BrowseSourceViewModel.Dialog.AddDuplicateAnime -> {
            DuplicateAnimeDialog(
                duplicates = dialog.match.visible,
                protectedCount = dialog.match.protectedCount,
                onDismissRequest = onDismissRequest,
                onOpenAnime = { navigator.push(AnimeRoute(it.id)) },
                onMerge = {
                    viewModel.setDialog(BrowseSourceViewModel.Dialog.Migrate(dialog.anime, it))
                },
                onKeepSeparate = { viewModel.addFavorite(dialog.anime) },
            )
        }

        is BrowseSourceViewModel.Dialog.Migrate -> {
            MigrateAnimeDialog(
                current = dialog.current,
                target = dialog.target,
                // Initiated from the context of [dialog.target] so we show [dialog.current].
                onClickTitle = { navigator.push(AnimeRoute(dialog.current.id)) },
                // AY -->
                onClickSeasons = { navigator.push(MigrateSeasonSelectRoute(dialog.current.id, dialog.target.id)) },
                // <-- AY
                onDismissRequest = onDismissRequest,
            )
        }

        is BrowseSourceViewModel.Dialog.RemoveAnime -> {
            RemoveAnimeDialog(
                onDismissRequest = onDismissRequest,
                onConfirm = {
                    viewModel.changeAnimeFavorite(dialog.anime)
                },
                animeToRemove = dialog.anime,
            )
        }

        is BrowseSourceViewModel.Dialog.ChangeAnimeCategory -> {
            ChangeCategoryDialog(
                initialSelection = dialog.initialSelection,
                onDismissRequest = onDismissRequest,
                onEditCategories = { navigator.push(CategoryRoute) },
                onConfirm = { include, _ ->
                    viewModel.changeAnimeFavorite(dialog.anime)
                    viewModel.moveAnimeToCategories(dialog.anime, include)
                },
            )
        }

        else -> {}
    }

    ResultEffect<BrowseSearchEvent> {
        if (it.genre) viewModel.searchGenre(it.query) else viewModel.search(it.query)
    }
}

data class BrowseSearchEvent(val query: String, val genre: Boolean = false)


// -- Dynamic top tab definitions -------------------------------------------------

private data class BrowseSourceTab(
    val label: String,
    val selected: Boolean,
    val onClick: () -> Unit,
    val icon: ImageVector? = null,
)

/**
 * Builds the dynamic top tab row for the active source: listing modes (Popular / Latest)
 * plus one chip per top-level category-style value (e.g. Movies, TV Shows, Dubbed) and
 * an always-visible filter sheet chip. Single taps switch the listing.
 */
@Composable
private fun computeSourceTabs(
    listing: Listing,
    filters: AnimeFilterList,
    source: AnimeSource,
    viewModel: BrowseSourceViewModel,
): List<BrowseSourceTab> {
    val tabs = mutableListOf(
        BrowseSourceTab(
            label = stringResource(MR.strings.popular),
            selected = listing == Listing.Popular,
            onClick = {
                viewModel.resetFilters()
                viewModel.setListing(Listing.Popular)
            },
            icon = MaterialSymbols.RoundedFilled.Favorite,
        ),
    )

    if (source.supportsLatest) {
        tabs += BrowseSourceTab(
            label = stringResource(MR.strings.latest),
            selected = listing == Listing.Latest,
            onClick = {
                viewModel.resetFilters()
                viewModel.setListing(Listing.Latest)
            },
            icon = MaterialSymbols.Rounded.Verified,
        )
    }

    for (filter in filters) {
        if (filter !is SourceModelFilter.Select<*>) continue
        val values = filter.values.filterIsInstance<String>()
        if (values.size !in 2..12) continue
        values.forEachIndexed { idx, value ->
            tabs += BrowseSourceTab(
                label = value,
                selected = filter.state == idx && listing is Listing.Search,
                onClick = { viewModel.selectFilterValue(filter.name, value) },
            )
        }
    }

    tabs += BrowseSourceTab(
        label = stringResource(MR.strings.action_filter),
        selected = listing is Listing.Search,
        onClick = viewModel::openFilterSheet,
        icon = MaterialSymbols.Rounded.FilterList,
    )

    return tabs
}
