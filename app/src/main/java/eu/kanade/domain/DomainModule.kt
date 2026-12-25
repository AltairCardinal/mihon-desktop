package eu.kanade.domain

import android.app.Application
import eu.kanade.domain.chapter.interactor.GetAvailableScanlators
import eu.kanade.domain.chapter.interactor.SetReadStatus
import eu.kanade.domain.chapter.interactor.SyncChaptersWithSource
import eu.kanade.domain.download.interactor.DeleteDownload
import eu.kanade.domain.extension.interactor.GetExtensionLanguages
import eu.kanade.domain.extension.interactor.GetExtensionSources
import eu.kanade.domain.extension.interactor.GetExtensionsByType
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.manga.interactor.GetExcludedScanlators
import eu.kanade.domain.manga.interactor.SetExcludedScanlators
import eu.kanade.domain.manga.interactor.SetMangaViewerFlags
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.domain.source.interactor.GetEnabledSources
import eu.kanade.domain.source.interactor.GetIncognitoState
import eu.kanade.domain.source.interactor.GetLanguagesWithSources
import eu.kanade.domain.source.interactor.GetSourcesWithFavoriteCount
import eu.kanade.domain.source.interactor.SetMigrateSorting
import eu.kanade.domain.source.interactor.ToggleIncognito
import eu.kanade.domain.source.interactor.ToggleLanguage
import eu.kanade.domain.source.interactor.ToggleSource
import eu.kanade.domain.source.interactor.ToggleSourcePin
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.interactor.RefreshTracks
import eu.kanade.domain.track.interactor.SyncChapterProgressWithTrack
import eu.kanade.domain.track.interactor.TrackChapter
import eu.kanade.tachiyomi.data.sync.AndroidSyncScheduler
import eu.kanade.tachiyomi.data.sync.AndroidSyncSecureStore
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionsScreenModel
import mihon.data.repository.ExtensionRepoRepositoryImpl
import mihon.data.sync.journal.BackupRestoreSync
import mihon.data.sync.journal.SyncBackupRestorer
import mihon.data.sync.runtime.SyncRuntime
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.extension.suggestion.ExtensionSuggestionPreferences
import mihon.domain.extension.suggestion.ObserveExtensionSuggestions
import mihon.domain.extensionrepo.interactor.CreateExtensionRepo
import mihon.domain.extensionrepo.interactor.DeleteExtensionRepo
import mihon.domain.extensionrepo.interactor.GetExtensionRepo
import mihon.domain.extensionrepo.interactor.GetExtensionRepoCount
import mihon.domain.extensionrepo.interactor.ReplaceExtensionRepo
import mihon.domain.extensionrepo.interactor.UpdateExtensionRepo
import mihon.domain.extensionrepo.repository.ExtensionRepoRepository
import mihon.domain.extensionrepo.service.ExtensionRepoService
import mihon.domain.migration.usecases.MigrateMangaUseCase
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.upcoming.interactor.GetUpcomingManga
import okio.Path.Companion.toOkioPath
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.creator.CreatorArchiveLegacyBootstrap
import tachiyomi.data.creator.CreatorArchiveLegacyBridge
import tachiyomi.data.creator.CreatorRepositoryImpl
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.reader.SqlDelightReadingProgressRepository
import tachiyomi.data.release.AndroidPlatformInfo
import tachiyomi.data.release.ReleaseServiceImpl
import tachiyomi.data.source.SourceRepositoryImpl
import tachiyomi.data.source.StubSourceRepositoryImpl
import tachiyomi.data.track.TrackRepositoryImpl
import tachiyomi.data.updates.UpdatesRepositoryImpl
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.DeleteCategory
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.RenameCategory
import tachiyomi.domain.category.interactor.ReorderCategory
import tachiyomi.domain.category.interactor.ResetCategoryFlags
import tachiyomi.domain.category.interactor.SetDisplayMode
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.interactor.SetSortModeForCategory
import tachiyomi.domain.category.interactor.UpdateCategory
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.interactor.BatchUpdateChapters
import tachiyomi.domain.chapter.interactor.GetBookmarkedChaptersByMangaId
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChapterByUrlAndMangaId
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.chapter.interactor.ShouldUpdateDbChapter
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.creator.interactor.CreatorArchive
import tachiyomi.domain.creator.interactor.DiscoverCreatorWorks
import tachiyomi.domain.creator.interactor.ExtractCreatorsFromManga
import tachiyomi.domain.creator.interactor.GetCreatorDetails
import tachiyomi.domain.creator.interactor.GetCreators
import tachiyomi.domain.creator.interactor.ManageCreatorIdentity
import tachiyomi.domain.creator.interactor.SetCreatorFollow
import tachiyomi.domain.creator.model.SourceDateExtensionIdentity
import tachiyomi.domain.creator.repository.CreatorArchiveBootstrap
import tachiyomi.domain.creator.repository.CreatorArchiveRepository
import tachiyomi.domain.creator.repository.CreatorLibraryIndexWriter
import tachiyomi.domain.creator.repository.CreatorLibraryMangaSource
import tachiyomi.domain.creator.repository.CreatorRepository
import tachiyomi.domain.creator.service.CreatorDiscoveryService
import tachiyomi.domain.creator.service.CreatorLibraryIndexer
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.GetTotalReadDuration
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.FetchInterval
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMangaByUrlAndSourceId
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.interactor.ResetViewerFlags
import tachiyomi.domain.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.manga.interactor.UpdateLibraryMembership
import tachiyomi.domain.manga.interactor.UpdateMangaNotes
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.reader.interactor.RecordReadingProgress
import tachiyomi.domain.reader.repository.ReadingProgressRepository
import tachiyomi.domain.release.interactor.GetApplicationRelease
import tachiyomi.domain.release.service.ReleaseService
import tachiyomi.domain.source.interactor.GetRemoteManga
import tachiyomi.domain.source.interactor.GetSourcesWithNonLibraryManga
import tachiyomi.domain.source.repository.AndroidSourceRepository
import tachiyomi.domain.source.repository.SourceRepository
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.track.interactor.DeleteTrack
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.GetTracksPerManga
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.domain.updates.interactor.GetUpdates
import tachiyomi.domain.updates.repository.UpdatesRepository
import uy.kohesive.injekt.api.InjektModule
import uy.kohesive.injekt.api.InjektRegistrar
import uy.kohesive.injekt.api.addFactory
import uy.kohesive.injekt.api.addSingletonFactory
import uy.kohesive.injekt.api.get
import eu.kanade.tachiyomi.BuildConfig as AndroidBuildConfig

