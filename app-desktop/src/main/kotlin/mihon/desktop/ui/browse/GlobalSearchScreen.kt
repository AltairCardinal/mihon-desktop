package mihon.desktop.ui.browse

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import coil3.compose.AsyncImage
import eu.kanade.tachiyomi.network.SourceCompatibilityException
import eu.kanade.tachiyomi.network.SourceFailureIdentity
import eu.kanade.tachiyomi.network.SourceOperationPhase
import eu.kanade.tachiyomi.network.guardSourceOperation
import eu.kanade.tachiyomi.network.inspectSourceFailure
import eu.kanade.tachiyomi.network.rethrowSourceControlFailure
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import mihon.desktop.LocalDesktopUiDependencies
import mihon.desktop.domain.SaveSourceMangaForDetails
import mihon.desktop.extension.InstalledExtension
import mihon.desktop.network.DesktopSourceLoginSessionFactory
import mihon.desktop.platform.DesktopExternalActionTarget
import mihon.desktop.settings.BROWSE_RECENT_SEARCH_LIMIT
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.ui.authors.AuthorDetailScreen
import mihon.desktop.ui.authors.LanguageArchiveFilter
import mihon.desktop.ui.library.MangaDetailScreen
import mihon.desktop.ui.source.desktopSourceErrorMessage
import mihon.domain.error.AppError
import tachiyomi.domain.creator.model.CreatorIdentityOption
import tachiyomi.domain.creator.model.CreatorMention
import tachiyomi.domain.creator.model.CreatorMentionEvidence
import tachiyomi.domain.creator.model.CreatorMentionResolution
import tachiyomi.domain.creator.model.CreatorMetadataField
import tachiyomi.domain.creator.model.CreatorRelationVerification
import tachiyomi.domain.creator.model.CreatorRole
import tachiyomi.domain.creator.service.CreatorNameNormalizer
import tachiyomi.domain.creator.service.CreatorSourceCapability
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.GlobalSearchSourceFilter
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.SourceMetadataSnapshot
import tachiyomi.domain.source.service.SourcePageError
import tachiyomi.domain.source.service.SourceQueryState
import tachiyomi.domain.source.service.SourceRecoveryAction
import tachiyomi.domain.source.service.recordSourceFailureDiagnostics
import tachiyomi.domain.source.service.sourceFailureIdentity
import tachiyomi.domain.source.service.sourceRecoveryAction
import tachiyomi.domain.source.service.toSourceAppError
import tachiyomi.domain.source.service.withSourceFailureIdentity
import tachiyomi.i18n.MR

/** Result group from one source. */
data class SourceSearchResult(
    val source: Source,
    val results: List<Manga>,
    val kind: GlobalSearchRowKind,
    val error: SourcePageError? = null,
    val recoveryIntent: DesktopSourceRecoveryIntent = DesktopSourceRecoveryIntent.None,
    val listedByUrl: Map<String, SManga> = emptyMap(),
    val retryMaterialization: Boolean = false,
    val metadata: SourceMetadataSnapshot? = null,
    val request: tachiyomi.domain.source.service.SourcePageRequest? = null,
)

enum class GlobalSearchRowKind { Loading, Empty, Content, Error }

internal sealed interface CanonicalSearchResult {
    val generation: Long
    data class Content(
        override val generation: Long,
        val items: List<Manga>,
        val listedByUrl: Map<String, SManga>,
    ) : CanonicalSearchResult
    data class Failure(
        override val generation: Long,
        val cause: Throwable,
        val error: AppError = AppError.Unknown(cause),
    ) : CanonicalSearchResult
}

