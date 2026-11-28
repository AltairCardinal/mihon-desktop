package eu.kanade.tachiyomi.ui.browse.source.browse

import android.content.res.Configuration
import android.util.Log
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.cachedIn
import androidx.paging.map
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.core.preference.asState
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.presentation.util.ioCoroutineScope
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.network.SourceCompatibilityException
import eu.kanade.tachiyomi.network.SourceFailureIdentity
import eu.kanade.tachiyomi.network.SourceOperationPhase
import eu.kanade.tachiyomi.network.guardSourceOperation
import eu.kanade.tachiyomi.network.rethrowSourceControlFailure
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.util.removeCovers
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import mihon.domain.error.AppError
import mihon.domain.manga.model.toDomainManga
import mihon.domain.sync.SyncMutationContext
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.data.source.NoResultsException
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaWithChapterCount
import tachiyomi.domain.manga.model.toMangaUpdate
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.service.CatalogResultFilter
import tachiyomi.domain.source.service.SOURCE_COMPATIBILITY_LOG_TAG
import tachiyomi.domain.source.service.SourceFilterResult
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.SourceMetadataSnapshot
import tachiyomi.domain.source.service.SourcePageError
import tachiyomi.domain.source.service.SourcePageRequest
import tachiyomi.domain.source.service.SourcePageResult
import tachiyomi.domain.source.service.SourceQuery
import tachiyomi.domain.source.service.SourceQueryReducer
import tachiyomi.domain.source.service.SourceQueryState
import tachiyomi.domain.source.service.SourceRecoveryAction
import tachiyomi.domain.source.service.prepareSourceFilters
import tachiyomi.domain.source.service.recordSourceFailureDiagnostics
import tachiyomi.domain.source.service.sourceRecoveryAction
import tachiyomi.domain.source.service.toSourceAppError
import tachiyomi.domain.source.service.withSourceFailureIdentity
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import eu.kanade.tachiyomi.source.model.Filter as SourceModelFilter