class DomainModule : InjektModule {

    override fun InjektRegistrar.registerInjectables() {
        addSingletonFactory<SyncSecureStore> { AndroidSyncSecureStore(get<Application>()) }
        addSingletonFactory { mihon.data.sync.session.AuthSessionStore(get()) }
        addSingletonFactory { mihon.domain.sync.session.SourceSessionCookieContracts.production() }
        addSingletonFactory { mihon.domain.sync.session.SourceSessionLogoutContracts.production() }
        addSingletonFactory<mihon.data.sync.session.SourceSessionPlatformAdapter> {
            val sources = get<SourceManager>()
            val extensions = get<ExtensionManager>()
            eu.kanade.tachiyomi.data.sync.AndroidSourceSessionPlatformAdapter(
                cookieJar = get<NetworkHelper>().cookieJar,
                sourceProvider = { sources.getOnlineSources() },
                trustResolver = extensions::sourceSessionTrust,
                registrationRevision = extensions::sourceSessionCatalogRevision,
                contracts = get(),
                logoutContracts = get(),
                copyMangaWebsite = mihon.data.sync.session.CopyMangaWebsiteSessionHttp {
                    get<NetworkHelper>().nonCloudflareClient
                },
                tokenSecureStore = get(),
                tokenClientProvider = {
                    get<NetworkHelper>().clientForSource(
                        mihon.domain.sync.session.ZaimanhuaAccessTokenContract.SOURCE_ID,
                    )
                },
                creativeComic = mihon.data.sync.session.CreativeComicAccessSessionPort(
                    registration = {
                        (
                            sources.get(mihon.data.sync.session.CreativeComicAccessContract.SOURCE_ID)
                                as? eu.kanade.tachiyomi.source.online.HttpSource
                            )?.let { source ->
                            eu.kanade.tachiyomi.data.sync.AndroidCreativeComicAccessAuthority.registration(
                                get<Application>(),
                                source,
                                extensions,
                                get(),
                            )
                        }
                    },
                    client = {
                        (
                            sources.get(mihon.data.sync.session.CreativeComicAccessContract.SOURCE_ID)
                                as? eu.kanade.tachiyomi.source.online.HttpSource
                            )?.client
                            ?: get<NetworkHelper>().clientForSource(
                                mihon.data.sync.session.CreativeComicAccessContract.SOURCE_ID,
                            )
                    },
                    changes = eu.kanade.tachiyomi.data.sync.AndroidCreativeComicAccessAuthority.localChanges,
                    clock = System::currentTimeMillis,
                    processEpoch = java.util.UUID.randomUUID().toString(),
                ),
            )
        }
        addSingletonFactory {
            mihon.data.sync.session.AuthSourceSessionExchangePort(
                store = get(),
                platformAdapter = get(),
            )
        }
        addSingletonFactory {
            val sources = get<SourceManager>()
            val diagnosticEnvironment = mihon.data.sync.runtime.SyncDiagnosticEnvironment(
                platform = "ANDROID",
                appVersion = AndroidBuildConfig.VERSION_NAME,
                sourceRevision = AndroidBuildConfig.COMMIT_SHA,
                releaseIdentity = AndroidBuildConfig.APPLICATION_ID,
                build = AndroidBuildConfig.VERSION_CODE.toString(),
                releaseBuild = !AndroidBuildConfig.DEBUG,
            )
            SyncRuntime(
                handler = get(),
                bootstrap = get(),
                creatorIndexWriter = get(),
                creatorRepository = get(),
                extractCreators = get(),
                sourceAvailable = { sources.get(it) != null },
                secureStore = get(),
                preferenceStore = get(),
                productionClient = get<NetworkHelper>().client,
                persistentObjectCacheDirectory = get<Application>().cacheDir.resolve("mihon-sync-objects").toOkioPath(),
                failureLogDirectory = get<Application>().filesDir.resolve("sync-failures").toOkioPath(),
                repositoryScope = eu.kanade.tachiyomi.BuildConfig.SYNC_ACCEPTANCE_REPOSITORY
                    .takeIf { it.isNotEmpty() }
                    ?.let(mihon.data.sync.auth.SyncRepositoryScope::acceptance)
                    ?: mihon.data.sync.auth.SyncRepositoryScope.Default,
                diagnosticDirectory = get<Application>().cacheDir.resolve("sync-diagnostics").toOkioPath(),
                diagnosticEnvironment = diagnosticEnvironment,
                diagnosticJournal = mihon.data.sync.runtime.SyncDiagnosticJournal(
                    get<Application>().filesDir.resolve("sync-diagnostics-journal").toOkioPath(),
                    diagnosticEnvironment,
                ),
                sourceSessionExchange = get<mihon.data.sync.session.AuthSourceSessionExchangePort>(),
            ).also { runtime ->
                eu.kanade.tachiyomi.data.sync.AndroidRecoveryProfile.origin(get<Application>())
                    ?.let(runtime::markExternalUnverifiedRecoveryOrigin)
            }
        }
        addSingletonFactory { AndroidSyncScheduler(get<Application>(), get()) }
        addSingletonFactory<CategoryRepository> { CategoryRepositoryImpl(get()) }
        addFactory { GetCategories(get()) }
        addFactory { ResetCategoryFlags(get(), get()) }
        addFactory { SetDisplayMode(get()) }
        addFactory { SetSortModeForCategory(get(), get()) }
        addFactory { CreateCategoryWithName(get(), get()) }
        addFactory { RenameCategory(get()) }
        addFactory { ReorderCategory(get()) }
        addFactory { UpdateCategory(get()) }
        addFactory { DeleteCategory(get(), get(), get()) }

        addSingletonFactory { CreatorArchiveLegacyBridge(get()) }
        addSingletonFactory<CreatorArchiveBootstrap> { CreatorArchiveLegacyBootstrap(get()) }
        addSingletonFactory<BackupRestoreSync> { SyncBackupRestorer(get(), get()) }
        addSingletonFactory {
            tachiyomi.domain.creator.service.CreatorDiscoverySchedule(
                get<tachiyomi.domain.creator.service.CreatorDiscoveryPreferences>()::current,
            )
        }
        addSingletonFactory {
            tachiyomi.domain.creator.service.CreatorTitleAttributionPolicy(
                get<tachiyomi.domain.creator.service.CreatorDiscoveryPreferences>(),
            )
        }
        addSingletonFactory { ExtractCreatorsFromManga(get()) }
        addSingletonFactory {
            CreatorRepositoryImpl(
                handler = get(),
                bootstrap = get(),
                discoverySchedule = get(),
                extractCreators = get(),
            )
        }
        addSingletonFactory<CreatorRepository> { get<CreatorRepositoryImpl>() }
        addSingletonFactory<CreatorArchiveRepository> { get<CreatorRepositoryImpl>() }
        addSingletonFactory { CreatorArchive(get<CreatorRepository>(), get<CreatorArchiveRepository>()) }
        addFactory { ManageCreatorIdentity(get<CreatorArchiveRepository>()) }
        addSingletonFactory<CreatorLibraryIndexWriter> { get<CreatorRepositoryImpl>() }
        addSingletonFactory<tachiyomi.data.backup.AuthorArchiveBackupContributor> {
            tachiyomi.data.backup.SqlDelightAuthorArchiveBackupContributor(
                get(),
                awaitIdentityReady = get<CreatorRepositoryImpl>()::awaitIdentityReady,
            )
        }
        addSingletonFactory { MangaRepositoryImpl(get(), get<CreatorLibraryIndexWriter>(), get()) }
        addSingletonFactory<MangaRepository> { get<MangaRepositoryImpl>() }
        addSingletonFactory<CreatorLibraryMangaSource> { get<MangaRepositoryImpl>() }
        addSingletonFactory {
            CreatorLibraryIndexer(get(), get(), get())
        }
        addSingletonFactory {
            tachiyomi.domain.creator.service.CreatorTitleAttributionEditor(get(), get(), get(), get(), get(), get())
        }
        addSingletonFactory { SourceMangaSearchService() }
        addSingletonFactory<tachiyomi.domain.creator.service.CreatorDiscoverySourcePort> {
            val sources = get<SourceManager>()
            val extensionManager = get<ExtensionManager>()
            tachiyomi.domain.creator.service.CatalogueCreatorDiscoverySourceAdapter(
                enabledSourcesProvider = { sources.getCatalogueSources() },
                sourceResolver = { sources.get(it) as? eu.kanade.tachiyomi.source.CatalogueSource },
                sourceMangaSearchService = get(),
                titleAttributionPolicy = get(),
                registeredSourceIdProvider = sources::getRegisteredSourceId,
                languageProfileProvider = { metadata ->
                    metadata.language?.takeIf(String::isNotBlank)
                        ?.let(tachiyomi.domain.creator.service.CreatorSourceReadingLanguageProfile::Single)
                        ?: tachiyomi.domain.creator.service.CreatorSourceReadingLanguageProfile.Unknown
                },
                identitySnapshotProvider = {
                    val installed = extensionManager.installedExtensionsFlow.value
                    val lookup: tachiyomi.domain.creator.service.CreatorSourceIdentityLookup = { source, registeredId ->
                        val owner = installed.firstOrNull { extension -> extension.sources.any { it === source } }
                        eu.kanade.tachiyomi.network.SourceFailureIdentity(
                            registeredId,
                            owner?.pkgName,
                            owner?.name,
                            owner?.versionName,
                            owner?.versionCode,
                        )
                    }
                    lookup
                },
            )
        }
        addFactory {
            CreatorDiscoveryService(
                creatorRepository = get(),
                archiveRepository = get(),
                sourcePort = get(),
                schedule = get(),
                titleAttributionPolicy = get(),
            )
        }
        addFactory { GetCreators(get<CreatorRepository>()) }
        addFactory { GetCreatorDetails(get<CreatorRepository>()) }
        addFactory { SetCreatorFollow(get<CreatorRepository>()) }
        addFactory { DiscoverCreatorWorks(get<CreatorDiscoveryService>(), get<GetCreatorDetails>()) }
        addFactory { GetDuplicateLibraryManga(get()) }
        addFactory { GetFavorites(get()) }
        addFactory { GetLibraryManga(get()) }
        addFactory { GetMangaWithChapters(get(), get()) }
        addFactory { GetMangaByUrlAndSourceId(get()) }
        addFactory { GetManga(get()) }
        addFactory { GetNextChapters(get(), get(), get()) }
        addFactory { GetUpcomingManga(get()) }
        addFactory { ResetViewerFlags(get()) }
        addFactory { SetMangaChapterFlags(get()) }
        addFactory { FetchInterval(get()) }
        addFactory { SetMangaDefaultChapterFlags(get(), get(), get()) }
        addFactory { SetMangaViewerFlags(get()) }
        addFactory { NetworkToLocalManga(get()) }
        addFactory {
            val extensionManager = get<ExtensionManager>()
            UpdateManga(get(), get(), get()) { sourceId ->
                SourceDateExtensionIdentity(
                    packageName = extensionManager.getExtensionPackage(sourceId) ?: "builtin.source",
                    version = extensionManager.getExtensionVersion(sourceId) ?: "builtin",
                )
            }
        }
        addFactory { UpdateLibraryMembership(get<MangaRepository>()) }
        addSingletonFactory {
            val extensions = get<ExtensionManager>()
            tachiyomi.data.chapter.SourceChapterCatalogWriter(get(), get(), get(), get()) { sourceId ->
                SourceDateExtensionIdentity(
                    extensions.getExtensionPackage(sourceId) ?: "builtin.source",
                    extensions.getExtensionVersion(sourceId) ?: "builtin",
                )
            }
        }
        addSingletonFactory<tachiyomi.domain.reader.interactor.ReaderCatalogPreparation> {
            eu.kanade.tachiyomi.ui.reader.AndroidReaderCatalogPreparation(
                get(),
                get(),
                get(),
                get(),
                downloadPolicy = { get<FilterChaptersForDownload>().snapshot(it) },
                markDuplicateAsRead = {
                    get<LibraryPreferences>().markDuplicateReadChapterAsRead().get()
                        .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
                },
                finishDownloads = { manga, source, phase ->
                    get<SyncChaptersWithSource>().finishPhase(manga, source, phase) { }
                },
            )
        }
        addFactory { UpdateMangaNotes(get()) }
        addFactory { SetMangaCategories(get()) }
        addFactory { GetExcludedScanlators(get()) }
        addFactory { SetExcludedScanlators(get()) }
        addFactory {
            MigrateMangaUseCase(
                get(), get(), get(), get(), get(), get(), get(), get(), get(),
            )
        }

        addSingletonFactory<ReleaseService> {
            ReleaseServiceImpl(get<NetworkHelper>().client, get(), AndroidPlatformInfo())
        }
        addFactory { GetApplicationRelease(get(), get()) }

        addSingletonFactory<TrackRepository> { TrackRepositoryImpl(get()) }
        addFactory { TrackChapter(get(), get(), get(), get()) }
        addFactory { AddTracks(get(), get(), get(), get()) }
        addFactory { RefreshTracks(get(), get(), get(), get()) }
        addFactory { DeleteTrack(get()) }
        addFactory { GetTracksPerManga(get()) }
        addFactory { GetTracks(get()) }
        addFactory { InsertTrack(get()) }
        addFactory { SyncChapterProgressWithTrack(get(), get(), get()) }

        addSingletonFactory<ChapterRepository> { ChapterRepositoryImpl(get(), get<CreatorLibraryIndexWriter>(), get()) }
        addFactory { GetChapter(get()) }
        addFactory { GetChaptersByMangaId(get()) }
        addFactory { GetBookmarkedChaptersByMangaId(get()) }
        addFactory { GetChapterByUrlAndMangaId(get()) }
        addFactory { UpdateChapter(get()) }
        addFactory { BatchUpdateChapters() }
        addFactory { SetReadStatus(get(), get(), get(), get()) }
        addFactory { ShouldUpdateDbChapter() }
        addFactory { SyncChaptersWithSource(get(), get(), get(), get(), get(), get(), get(), get(), get()) }
        addFactory { GetAvailableScanlators(get()) }
        addFactory { FilterChaptersForDownload(get(), get(), get()) }

        addSingletonFactory<HistoryRepository> { HistoryRepositoryImpl(get()) }
        addFactory { GetHistory(get()) }
        addFactory { UpsertHistory(get()) }
        addFactory { RemoveHistory(get()) }
        addFactory { GetTotalReadDuration(get()) }

        addSingletonFactory<ReadingProgressRepository> { SqlDelightReadingProgressRepository(get()) }
        addFactory { RecordReadingProgress(get()) }

        addFactory { DeleteDownload(get(), get()) }

        addFactory { GetExtensionsByType(get(), get()) }
        addFactory { ObserveExtensionSuggestions(get(), get()) }
        addFactory { ExtensionSuggestionPreferences(get()) }
        addSingletonFactory {
            val manager = get<ExtensionManager>()
            val preferences = get<SourcePreferences>()
            val localPreferences = get<ExtensionSuggestionPreferences>()
            val basePreferences = get<eu.kanade.domain.base.BasePreferences>()
            eu.kanade.tachiyomi.extension.AndroidExtensionSuggestionBatch(
                manager,
                get<ObserveExtensionSuggestions>().subscribe(
                    manager.suggestionCatalog,
                    manager.inventory,
                    preferences.showNsfwSource().changes(),
                    localPreferences.ignoredIdentities(),
                ),
                localPreferences,
                { basePreferences.extensionInstaller().get() },
            )
        }
        addFactory {
            val batch = get<eu.kanade.tachiyomi.extension.AndroidExtensionSuggestionBatch>()
            val suggestionPreferences = get<ExtensionSuggestionPreferences>()
            ExtensionsScreenModel(
                suggestionPreferences = suggestionPreferences,
                suggestions = batch.suggestions,
                suggestionBatch = batch,
            )
        }
        addFactory { GetExtensionSources(get()) }
        addFactory { GetExtensionLanguages(get(), get()) }

        addSingletonFactory<UpdatesRepository> { UpdatesRepositoryImpl(get()) }
        addFactory { GetUpdates(get()) }

        addSingletonFactory<SourceRepository> { SourceRepositoryImpl(get(), get()) }
        addSingletonFactory<AndroidSourceRepository> { get<SourceRepository>() as AndroidSourceRepository }
        addSingletonFactory<StubSourceRepository> { StubSourceRepositoryImpl(get()) }
        addFactory { GetEnabledSources(get(), get()) }
        addFactory { GetLanguagesWithSources(get(), get()) }
        addFactory { GetRemoteManga(get()) }
        addFactory { GetSourcesWithFavoriteCount(get(), get()) }
        addFactory { GetSourcesWithNonLibraryManga(get()) }
        addFactory { SetMigrateSorting(get()) }
        addFactory { ToggleLanguage(get()) }
        addFactory { ToggleSource(get()) }
        addFactory { ToggleSourcePin(get()) }
        addFactory { TrustExtension(get(), get()) }

        addSingletonFactory<ExtensionRepoRepository> { ExtensionRepoRepositoryImpl(get()) }
        addFactory { ExtensionRepoService(get(), get()) }
        addFactory { GetExtensionRepo(get()) }
        addFactory { GetExtensionRepoCount(get()) }
        addFactory { CreateExtensionRepo(get(), get()) }
        addFactory { DeleteExtensionRepo(get()) }
        addFactory { ReplaceExtensionRepo(get()) }
        addFactory { UpdateExtensionRepo(get(), get()) }
        addFactory { ToggleIncognito(get()) }
        addFactory { GetIncognitoState(get(), get(), get()) }
    }
}