internal class SourceResultMaterializer(
    private val scope: CoroutineScope,
    private val persist: suspend (List<SManga>, Long) -> List<Manga>,
) {
    val results = mutableStateMapOf<Long, CanonicalSearchResult>()
    private val requests = mutableMapOf<Long, List<SManga>>()
    private val requestIdentities = mutableMapOf<Long, SourceFailureIdentity>()
    private val jobs = mutableMapOf<Long, Job>()
    private val activeAttempts = mutableMapOf<Long, Long>()
    private var activeGeneration = 0L
    private var nextAttempt = 0L

    fun sync(state: DesktopGlobalSearchState) {
        sync(state.generation, state.queryStates, state.sourceIdentities)
    }

    fun sync(generation: Long, queryStates: Map<Long, SourceQueryState?>) {
        sync(generation, queryStates, emptyMap())
    }

    private fun sync(
        generation: Long,
        queryStates: Map<Long, SourceQueryState?>,
        identities: Map<Long, SourceFailureIdentity>,
    ) {
        if (activeGeneration != generation) {
            jobs.values.forEach(Job::cancel)
            jobs.clear()
            requests.clear()
            requestIdentities.clear()
            activeAttempts.clear()
            results.clear()
            activeGeneration = generation
        }
        queryStates.forEach { (sourceId, queryState) ->
            if (queryState is SourceQueryState.Content) {
                val listed = queryState.items
                val previous = requests[sourceId]
                if (previous == null || previous.size != listed.size ||
                    previous.indices.any { previous[it] !== listed[it] }
                ) {
                    requests[sourceId] = listed
                    requestIdentities[sourceId] = identities[sourceId] ?: SourceFailureIdentity(sourceId = sourceId)
                    start(sourceId, listed)
                }
            }
        }
    }

    fun retry(sourceId: Long) {
        results.remove(sourceId)
        requests[sourceId]?.let { start(sourceId, it) }
    }

    fun close() {
        jobs.values.forEach(Job::cancel)
        jobs.clear()
        activeAttempts.clear()
    }

    private fun start(sourceId: Long, listed: List<SManga>) {
        val expectedGeneration = activeGeneration
        val expectedAttempt = ++nextAttempt
        val identity = requestIdentities[sourceId] ?: SourceFailureIdentity(sourceId = sourceId)
        activeAttempts[sourceId] = expectedAttempt
        jobs[sourceId]?.cancel()
        jobs[sourceId] = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val listedByUrl = linkedMapOf<String, SManga>()
                listed.forEach { manga ->
                    val url = guardSourceOperation(SourceOperationPhase.SEARCH) { manga.url }
                    if (url !in listedByUrl) listedByUrl[url] = manga
                }
                // Persist uses the original extension objects; storage itself is outside the source guard.
                val canonical = persist(listedByUrl.values.toList(), sourceId)
                if (activeGeneration == expectedGeneration && activeAttempts[sourceId] == expectedAttempt) {
                    results[sourceId] = CanonicalSearchResult.Content(
                        expectedGeneration,
                        canonical,
                        listedByUrl,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                error.rethrowSourceControlFailure()
                val appError = if (error.inspectSourceFailure().causes.any { it is SourceCompatibilityException }) {
                    error.toSourceAppError().withSourceFailureIdentity(identity)
                } else {
                    AppError.Unknown(error)
                }
                if (activeGeneration == expectedGeneration && activeAttempts[sourceId] == expectedAttempt) {
                    results[sourceId] = CanonicalSearchResult.Failure(expectedGeneration, error, appError)
                    appError.recordSourceFailureDiagnostics(::logSourceCompatibility)
                }
            }
        }
    }
}

internal data class GlobalSearchUiState(
    val loading: Boolean = false,
    val empty: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val results: List<SourceSearchResult> = emptyList(),
)

internal object GlobalSearchStateProjector {
    fun projectPrepared(
        metadata: List<SourceMetadataSnapshot>,
        state: DesktopGlobalSearchState,
        canonicalResults: Map<Long, CanonicalSearchResult> = emptyMap(),
        pinnedIds: Set<String> = emptySet(),
        onlyShowHasResults: Boolean = false,
    ): GlobalSearchUiState {
        val allRows = metadata.map { snapshot ->
            val source = snapshot.source
            val id = snapshot.sourceId
            if (id == null) {
                return@map SourceSearchResult(
                    source,
                    emptyList(),
                    GlobalSearchRowKind.Error,
                    SourcePageError(snapshot.error ?: AppError.Unknown(), SourceRecoveryAction.None),
                    metadata = snapshot,
                )
            }
            val row = when (val queryState = state.queryStates[id]) {
                null, is SourceQueryState.Loading -> SourceSearchResult(
                    source,
                    emptyList(),
                    GlobalSearchRowKind.Loading,
                )
                is SourceQueryState.Empty -> SourceSearchResult(source, emptyList(), GlobalSearchRowKind.Empty)
                is SourceQueryState.Content -> when (
                    val canonical = canonicalResults[id]?.takeIf {
                        it.generation ==
                            state.generation
                    }
                ) {
                    null -> SourceSearchResult(source, emptyList(), GlobalSearchRowKind.Loading, queryState.pageError)
                    is CanonicalSearchResult.Content -> SourceSearchResult(
                        source,
                        canonical.items,
                        if (canonical.items.isEmpty()) GlobalSearchRowKind.Empty else GlobalSearchRowKind.Content,
                        queryState.pageError,
                        recoveryIntent(queryState.request, queryState.pageError?.recoveryAction),
                        canonical.listedByUrl,
                    )
                    is CanonicalSearchResult.Failure -> SourceSearchResult(
                        source,
                        emptyList(),
                        GlobalSearchRowKind.Error,
                        SourcePageError(canonical.error, canonical.error.sourceRecoveryAction()),
                        retryMaterialization = canonical.error.sourceRecoveryAction() == SourceRecoveryAction.Retry,
                    )
                }
                is SourceQueryState.Failure -> SourceSearchResult(
                    source,
                    emptyList(),
                    GlobalSearchRowKind.Error,
                    SourcePageError(queryState.error, queryState.recoveryAction),
                    recoveryIntent(queryState.request, queryState.recoveryAction),
                )
            }
            row.copy(metadata = snapshot, request = state.queryStates[id]?.request)
        }.sortedWith(
            compareBy<SourceSearchResult>(
                { it.kind != GlobalSearchRowKind.Content },
                { it.metadata?.sourceId?.toString() !in pinnedIds },
                { "${it.metadata?.name.orEmpty().lowercase()} (${it.metadata?.language.orEmpty()})" },
            ),
        )
        val completed = allRows.count { it.kind != GlobalSearchRowKind.Loading }
        val loading = state.isSearching || completed < metadata.size
        val visibleRows = if (onlyShowHasResults) {
            allRows.filter { it.kind == GlobalSearchRowKind.Content }
        } else {
            allRows
        }
        return GlobalSearchUiState(
            loading = loading,
            empty = state.generation > 0 && allRows.isNotEmpty() &&
                completed == metadata.size && allRows.all { it.kind == GlobalSearchRowKind.Empty },
            completed = completed,
            total = metadata.size,
            results = visibleRows,
        )
    }