class BrowseSourceScreenModel(
    private val sourceId: Long,
    listingQuery: String?,
    sourceManager: SourceManager = Injekt.get(),
    sourcePreferences: SourcePreferences = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
    private val coverCache: CoverCache = Injekt.get(),
    private val sourceMangaSearchService: SourceMangaSearchService = Injekt.get(),
    private val networkToLocalManga: NetworkToLocalManga = Injekt.get(),
    private val getDuplicateLibraryManga: GetDuplicateLibraryManga = Injekt.get(),
    private val getCategories: GetCategories = Injekt.get(),
    private val setMangaCategories: SetMangaCategories = Injekt.get(),
    private val setMangaDefaultChapterFlags: SetMangaDefaultChapterFlags = Injekt.get(),
    private val getManga: GetManga = Injekt.get(),
    private val updateManga: UpdateManga = Injekt.get(),
    private val addTracks: AddTracks = Injekt.get(),
    private val getIncognitoState: GetIncognitoState = Injekt.get(),
    pagerCoroutineScope: CoroutineScope? = null,
    private val extensionManager: ExtensionManager = Injekt.get(),
) : StateScreenModel<BrowseSourceScreenModel.State>(State(Listing.valueOf(listingQuery))) {

    var displayMode by sourcePreferences.sourceDisplayMode().asState(screenModelScope)

    var source by mutableStateOf(sourceManager.getOrStub(sourceId))
        private set
    private var queryGeneration = 0L
    private val pagingScope = pagerCoroutineScope ?: ioCoroutineScope

    private fun captureSourceIdentity(): SourceFailureIdentity {
        val owner = extensionManager.installedExtensionsFlow.value.firstOrNull { installed ->
            installed.sources.any { it === source }
        }
        return SourceFailureIdentity(sourceId, owner?.pkgName, owner?.name, owner?.versionName, owner?.versionCode)
    }

    private fun preparePresentation(identity: SourceFailureIdentity): Pair<SourceMetadataSnapshot, Boolean> {
        var name: String? = null
        var supportsLatest = false
        var failure: AppError? = null
        try {
            name = guardSourceOperation(SourceOperationPhase.METADATA) { source.name }
            supportsLatest = guardSourceOperation(SourceOperationPhase.METADATA) { source.supportsLatest }
        } catch (error: Exception) {
            error.rethrowSourceControlFailure()
            failure = error.toSourceAppError().withSourceFailureIdentity(identity)
        }
        return SourceMetadataSnapshot(source, sourceId, name, null, failure) to supportsLatest
    }

    internal fun isCurrentPresentation(expected: State): Boolean = state.value === expected

    internal fun reportPresentationFailure(expected: State, error: AppError): Boolean {
        val mapped = error.withSourceFailureIdentity(expected.failureIdentity ?: SourceFailureIdentity(sourceId))
        val pageError = SourcePageError(mapped, mapped.sourceRecoveryAction())
        val accepted = mutableState.updateAndGet { current ->
            if (current === expected) current.copy(presentationError = pageError) else current
        }.presentationError === pageError
        if (accepted) mapped.recordSourceFailureDiagnostics(write = { Log.e(SOURCE_COMPATIBILITY_LOG_TAG, it) })
        return accepted
    }

    init {
        val identity = captureSourceIdentity()
        val (metadata, supportsLatest) = preparePresentation(identity)
        val prepared = metadata.error?.let { SourceFilterResult.Failure(it) } ?: prepareSourceFilters(source)
        val filters = (prepared as? SourceFilterResult.Content)?.filters ?: FilterList()
        mutableState.update {
            var query: String? = null
            var listing = it.listing

            if (listing is Listing.Search) {
                query = listing.query
                listing = Listing.Search(query, filters)
            }

            it.copy(
                listing = listing,
                filters = filters,
                filterError = (prepared as? SourceFilterResult.Failure)?.error?.withSourceFailureIdentity(identity),
                failureIdentity = identity,
                sourceMetadata = metadata,
                supportsLatest = supportsLatest,
                toolbarQuery = query,
            )
        }

        if (!getIncognitoState.await(sourceId)) {
            sourcePreferences.lastUsedSource().set(sourceId)
        }
        if (sourceId == CreativeComicAndroidClient.SOURCE_ID) {
            screenModelScope.launch {
                sourceManager.querySources.collect { entries ->
                    val replacement = entries.firstOrNull {
                        extensionManager.pinCreativeComicPublication(it) != null
                    }
                    if (replacement != null && replacement !== source) {
                        source = replacement
                        resetFilters()
                    }
                }
            }
        }
    }

    /**
     * Flow of Pager flow tied to [State.listing]
     */
    val hideInLibraryItems = sourcePreferences.hideInLibraryItems().get()
    val mangaPagerFlowFlow = state.map { Triple(it.listing, it.filterError, it.sourceMetadata to it.failureIdentity) }
        .distinctUntilChanged()
        .map { (listing, filterError, presentation) ->
            val (metadata, identity) = presentation
            val pagerSource = metadata?.source ?: source
            val generation = ++queryGeneration
            // One access at the raw page boundary requests at most one nonempty source page.
            Pager(PagingConfig(pageSize = 25, prefetchDistance = 1)) {
                SharedSourcePagingSource(
                    source = pagerSource,
                    sourceId = sourceId,
                    failureIdentity = identity ?: SourceFailureIdentity(sourceId = sourceId),
                    listing = listing,
                    generation = generation,
                    sourceMangaSearchService = sourceMangaSearchService,
                    networkToLocalManga = networkToLocalManga,
                    filterError = filterError,
                )
            }.flow.map { pagingData ->
                pagingData.map { manga ->
                    getManga.subscribe(manga.url, manga.source)
                        .map { it ?: manga }
                        .stateIn(ioCoroutineScope)
                }
            }
                .cachedIn(pagingScope)
        }
        .stateIn(pagingScope, SharingStarted.Lazily, emptyFlow())

    fun getColumnsPreference(orientation: Int): GridCells {
        val isLandscape = orientation == Configuration.ORIENTATION_LANDSCAPE
        val columns = if (isLandscape) {
            libraryPreferences.landscapeColumns()
        } else {
            libraryPreferences.portraitColumns()
        }.get()
        return if (columns == 0) GridCells.Adaptive(128.dp) else GridCells.Fixed(columns)
    }

    fun resetFilters() {
        val identity = captureSourceIdentity()
        val (metadata, supportsLatest) = preparePresentation(identity)
        val prepared = metadata.error?.let { SourceFilterResult.Failure(it) } ?: prepareSourceFilters(source)
        mutableState.update {
            it.copy(
                filters = (prepared as? SourceFilterResult.Content)?.filters ?: FilterList(),
                filterError = (prepared as? SourceFilterResult.Failure)?.error?.withSourceFailureIdentity(identity),
                failureIdentity = identity,
                sourceMetadata = metadata,
                supportsLatest = supportsLatest,
                presentationError = null,
                listing = if (it.filterError != null && prepared is SourceFilterResult.Content &&
                    it.listing is Listing.Search
                ) {
                    it.listing.copy(filters = prepared.filters)
                } else {
                    it.listing
                },
            )
        }
    }

    fun setCatalogFilter(filter: CatalogResultFilter) {
        mutableState.update { it.copy(catalogFilter = filter) }
    }

    fun setListing(listing: Listing) {
        val identity = captureSourceIdentity()
        mutableState.update {
            it.copy(listing = listing, toolbarQuery = null, failureIdentity = identity, presentationError = null)
        }
    }

    fun setFilters(filters: FilterList) {
        mutableState.update {
            it.copy(
                filters = filters,
            )
        }
    }

    fun search(query: String? = null, filters: FilterList? = null) {
        val identity = captureSourceIdentity()
        val input = state.value.listing as? Listing.Search
            ?: run {
                val prepared = prepareSourceFilters(source)
                mutableState.update {
                    it.copy(
                        filterError = it.sourceMetadata?.error
                            ?: (prepared as? SourceFilterResult.Failure)?.error?.withSourceFailureIdentity(identity),
                        failureIdentity = identity,
                    )
                }
                Listing.Search(null, (prepared as? SourceFilterResult.Content)?.filters ?: FilterList())
            }

        mutableState.update {
            it.copy(
                listing = input.copy(
                    query = query ?: input.query,
                    filters = filters ?: input.filters,
                ),
                toolbarQuery = query ?: input.query,
                failureIdentity = identity,
                presentationError = null,
            )
        }
    }

    fun searchGenre(genreName: String) {
        val identity = captureSourceIdentity()
        val prepared = prepareSourceFilters(source)
        mutableState.update {
            it.copy(
                filterError = it.sourceMetadata?.error
                    ?: (prepared as? SourceFilterResult.Failure)?.error?.withSourceFailureIdentity(identity),
                failureIdentity = identity,
                presentationError = null,
            )
        }
        val defaultFilters = (prepared as? SourceFilterResult.Content)?.filters ?: return
        var genreExists = false

        filter@ for (sourceFilter in defaultFilters) {
            if (sourceFilter is SourceModelFilter.Group<*>) {
                for (filter in sourceFilter.state) {
                    if (filter is SourceModelFilter<*> && filter.name.equals(genreName, true)) {
                        when (filter) {
                            is SourceModelFilter.TriState -> filter.state = 1
                            is SourceModelFilter.CheckBox -> filter.state = true
                            else -> {}
                        }
                        genreExists = true
                        break@filter
                    }
                }
            } else if (sourceFilter is SourceModelFilter.Select<*>) {
                val index = sourceFilter.values.filterIsInstance<String>()
                    .indexOfFirst { it.equals(genreName, true) }

                if (index != -1) {
                    sourceFilter.state = index
                    genreExists = true
                    break
                }
            }
        }

        mutableState.update {
            val listing = if (genreExists) {
                Listing.Search(query = null, filters = defaultFilters)
            } else {
                Listing.Search(query = genreName, filters = defaultFilters)
            }
            it.copy(
                filters = defaultFilters,
                listing = listing,
                toolbarQuery = listing.query,
                failureIdentity = identity,
            )
        }
    }

    /**
     * Adds or removes a manga from the library.
     *
     * @param manga the manga to update.
     */
    fun changeMangaFavorite(manga: Manga) {
        screenModelScope.launch {
            var new = manga.copy(
                favorite = !manga.favorite,
                dateAdded = when (manga.favorite) {
                    true -> 0
                    false -> Instant.now().toEpochMilli()
                },
            )

            if (!new.favorite) {
                new = new.removeCovers(coverCache)
            } else {
                setMangaDefaultChapterFlags.await(manga)
                addTracks.bindEnhancedTrackers(manga, source)
            }

            updateManga.await(new.toMangaUpdate().copy(syncContext = SyncMutationContext.User))
        }
    }

    fun addFavorite(manga: Manga) {
        screenModelScope.launch {
            val categories = getCategories()
            val defaultCategoryId = libraryPreferences.defaultCategory().get()
            val defaultCategory = categories.find { it.id == defaultCategoryId.toLong() }

            when {
                // Default category set
                defaultCategory != null -> {
                    moveMangaToCategories(manga, defaultCategory)

                    changeMangaFavorite(manga)
                }

                // Automatic 'Default' or no categories
                defaultCategoryId == 0 || categories.isEmpty() -> {
                    moveMangaToCategories(manga)

                    changeMangaFavorite(manga)
                }

                // Choose a category
                else -> {
                    val preselectedIds = getCategories.await(manga.id).map { it.id }
                    setDialog(
                        Dialog.ChangeMangaCategory(
                            manga,
                            categories.mapAsCheckboxState { it.id in preselectedIds }.toImmutableList(),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Get user categories.
     *
     * @return List of categories, not including the default category
     */
    suspend fun getCategories(): List<Category> {
        return getCategories.subscribe()
            .firstOrNull()
            ?.filterNot { it.isSystemCategory }
            .orEmpty()
    }

    suspend fun getDuplicateLibraryManga(manga: Manga): List<MangaWithChapterCount> {
        return getDuplicateLibraryManga.invoke(manga)
    }

    private fun moveMangaToCategories(manga: Manga, vararg categories: Category) {
        moveMangaToCategories(manga, categories.filter { it.id != 0L }.map { it.id })
    }

    fun moveMangaToCategories(manga: Manga, categoryIds: List<Long>) {
        screenModelScope.launchIO {
            setMangaCategories.await(
                mangaId = manga.id,
                categoryIds = categoryIds.toList(),
            )
        }
    }

    fun openFilterSheet() {
        setDialog(Dialog.Filter)
    }

    fun setDialog(dialog: Dialog?) {
        mutableState.update { it.copy(dialog = dialog) }
    }

    fun setToolbarQuery(query: String?) {
        mutableState.update { it.copy(toolbarQuery = query) }
    }

    sealed class Listing(open val query: String?, open val filters: FilterList) {
        data object Popular : Listing(query = GetRemoteManga.QUERY_POPULAR, filters = FilterList())
        data object Latest : Listing(query = GetRemoteManga.QUERY_LATEST, filters = FilterList())
        data class Search(
            override val query: String?,
            override val filters: FilterList,
        ) : Listing(query = query, filters = filters)

        companion object {
            fun valueOf(query: String?): Listing {
                return when (query) {
                    GetRemoteManga.QUERY_POPULAR -> Popular
                    GetRemoteManga.QUERY_LATEST -> Latest
                    else -> Search(query = query, filters = FilterList()) // filters are filled in later
                }
            }
        }
    }

    sealed interface Dialog {
        data object Filter : Dialog
        data class RemoveManga(val manga: Manga) : Dialog
        data class AddDuplicateManga(val manga: Manga, val duplicates: List<MangaWithChapterCount>) : Dialog
        data class ChangeMangaCategory(
            val manga: Manga,
            val initialSelection: ImmutableList<CheckboxState.State<Category>>,
        ) : Dialog
        data class Migrate(val target: Manga, val current: Manga) : Dialog
    }

    @Immutable
    data class State(
        val listing: Listing,
        val filters: FilterList = FilterList(),
        val filterError: AppError? = null,
        val failureIdentity: SourceFailureIdentity? = null,
        val sourceMetadata: SourceMetadataSnapshot? = null,
        val supportsLatest: Boolean = false,
        val presentationError: SourcePageError? = null,
        val toolbarQuery: String? = null,
        val dialog: Dialog? = null,
        val catalogFilter: CatalogResultFilter = CatalogResultFilter(),
    ) {
        val isUserQuery get() = listing is Listing.Search && !listing.query.isNullOrEmpty()
    }
}

internal class SourcePageException(
    val pageError: SourcePageError,
) : RuntimeException(pageError.error::class.simpleName, pageError.error.cause)

internal class SharedSourcePagingSource(
    private val source: Source,
    private val listing: BrowseSourceScreenModel.Listing,
    private val generation: Long,
    private val sourceMangaSearchService: SourceMangaSearchService,
    private val networkToLocalManga: NetworkToLocalManga,
    private val filterError: AppError? = null,
    private val sourceId: Long,
    private val failureIdentity: SourceFailureIdentity = SourceFailureIdentity(sourceId = sourceId),
) : PagingSource<Long, Manga>() {
    private val reducer = SourceQueryReducer()
    private var queryState: SourceQueryState? = null
    private val localMangaByUrl = mutableMapOf<String, Manga>()

    override suspend fun load(params: LoadParams<Long>): LoadResult<Long, Manga> {
        filterError?.let { error ->
            val recovery = when (error) {
                is AppError.ExtensionIncompatible, AppError.Cancelled -> SourceRecoveryAction.None
                is AppError.Authentication -> SourceRecoveryAction.OpenLogin
                else -> SourceRecoveryAction.Retry
            }
            val pageError = SourcePageError(error.withSourceFailureIdentity(failureIdentity), recovery)
            return LoadResult.Error(SourcePageException(pageError))
        }
        val page = params.key ?: 1L
        val request = SourcePageRequest(
            sourceId = sourceId,
            page = page.toInt(),
            generation = generation,
            query = when (listing) {
                BrowseSourceScreenModel.Listing.Popular -> SourceQuery.Popular
                BrowseSourceScreenModel.Listing.Latest -> SourceQuery.Latest
                is BrowseSourceScreenModel.Listing.Search -> SourceQuery.Search(
                    listing.query.orEmpty(),
                    listing.filters,
                )
            },
        )
        val loading = reducer.start(request, queryState)
        val result = sourceMangaSearchService.loadPageResult(source, request)
        val reduced = reducer.reduce(loading, result)
        queryState = reduced

        return when (reduced) {
            is SourceQueryState.Content -> {
                reduced.pageError?.let {
                    val error = it.error.withSourceFailureIdentity(failureIdentity)
                    val failure = if (error ==
                        AppError.NoResults
                    ) {
                        NoResultsException()
                    } else {
                        SourcePageException(it.copy(error = error))
                    }
                    return LoadResult.Error(failure)
                }
                // Keep raw page boundaries even when an entire page repeats earlier URLs.
                // Presentation deduplicates; empty Paging pages would trigger automatic extra loads.
                val phase = when (listing) {
                    BrowseSourceScreenModel.Listing.Popular -> SourceOperationPhase.POPULAR
                    BrowseSourceScreenModel.Listing.Latest -> SourceOperationPhase.LATEST
                    is BrowseSourceScreenModel.Listing.Search -> SourceOperationPhase.SEARCH
                }
                val frozen = try {
                    (result as SourcePageResult.Content).items.map { manga ->
                        eu.kanade.tachiyomi.network.guardSourceOperation(phase) { manga.url } to manga
                    }
                } catch (error: SourceCompatibilityException) {
                    return mappingFailure(error, loading, request)
                }
                val mapped = try {
                    frozen.filterNot { it.first in localMangaByUrl }.distinctBy { it.first }
                        .map { (url, manga) -> manga.toDomainManga(sourceId, phase).copy(url = url) }
                } catch (error: SourceCompatibilityException) {
                    return mappingFailure(error, loading, request)
                }
                val unseenItems = mapped.filterNot { it.url in localMangaByUrl }.distinctBy { it.url }
                if (unseenItems.isNotEmpty()) {
                    networkToLocalManga(unseenItems).forEach { localMangaByUrl[it.url] = it }
                }
                LoadResult.Page(
                    data = frozen.map { localMangaByUrl.getValue(it.first) },
                    prevKey = null,
                    nextKey = if (reduced.hasNextPage) page + 1 else null,
                )
            }
            is SourceQueryState.Empty -> LoadResult.Page(emptyList(), prevKey = null, nextKey = null)
            is SourceQueryState.Failure -> {
                val error = reduced.error.withSourceFailureIdentity(failureIdentity)
                LoadResult.Error(SourcePageException(SourcePageError(error, reduced.recoveryAction)))
            }
            is SourceQueryState.Loading -> LoadResult.Error(IllegalStateException("Source query did not finish"))
        }
    }

    private fun mappingFailure(
        error: SourceCompatibilityException,
        loading: SourceQueryState,
        request: SourcePageRequest,
    ): LoadResult<Long, Manga> {
        val appError = error.toSourceAppError().withSourceFailureIdentity(failureIdentity)
        queryState = reducer.reduce(loading, SourcePageResult.Failure(request, appError, SourceRecoveryAction.None))
        return LoadResult.Error(SourcePageException(SourcePageError(appError, SourceRecoveryAction.None)))
    }

    override fun getRefreshKey(state: PagingState<Long, Manga>): Long? {
        return state.anchorPosition?.let { anchor ->
            state.closestPageToPosition(anchor)?.let { page -> page.prevKey ?: page.nextKey }
        }
    }
}