    fun project(
        sources: List<Source>,
        state: DesktopGlobalSearchState,
        canonicalResults: Map<Long, CanonicalSearchResult> = emptyMap(),
        pinnedIds: Set<String> = emptySet(),
        onlyShowHasResults: Boolean = false,
    ): GlobalSearchUiState = projectPrepared(
        sources.map { source ->
            state.sourceMetadata.firstOrNull { it.source === source }
                ?: prepareLegacySearchSource(source)
        },
        state,
        canonicalResults,
        pinnedIds,
        onlyShowHasResults,
    )

    private fun recoveryIntent(
        request: tachiyomi.domain.source.service.SourcePageRequest,
        action: SourceRecoveryAction?,
    ): DesktopSourceRecoveryIntent = when (action) {
        SourceRecoveryAction.Retry -> DesktopSourceRecoveryIntent.Retry(request)
        // Resolve the extension-owned login target only in the explicit recovery action.
        SourceRecoveryAction.OpenLogin -> DesktopSourceRecoveryIntent.None
        SourceRecoveryAction.None, null -> DesktopSourceRecoveryIntent.None
    }
}

internal val LocalGlobalSearchCoordinatorFactory =
    staticCompositionLocalOf<(SourceMangaSearchService) -> DesktopGlobalSearchCoordinator> {
        { service -> DesktopGlobalSearchCoordinator(service) }
    }

internal typealias SourceResultMaterializerFactory = (
    CoroutineScope,
    suspend (List<SManga>, Long) -> List<Manga>,
) -> SourceResultMaterializer

internal val LocalSourceResultMaterializerFactory = staticCompositionLocalOf<SourceResultMaterializerFactory> {
    { scope, persist -> SourceResultMaterializer(scope, persist) }
}

/** Searches all installed sources simultaneously, grouped by source. */
class GlobalSearchScreen(
    internal val initialQuery: String = "",
    internal val initialSearchMode: GlobalSearchMode = GlobalSearchMode.MANGA,
) : Screen {

    /**
     * Search state that survives navigation, so returning from a manga detail restores the
     * previous results instead of searching every source again.
     */
    internal val session = DesktopGlobalSearchSession(initialQuery, initialSearchMode)

    companion object {
        internal fun fromExternalActionTarget(target: DesktopExternalActionTarget.GlobalSearch) =
            GlobalSearchScreen(target.query)
    }

    internal suspend fun search(
        sourceManager: SourceManager,
        appPreferences: DesktopAppPreferences,
        coordinator: DesktopGlobalSearchCoordinator,
        query: String,
        onStarted: (Long, List<Source>) -> Unit,
    ) = executeSearch(
        prepareGlobalSearchSources(
            sourceManager,
            appPreferences.enabledLanguages.get(),
            appPreferences.disabledSources.get(),
            appPreferences.pinnedSources.get(),
            GlobalSearchSourceFilter.All,
        ),
        coordinator,
        query,
        GlobalSearchSourceFilter.All,
        onStarted = onStarted,
    )

    private suspend fun executeSearch(
        sources: List<SourceMetadataSnapshot>,
        coordinator: DesktopGlobalSearchCoordinator,
        query: String,
        sourceFilter: GlobalSearchSourceFilter,
        installed: List<InstalledExtension> = emptyList(),
        onStarted: (Long, List<Source>) -> Unit,
    ) {
        var started = false
        coordinator.searchPrepared(sources, query, sourceFilter, installed) { state ->
            if (!started) {
                started = true
                onStarted(state.generation, sources.map { it.source })
            }
        }
    }

    internal suspend fun retry(
        coordinator: DesktopGlobalSearchCoordinator,
        source: Source,
        intent: DesktopSourceRecoveryIntent,
        sessionFactory: DesktopSourceLoginSessionFactory,
    ) {
        if (intent !is DesktopSourceRecoveryIntent.Retry) return
        val id = coordinator.state.sourceMetadata.firstOrNull { it.source === source }?.sourceId ?: return
        val child = coordinator.coordinatorFor(id) ?: return
        SourceBrowseRecoveryController(
            child,
            DesktopSourceLoginController(sessionFactory, child),
        ).recover(source, intent)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val dependencies = LocalDesktopUiDependencies.current
        val sourceManager = dependencies.sourceManager
        val appPreferences = dependencies.appPreferences
        val sourceMangaSearchService = dependencies.sourceMangaSearchService
        val saveSourceMangaForDetails = dependencies.saveSourceMangaForDetails
        val getManga = dependencies.getManga
        val sourceLoginSessionFactory = dependencies.sourceLoginSessionFactory
        val scope = rememberCoroutineScope()

        var pendingIdentityChoice by remember { mutableStateOf<PendingAuthorIdentityChoice?>(null) }
        var authorActionError by remember { mutableStateOf<String?>(null) }
        var openingMangaUrl by remember { mutableStateOf<String?>(null) }
        val coordinatorFactory = LocalGlobalSearchCoordinatorFactory.current
        val materializerFactory = LocalSourceResultMaterializerFactory.current
        val session = this.session
        val searchFocusRequester = remember { FocusRequester() }
        // Search state, retained across navigation like the Android screen model.
        val query by session.query
        var queryInput by session.queryInput
        var searchMode by session.searchMode
        var mangaLanguageFilter by session.mangaLanguageFilter
        var authorIdentityFilter by session.authorIdentityFilter
        var sourceFilter by session.sourceFilter
        val queryCoordinator = remember(session, sourceMangaSearchService, coordinatorFactory) {
            session.coordinator(coordinatorFactory, sourceMangaSearchService)
        }
        val authorCoordinator = remember(session, dependencies.creatorDiscoverySourcePort) {
            session.authorCoordinator(dependencies.creatorDiscoverySourcePort)
        }
        val authorSearchState by authorCoordinator?.state?.collectAsState()
            ?: remember { mutableStateOf(AuthorGlobalSearchState()) }
        val resultMaterializer = remember(session, saveSourceMangaForDetails, materializerFactory) {
            session.materializer(materializerFactory, saveSourceMangaForDetails::awaitSearchResults)
        }
        val searchState by queryCoordinator.states.collectAsState()
        LaunchedEffect(searchState.generation, searchState.publicationOrdinal) {
            resultMaterializer.sync(searchState)
        }
        val onlyShowHasResults by appPreferences.globalSearchFilterState.changes().collectAsState(
            initial = appPreferences.globalSearchFilterState.get(),
        )
        val recentSearchesPreference = appPreferences.browseRecentSearches
        val recentSearches by recentSearchesPreference.changes().collectAsState(
            initial = recentSearchesPreference.get(),
        )
        var historyExpanded by remember { mutableStateOf(false) }
        var searchInputFocused by remember { mutableStateOf(false) }
        val searchUiState = GlobalSearchStateProjector.projectPrepared(
            searchState.sourceMetadata,
            searchState,
            resultMaterializer.results,
            pinnedIds = appPreferences.pinnedSources.get(),
            onlyShowHasResults = onlyShowHasResults,
        )
        var activeRecoveryController by remember { mutableStateOf<SourceBrowseRecoveryController?>(null) }
        var sourceLoginUiState by remember { mutableStateOf<DesktopSourceLoginUiState?>(null) }
        val loginUiActions = remember {
            DesktopSourceLoginUiActions(
                { attempt, header -> activeRecoveryController?.submitCookies(attempt, header) ?: false },
                { attempt -> activeRecoveryController?.cancel(attempt) ?: false },
            )
        }
        val loginCopy = remember { desktopSourceLoginCopy { it.localized() } }

        pendingIdentityChoice?.let { pending ->
            AlertDialog(
                onDismissRequest = { pendingIdentityChoice = null },
                title = { Text(MR.strings.desktop_ui_choose_author_identity.localized()) },
                text = {
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(pending.options, key = CreatorIdentityOption::id) { option ->
                            ListItem(
                                headlineContent = { Text(option.displayName) },
                                supportingContent = { Text(option.aliases.joinToString()) },
                                modifier = Modifier.clickable {
                                    scope.launch {
                                        dependencies.manageCreatorIdentity?.select(
                                            pending.manga,
                                            pending.mention,
                                            option.id,
                                        )
                                        dependencies.setCreatorFollow.await(option.id, true)
                                        pendingIdentityChoice = null
                                        navigator.push(AuthorDetailScreen(option.id))
                                    }
                                },
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            scope.launch {
                                val creatorId = dependencies.manageCreatorIdentity?.createDistinct(
                                    pending.manga,
                                    pending.mention,
                                ) ?: return@launch
                                dependencies.setCreatorFollow.await(creatorId, true)
                                pendingIdentityChoice = null
                                navigator.push(AuthorDetailScreen(creatorId))
                            }
                        },
                    ) { Text(MR.strings.desktop_ui_create_distinct_author.localized()) }
                },
                dismissButton = {
                    TextButton(onClick = { pendingIdentityChoice = null }) {
                        Text(MR.strings.action_cancel.localized())
                    }
                },
            )
        }

        DisposableEffect(queryCoordinator, resultMaterializer) {
            onDispose {
                // The session outlives the composition so the results survive navigation.
                // The coordinator is only released once the screen leaves the navigator.
                if (navigator.items.none { it === this@GlobalSearchScreen }) {
                    queryCoordinator.close()
                    resultMaterializer.close()
                }
            }
        }

        fun launchSearch(q: String, filter: GlobalSearchSourceFilter = sourceFilter) {
            val normalizedQuery = q.trim()
            if (normalizedQuery.isEmpty()) return
            if (query != normalizedQuery) session.replaceQuery(normalizedQuery)
            session.markSearched()
            historyExpanded = false
            synchronized(recentSearchesPreference) {
                val current = recentSearchesPreference.get()
                val updated = recordRecentSearch(current, normalizedQuery)
                if (updated != current) recentSearchesPreference.set(updated)
            }
            // The session scope outlives this screen, so a search that is still running finishes
            // even after the user opened a manga from an earlier result.
            session.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (searchMode == GlobalSearchMode.AUTHOR) {
                    authorCoordinator?.search(normalizedQuery)
                    return@launch
                }
                val installed = dependencies.extensionPresentationService.installedExtensions.value
                val sources = prepareGlobalSearchSources(
                    sourceManager,
                    appPreferences.enabledLanguages.get(),
                    appPreferences.disabledSources.get(),
                    appPreferences.pinnedSources.get(),
                    filter,
                )
                executeSearch(sources, queryCoordinator, normalizedQuery, filter, installed) { _, _ -> }
            }
        }

        fun removeRecentSearch(recentQuery: String) {
            synchronized(recentSearchesPreference) {
                val current = recentSearchesPreference.get()
                val updated = current.filterNot { it == recentQuery }
                if (updated != current) recentSearchesPreference.set(updated)
            }
            historyExpanded = true
        }

        fun recover(sourceResult: SourceSearchResult) {
            scope.launch {
                val id = sourceResult.metadata?.sourceId ?: return@launch
                val child = queryCoordinator.coordinatorFor(id) ?: return@launch
                val intent = if (sourceResult.error?.recoveryAction == SourceRecoveryAction.OpenLogin) {
                    child.recoveryIntent(sourceResult.source, sourceResult.request)
                } else {
                    sourceResult.recoveryIntent
                }
                val controller = SourceBrowseRecoveryController(
                    child,
                    DesktopSourceLoginController(
                        sourceLoginSessionFactory,
                        child,
                        isCurrentSource = { requestId, original -> sourceManager.get(requestId) === original },
                    ),
                )
                var acceptedAttempt: DesktopSourceLoginAttempt? = null
                if (intent is DesktopSourceRecoveryIntent.OpenLogin) {
                    activeRecoveryController = controller
                }
                val result = controller.recover(sourceResult.source, intent) { attempt ->
                    acceptedAttempt = attempt
                    (intent as? DesktopSourceRecoveryIntent.OpenLogin)?.let { loginIntent ->
                        sourceLoginUiState = loginUiActions.open(attempt, loginIntent.url)
                    }
                }
                acceptedAttempt?.let { completedAttempt ->
                    sourceLoginUiState = sourceLoginUiState?.let {
                        loginUiActions.complete(it, completedAttempt, result)
                    }
                }
            }
        }

        SourceLoginDialogHost(
            state = sourceLoginUiState,
            currentState = { sourceLoginUiState },
            copy = loginCopy,
            actions = loginUiActions,
            onStateChange = { sourceLoginUiState = it },
        )

        // Auto-search if an initial query is provided. A session that already searched keeps its
        // results, so returning from a manga detail never searches again.
        LaunchedEffect(initialQuery) {
            if (initialQuery.isNotBlank() && !session.searched) launchSearch(initialQuery)
        }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(MR.strings.desktop_ui_global_search.localized()) },
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = MR.strings.action_bar_up_description.localized(),
                            )
                        }
                    },
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                // Search bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ExposedDropdownMenuBox(
                        expanded = historyExpanded && recentSearches.isNotEmpty(),
                        onExpandedChange = { historyExpanded = it },
                        modifier = Modifier
                            .weight(1f)
                            // Exit is observed before the text field collapses its selection.
                            .focusProperties { onExit = { searchInputFocused = false } }
                            .focusGroup(),
                    ) {
                        OutlinedTextField(
                            value = queryInput,
                            onValueChange = {
                                mihon.domain.easteregg.PigEasterEggTrigger.check(it.text)
                                // The text field collapses selection on blur; retain the user's
                                // range for refocus and navigation while accepting IME updates.
                                val leavingInput = !searchInputFocused || navigator.lastItem !== this@GlobalSearchScreen
                                queryInput = if (leavingInput && it.text == queryInput.text) {
                                    it.copy(selection = queryInput.selection)
                                } else {
                                    it
                                }
                            },
                            placeholder = { Text(MR.strings.desktop_ui_search_all_sources.localized()) },
                            singleLine = true,
                            modifier = Modifier
                                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable)
                                .focusRequester(searchFocusRequester)
                                .fillMaxWidth()
                                .onFocusChanged { focusState ->
                                    searchInputFocused = focusState.isFocused
                                    // Prefilled entry requests input focus without requesting history.
                                    // Explicit anchor clicks still use onExpandedChange above.
                                    if (
                                        focusState.isFocused &&
                                        (session.initialFocusRequested || initialQuery.isBlank())
                                    ) {
                                        historyExpanded = true
                                    }
                                }
                                .testTag(GLOBAL_SEARCH_INPUT_TAG)
                                .onKeyEvent { event ->
                                    if (event.key == Key.Enter) {
                                        launchSearch(query)
                                        true
                                    } else {
                                        false
                                    }
                                },
                        )
                        // Scaffold subcomposes this input; request focus only after it is attached.
                        LaunchedEffect(session) {
                            if (!session.initialFocusRequested) {
                                searchFocusRequester.requestFocus()
                                session.initialFocusRequested = true
                            }
                        }
                        ExposedDropdownMenu(
                            expanded = historyExpanded && recentSearches.isNotEmpty(),
                            onDismissRequest = { historyExpanded = false },
                            modifier = Modifier
                                .exposedDropdownSize()
                                .testTag(GLOBAL_SEARCH_HISTORY_TAG),
                        ) {
                            recentSearches.forEachIndexed { index, recentQuery ->
                                DropdownMenuItem(
                                    text = { Text(recentQuery) },
                                    onClick = {
                                        session.replaceQuery(recentQuery)
                                        launchSearch(recentQuery)
                                    },
                                    trailingIcon = {
                                        IconButton(
                                            onClick = { removeRecentSearch(recentQuery) },
                                            modifier = Modifier.testTag(globalSearchHistoryDeleteTag(index)),
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription =
                                                "${MR.strings.action_delete.localized()} $recentQuery",
                                            )
                                        }
                                    },
                                    modifier = Modifier.testTag(globalSearchHistoryItemTag(index)),
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = { launchSearch(query) },
                        modifier = Modifier.testTag(GLOBAL_SEARCH_SUBMIT_TAG),
                    ) {
                        Icon(Icons.Default.Search, contentDescription = MR.strings.action_search.localized())
                    }
                }
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = searchMode == GlobalSearchMode.MANGA,
                        onClick = { searchMode = GlobalSearchMode.MANGA },
                        label = { Text(MR.strings.desktop_ui_search_manga_mode.localized()) },
                    )
                    FilterChip(
                        selected = searchMode == GlobalSearchMode.AUTHOR,
                        onClick = { searchMode = GlobalSearchMode.AUTHOR },
                        label = { Text(MR.strings.desktop_ui_search_author_mode.localized()) },
                    )
                }
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (searchMode == GlobalSearchMode.MANGA) {
                        listOf(
                            GlobalSearchSourceFilter.PinnedOnly to MR.strings.pinned_sources.localized(),
                            GlobalSearchSourceFilter.All to MR.strings.all.localized(),
                        ).forEach { (filter, label) ->
                            FilterChip(
                                selected = sourceFilter == filter,
                                modifier = Modifier.testTag(globalSearchSourceFilterTag(filter)),
                                onClick = {
                                    if (sourceFilter != filter) {
                                        sourceFilter = filter
                                        launchSearch(query, filter)
                                    }
                                },
                                label = { Text(label) },
                            )
                        }
                        FilterChip(
                            selected = onlyShowHasResults,
                            onClick = {
                                synchronized(appPreferences.globalSearchFilterState) {
                                    appPreferences.globalSearchFilterState.set(
                                        !appPreferences.globalSearchFilterState.get(),
                                    )
                                }
                            },
                            label = { Text(MR.strings.has_results.localized()) },
                        )
                    } else {
                        listOf(
                            AuthorIdentityFilter.ALL to MR.strings.all.localized(),
                            AuthorIdentityFilter.VERIFIED to MR.strings.desktop_ui_verified_author_results.localized(),
                            AuthorIdentityFilter.POSSIBLE to MR.strings.desktop_ui_possible_author_results.localized(),
                        ).forEach { (filter, label) ->
                            FilterChip(
                                selected = authorIdentityFilter == filter,
                                onClick = { authorIdentityFilter = filter },
                                label = { Text(label) },
                            )
                        }
                    }
                }

                if (searchMode == GlobalSearchMode.MANGA) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            LanguageArchiveFilter.ALL to MR.strings.all.localized(),
                            LanguageArchiveFilter.CONFIRMED to MR.strings.desktop_ui_language_confirmed.localized(),
                            LanguageArchiveFilter.PROBABLE to MR.strings.desktop_ui_language_possible.localized(),
                            LanguageArchiveFilter.NEEDS_REVIEW to
                                MR.strings.desktop_ui_language_needs_review.localized(),
                        ).forEach { (filter, label) ->
                            FilterChip(
                                selected = mangaLanguageFilter == filter,
                                onClick = { mangaLanguageFilter = filter },
                                label = { Text(label) },
                            )
                        }
                    }
                    if (mangaLanguageFilter == LanguageArchiveFilter.CONFIRMED ||
                        mangaLanguageFilter == LanguageArchiveFilter.PROBABLE
                    ) {
                        Text(
                            MR.strings.desktop_ui_search_language_metadata_unavailable.localized(),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                if (searchMode == GlobalSearchMode.MANGA && searchUiState.loading) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            MR.strings.desktop_ui_searching.localized(),
                            modifier = Modifier.padding(start = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                if (searchMode == GlobalSearchMode.MANGA && searchUiState.total > 0) {
                    Text(
                        "${searchUiState.completed} / ${searchUiState.total}",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                if (searchMode == GlobalSearchMode.MANGA && searchUiState.empty) {
                    Text(MR.strings.no_results_found.localized(), modifier = Modifier.padding(16.dp))
                }

                // Fixed-main ordering: non-empty results, pinned sources, then name/language.
                val sortedResults = if (
                    mangaLanguageFilter == LanguageArchiveFilter.ALL ||
                    mangaLanguageFilter == LanguageArchiveFilter.NEEDS_REVIEW
                ) {
                    searchUiState.results
                } else {
                    emptyList()
                }
                if (searchMode == GlobalSearchMode.MANGA) {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        itemsIndexed(sortedResults, key = { index, item ->
                            item.metadata?.sourceId?.let { id -> "source:$id" }
                                ?: "unknown:${searchState.generation}:$index"
                        }) { _, sourceResult ->
                            val sourceId = sourceResult.metadata?.sourceId
                            val sourceName = sourceResult.metadata?.name ?: MR.strings.unknown.localized()
                            Text(
                                text = "$sourceName (${sourceResult.results.size})",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clickable(enabled = sourceId != null && sourceResult.metadata?.error == null) {
                                        sourceId?.let { navigator.push(SourceBrowseScreen(it, query)) }
                                    }
                                    .padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
                            )
                            sourceResult.error?.let { error ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            desktopSourceErrorMessage(error.error),
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                        error.error.sourceFailureIdentity()?.let { identity ->
                                            val name = identity.extensionName?.ifBlank { null }
                                                ?: MR.strings.unknown.localized()
                                            val version = identity.versionName?.ifBlank { null }
                                                ?: MR.strings.unknown.localized()
                                            Text(
                                                "$name ($version)",
                                                style = MaterialTheme.typography.bodySmall,
                                            )
                                        }
                                    }
                                    desktopSourceRecoveryActionLabel(error.recoveryAction)?.let { label ->
                                        androidx.compose.material3.TextButton(
                                            onClick = {
                                                if (sourceResult.retryMaterialization) {
                                                    sourceId?.let(resultMaterializer::retry)
                                                } else {
                                                    recover(sourceResult)
                                                }
                                            },
                                        ) {
                                            Text(label)
                                        }
                                    }
                                }
                            }
                            if (sourceResult.kind == GlobalSearchRowKind.Loading) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                    Text(MR.strings.loading.localized(), modifier = Modifier.padding(start = 8.dp))
                                }
                            } else if (sourceResult.kind == GlobalSearchRowKind.Empty) {
                                Text(
                                    MR.strings.no_results_found.localized(),
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(sourceResult.results, key = { it.source to it.url }) { initialManga ->
                                    val manga by produceState(initialManga, initialManga.source, initialManga.url) {
                                        getManga.subscribe(initialManga.url, initialManga.source)
                                            .filterNotNull()
                                            .collectLatest { value = it }
                                    }
                                    GlobalSearchMangaCard(
                                        manga = manga,
                                        onClick = {
                                            if (openingMangaUrl != null) return@GlobalSearchMangaCard
                                            val listed =
                                                sourceResult.listedByUrl[manga.url] ?: return@GlobalSearchMangaCard
                                            val id = sourceId ?: return@GlobalSearchMangaCard
                                            openingMangaUrl = "$id:${manga.url}"
                                            navigator.push(MangaDetailScreen(manga.id))
                                            // The session scope outlives this screen, so the detail entry
                                            // is still prepared after the navigation cancelled this composition.
                                            session.scope.launch {
                                                try {
                                                    val details = saveSourceMangaForDetails.awaitListedForDetails(
                                                        listed,
                                                        id,
                                                    )
                                                    if (details.needsRefresh) {
                                                        saveSourceMangaForDetails.refreshFromSource(
                                                            sourceResult.source,
                                                            listed,
                                                        )
                                                    }
                                                } finally {
                                                    openingMangaUrl = null
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                            HorizontalDivider(modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                }
                if (searchMode == GlobalSearchMode.AUTHOR) {
                    authorActionError?.let { error ->
                        Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
                    }
                    AuthorGlobalSearchResults(
                        state = authorSearchState,
                        filter = authorIdentityFilter,
                        onOpen = { item ->
                            scope.launch {
                                val listed = item.work.toSourceManga()
                                val saved = saveSourceMangaForDetails.awaitListedForDetails(
                                    listed,
                                    item.work.key.sourceId,
                                )
                                navigator.push(MangaDetailScreen(saved.manga.id))
                            }
                        },
                        onFollow = { item ->
                            scope.launch {
                                runCatching {
                                    val listed = item.work.toSourceManga()
                                    val saved = saveSourceMangaForDetails.awaitListedForDetails(
                                        listed,
                                        item.work.key.sourceId,
                                    )
                                    val mention = item.toCreatorMention()
                                    when (
                                        val resolution = dependencies.manageCreatorIdentity?.resolve(
                                            saved.manga,
                                            mention,
                                        )
                                    ) {
                                        is CreatorMentionResolution.Resolved -> {
                                            dependencies.setCreatorFollow.await(resolution.creatorId, true)
                                            navigator.push(AuthorDetailScreen(resolution.creatorId))
                                        }
                                        is CreatorMentionResolution.Ambiguous -> {
                                            pendingIdentityChoice = PendingAuthorIdentityChoice(
                                                saved.manga,
                                                resolution.mention,
                                                resolution.options,
                                            )
                                        }
                                        null -> error("Author identity service is unavailable")
                                    }
                                }.onFailure { authorActionError = it.message ?: it::class.simpleName }
                            }
                        },
                    )
                }
            }
        }
    }
}

private const val GLOBAL_SEARCH_INPUT_TAG = "global-search-input"
private const val GLOBAL_SEARCH_SUBMIT_TAG = "global-search-submit"
private const val GLOBAL_SEARCH_HISTORY_TAG = "global-search-history"

internal fun globalSearchSourceFilterTag(filter: GlobalSearchSourceFilter) =
    "global-search-source-filter-${filter.name.lowercase()}"

private fun recordRecentSearch(current: List<String>, query: String): List<String> {
    val normalizedQuery = query.trim()
    if (normalizedQuery.isEmpty()) return current.take(BROWSE_RECENT_SEARCH_LIMIT)
    return buildList {
        add(normalizedQuery)
        addAll(current.filterNot { it == normalizedQuery })
    }.take(BROWSE_RECENT_SEARCH_LIMIT)
}

private fun globalSearchHistoryItemTag(index: Int) = "global-search-history-item-$index"
private fun globalSearchHistoryDeleteTag(index: Int) = "global-search-history-delete-$index"

@Composable
private fun GlobalSearchMangaCard(
    manga: Manga,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .size(width = 100.dp, height = 150.dp)
            .clickable(onClick = onClick),
    ) {
        Box {
            AsyncImage(
                model = mihon.desktop.image.desktopSourceImageModel(manga.thumbnailUrl, manga.source),
                contentDescription = manga.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag("global-search-cover:${manga.thumbnailUrl}"),
            )
            Text(
                text = manga.title,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(4.dp),
            )
            if (manga.favorite) {
                Text(MR.strings.in_library.localized(), color = Color.White, modifier = Modifier.padding(4.dp))
            }
        }
    }
}

@Composable
private fun AuthorGlobalSearchResults(
    state: AuthorGlobalSearchState,
    filter: AuthorIdentityFilter,
    onOpen: (AuthorGlobalSearchItem) -> Unit,
    onFollow: (AuthorGlobalSearchItem) -> Unit,
) {
    val rows = state.rows.map { row ->
        row.copy(
            items = row.items.filter { item ->
                when (filter) {
                    AuthorIdentityFilter.ALL -> true
                    AuthorIdentityFilter.VERIFIED ->
                        item.identity.verification == CreatorRelationVerification.VERIFIED
                    AuthorIdentityFilter.POSSIBLE ->
                        item.identity.verification == CreatorRelationVerification.POSSIBLE
                }
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
        if (state.rows.isNotEmpty()) {
            Text(
                MR.strings.desktop_ui_author_search_summary.localized(
                    java.util.Locale.getDefault(),
                    state.verifiedCount,
                    state.possibleCount,
                ),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        LazyColumn(Modifier.fillMaxSize()) {
            rows.forEach { row ->
                item(key = "author-source-${row.source.sourceId}") {
                    Text(
                        row.source.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
                    )
                    Text(
                        if (CreatorSourceCapability.AUTHOR_SEARCH in row.source.capabilities) {
                            MR.strings.desktop_ui_structured_author_source.localized()
                        } else {
                            MR.strings.desktop_ui_catalogue_author_fallback.localized()
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    when {
                        row.loading -> Text(MR.strings.loading.localized(), modifier = Modifier.padding(16.dp))
                        row.failure != null -> Text(
                            MR.strings.desktop_ui_author_search_source_failed.localized(
                                java.util.Locale.getDefault(),
                                row.failure::class.simpleName ?: "error",
                            ),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                        row.items.isEmpty() -> Text(
                            MR.strings.no_results_found.localized(),
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
                items(row.items, key = {
                    "author-work-${it.work.key.sourceId}:${it.work.key.stableSourceUrl}"
                }) { item ->
                    ListItem(
                        headlineContent = { Text(item.work.title) },
                        supportingContent = {
                            Text(
                                MR.strings.desktop_ui_author_identity_evidence.localized(
                                    java.util.Locale.getDefault(),
                                    item.identity.verification.name.lowercase(),
                                    item.identity.evidence,
                                ),
                            )
                        },
                        trailingContent = {
                            Row {
                                TextButton(onClick = { onOpen(item) }) {
                                    Text(MR.strings.desktop_ui_open_work.localized())
                                }
                                if (item.identity.verification == CreatorRelationVerification.VERIFIED) {
                                    TextButton(onClick = { onFollow(item) }) {
                                        Text(MR.strings.desktop_ui_follow_author.localized())
                                    }
                                }
                            }
                        },
                    )
                }
                item(key = "author-divider-${row.source.sourceId}") { HorizontalDivider() }
            }
        }
    }
}

private fun tachiyomi.domain.creator.service.CreatorSourceWorkSnapshot.toSourceManga(): SManga =
    SManga.create().apply {
        url = key.stableSourceUrl
        title = this@toSourceManga.title
        author = authorText
        artist = artistText
        thumbnail_url = thumbnailUrl
    }

private data class PendingAuthorIdentityChoice(
    val manga: Manga,
    val mention: CreatorMention,
    val options: List<CreatorIdentityOption>,
)

private fun AuthorGlobalSearchItem.toCreatorMention(): CreatorMention {
    val displayName = checkNotNull(identity.matchedAlias)
    val field = if (identity.role == CreatorRole.ARTIST) CreatorMetadataField.ARTIST else CreatorMetadataField.AUTHOR
    val rawField = if (field == CreatorMetadataField.ARTIST) work.artistText else work.authorText
    return CreatorMention(
        displayName = displayName,
        normalizedName = CreatorNameNormalizer.normalize(displayName),
        role = identity.role,
        order = 0,
        evidence = listOf(
            CreatorMentionEvidence(
                field = field,
                rawField = rawField ?: displayName,
                rawToken = displayName,
                tokenIndex = 0,
            ),
        ),
    )
}
