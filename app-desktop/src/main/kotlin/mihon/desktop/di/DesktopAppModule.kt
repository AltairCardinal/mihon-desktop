package mihon.desktop.di

import android.app.Application
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.sun.jna.Platform
import dev.mihon.injekt.patchInjekt
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.SourceCompatibilityException
import eu.kanade.tachiyomi.network.SourceOperationPhase
import eu.kanade.tachiyomi.network.guardSourceOperation
import eu.kanade.tachiyomi.network.rethrowSourceControlFailure
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import mihon.data.repository.ExtensionRepoRepositoryImpl
import mihon.desktop.BuildInfo
import mihon.desktop.backup.BackupRestoreScreenModelFactory
import mihon.desktop.compat.AndroidCompat
import mihon.desktop.domain.DesktopCustomCoverStore
import mihon.desktop.domain.DesktopMigrateMangaUseCase
import mihon.desktop.domain.DesktopNotification
import mihon.desktop.domain.DesktopNotificationService
import mihon.desktop.domain.DesktopSystemNotifier
import mihon.desktop.domain.DesktopTrackerSessionProvider
import mihon.desktop.domain.GetAvailableScanlators
import mihon.desktop.domain.GetExcludedScanlators
import mihon.desktop.domain.LibraryUpdateChecker
import mihon.desktop.domain.LibraryUpdateScheduler
import mihon.desktop.domain.MigrationOptions
import mihon.desktop.domain.ReaderModeMemoryCleaner
import mihon.desktop.domain.ReaderProgressTracker
import mihon.desktop.domain.SaveSourceMangaForDetails
import mihon.desktop.domain.SetExcludedScanlators
import mihon.desktop.download.DesktopDownloadDirectoryController
import mihon.desktop.download.DesktopDownloadPreferences
import mihon.desktop.extension.CreativeComicBrowserStorage
import mihon.desktop.extension.CreativeComicMaterialSettlement
import mihon.desktop.extension.CreativeComicRequestGate
import mihon.desktop.extension.CreativeComicSessionRuntime
import mihon.desktop.extension.DefaultDesktopArtifactAuthenticator
import mihon.desktop.extension.DesktopArtifactAuthenticator
import mihon.desktop.extension.DesktopExtensionApi
import mihon.desktop.extension.DesktopExtensionLoader
import mihon.desktop.extension.DesktopExtensionManager
import mihon.desktop.js.DesktopJsEngine
import mihon.desktop.license.ClasspathDependencyNoticeProvider
import mihon.desktop.license.DependencyNoticeProvider
import mihon.desktop.migration.DesktopBatchMigrationController
import mihon.desktop.network.AuthenticatedCookieLookup
import mihon.desktop.network.DesktopAuthenticatedSessionCommitter
import mihon.desktop.network.DesktopBrowserOpener
import mihon.desktop.network.DesktopChallengeBrowserLoginBridge
import mihon.desktop.network.DesktopNetworkMaintenancePort
import mihon.desktop.network.DesktopSourceLoginSessionFactory
import mihon.desktop.network.FlareSolverrClient
import mihon.desktop.platform.CredentialNamespace
import mihon.desktop.platform.DesktopCredentialStore
import mihon.desktop.platform.DesktopFilePicker
import mihon.desktop.platform.DesktopNativeSharePort
import mihon.desktop.platform.DesktopNetworkHelper
import mihon.desktop.platform.DesktopPlatformPaths
import mihon.desktop.platform.DesktopShareService
import mihon.desktop.platform.OsCredentialBackend
import mihon.desktop.platform.SwingDesktopFilePicker
import mihon.desktop.platform.defaultDesktopNativeSharePort
import mihon.desktop.platform.installDesktopHttpAgentCompatibilityProperty
import mihon.desktop.privacy.DesktopPrivacyCapabilities
import mihon.desktop.privacy.DesktopWindowPrivacy
import mihon.desktop.privacy.DesktopWindowPrivacyController
import mihon.desktop.reader.DesktopReaderRuntimeFactory
import mihon.desktop.reader.ReaderPreferences
import mihon.desktop.security.DesktopAppLock
import mihon.desktop.security.DesktopPassphraseVerifier
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.LibraryCategoryPrefs
import mihon.desktop.settings.LibraryPreferenceMigration
import mihon.desktop.source.DesktopSourceManager
import mihon.desktop.source.DesktopSourceRepository
import mihon.desktop.source.LocalSourceScanService
import mihon.desktop.task.DesktopTaskScheduler
import mihon.desktop.task.FileTaskCheckpointStore
import mihon.desktop.test.http.MigrationBatchTestBridge
import mihon.desktop.test.http.SourceExtensionTestModeBridge
import mihon.desktop.test.http.SourceExtensionTestModeController
import mihon.desktop.tracking.DesktopTrackerOAuthCallbackBroker
import mihon.desktop.tracking.DesktopTrackerServiceRegistry
import mihon.desktop.tracking.DesktopTrackerSyncScheduler
import mihon.desktop.ui.extension.DesktopExtensionPresentationPort
import mihon.desktop.ui.extension.DesktopExtensionSourcePreferenceAdapter
import mihon.desktop.ui.extension.ExtensionsScreenModel
import mihon.desktop.ui.settings.DesktopDirectoryOpenPort
import mihon.desktop.ui.settings.DesktopUpdateScreenModel
import mihon.desktop.ui.source.desktopSourceErrorMessage
import mihon.desktop.update.DesktopUpdateController
import mihon.desktop.update.DesktopUpdateDownloader
import mihon.desktop.update.DesktopUpdateInstaller
import mihon.desktop.update.InstallerTrust
import mihon.domain.chapter.interactor.FilterChaptersForDownload
import mihon.domain.extension.presentation.ExtensionPresentationOptions
import mihon.domain.extension.suggestion.ObserveExtensionSuggestions
import mihon.domain.extensionrepo.interactor.CreateExtensionRepo
import mihon.domain.extensionrepo.interactor.DeleteExtensionRepo
import mihon.domain.extensionrepo.interactor.GetExtensionRepo
import mihon.domain.extensionrepo.interactor.ReplaceExtensionRepo
import mihon.domain.extensionrepo.interactor.UpdateExtensionRepo
import mihon.domain.extensionrepo.repository.ExtensionRepoRepository
import mihon.domain.extensionrepo.service.ExtensionRepoService
import mihon.domain.upcoming.interactor.GetUpcomingManga
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath
import tachiyomi.core.common.feedback.DiagnosticEvents
import tachiyomi.core.common.preference.DesktopPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.storage.DesktopStorageFolderProvider
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.data.DatabaseHandler
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.JvmDatabaseHandler
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import tachiyomi.data.category.CategoryRepositoryImpl
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.creator.CreatorArchiveLegacyBootstrap
import tachiyomi.data.creator.CreatorArchiveLegacyBridge
import tachiyomi.data.creator.CreatorRepositoryImpl
import tachiyomi.data.download.PersistentDownloadStore
import tachiyomi.data.history.HistoryRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.data.reader.SqlDelightReadingProgressRepository
import tachiyomi.data.release.DesktopPlatformInfo
import tachiyomi.data.release.PlatformInfo
import tachiyomi.data.release.ReleaseServiceImpl
import tachiyomi.data.track.TrackRepositoryImpl
import tachiyomi.data.updates.UpdatesRepositoryImpl
import tachiyomi.domain.category.interactor.CreateCategoryWithName
import tachiyomi.domain.category.interactor.DeleteCategory
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.interactor.RenameCategory
import tachiyomi.domain.category.interactor.ReorderCategory
import tachiyomi.domain.category.interactor.SetDisplayMode
import tachiyomi.domain.category.interactor.SetMangaCategories
import tachiyomi.domain.category.interactor.SetSortModeForCategory
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.interactor.GetBookmarkedChaptersByMangaId
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.interactor.SetChapterReadStatus
import tachiyomi.domain.chapter.interactor.SetMangaDefaultChapterFlags
import tachiyomi.domain.chapter.interactor.UpdateChapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.chapter.service.finishDirectoryFiles
import tachiyomi.domain.creator.interactor.CreatorArchive
import tachiyomi.domain.creator.interactor.DiscoverCreatorWorks
import tachiyomi.domain.creator.interactor.GetCreatorDetails
import tachiyomi.domain.creator.interactor.GetCreators
import tachiyomi.domain.creator.interactor.LinkMangaCreator
import tachiyomi.domain.creator.interactor.SetCreatorFollow
import tachiyomi.domain.creator.model.SourceDateExtensionIdentity
import tachiyomi.domain.creator.repository.CreatorArchiveBootstrap
import tachiyomi.domain.creator.repository.CreatorArchiveRepository
import tachiyomi.domain.creator.repository.CreatorLibraryIndexWriter
import tachiyomi.domain.creator.repository.CreatorLibraryMangaSource
import tachiyomi.domain.creator.repository.CreatorRepository
import tachiyomi.domain.creator.service.CatalogueCreatorDiscoverySourceAdapter
import tachiyomi.domain.creator.service.CreatorDiscoveryService
import tachiyomi.domain.creator.service.CreatorDiscoverySourcePort
import tachiyomi.domain.creator.service.CreatorLibraryIndexer
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.history.interactor.GetNextChapters
import tachiyomi.domain.history.interactor.RemoveHistory
import tachiyomi.domain.history.interactor.UpsertHistory
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetDuplicateLibraryManga
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.interactor.SetMangaChapterFlags
import tachiyomi.domain.manga.interactor.UpdateLibraryMembership
import tachiyomi.domain.manga.interactor.UpdateManga
import tachiyomi.domain.manga.interactor.UpdateMangaNotes
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.reader.interactor.RecordReadingProgress
import tachiyomi.domain.release.interactor.GetApplicationRelease
import tachiyomi.domain.release.service.ApplicationUpdatePreferences
import tachiyomi.domain.release.service.ReleaseService
import tachiyomi.domain.source.repository.SourceRepository
import tachiyomi.domain.source.service.AuthenticatedCookie
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.source.service.SourceMangaSearchService
import tachiyomi.domain.source.service.toSourceAppError
import tachiyomi.domain.track.interactor.DeleteTrack
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.interactor.GetTracksPerManga
import tachiyomi.domain.track.interactor.InsertTrack
import tachiyomi.domain.track.interactor.ReadingProgressTrackSync
import tachiyomi.domain.track.interactor.SyncReadingProgressWithTrack
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.domain.track.service.TrackerServiceRegistry
import tachiyomi.domain.track.service.TrackerSessionProvider
import tachiyomi.domain.updates.interactor.GetUpdates
import tachiyomi.domain.updates.repository.UpdatesRepository
import tachiyomi.domain.updates.service.UpdatesPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.addSingletonFactory
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Properties

/**
 * The paths and preference store that belong to the current startup.
 */
internal data class DesktopStartupContext(
    val paths: DesktopPlatformPaths,
    val preferenceStore: DesktopPreferenceStore,
    val syncRepositoryScope: mihon.data.sync.auth.SyncRepositoryScope,
)

/**
 * Resolves the startup context without registering anything in the container.
 *
 * The window is created before the dependency graph is ready, so the startup needs the
 * persisted window geometry without a fully initialized container.
 */
internal fun resolveDesktopStartupContext(
    profile: mihon.desktop.test.DesktopTestProfile?,
    syncRepositoryScope: mihon.data.sync.auth.SyncRepositoryScope = mihon.data.sync.auth.SyncRepositoryScope.Default,
): DesktopStartupContext {
    val paths = profile?.paths ?: DesktopPlatformPaths.current(createDirectories = false)
    val preferenceStore = profile?.preferences()
        ?: paths.recoveryProfileRoot?.let(mihon.desktop.platform.DesktopRecoveryProfile::preferences)
        ?: DesktopPreferenceStore()
    return DesktopStartupContext(paths, preferenceStore, syncRepositoryScope)
}

/**
 * Window geometry store that reads and writes the persisted geometry directly.
 */
internal fun desktopWindowGeometryStore(
    preferenceStore: PreferenceStore,
): mihon.desktop.platform.DesktopWindowGeometryStore {
    val preference = preferenceStore.getString(Preference.appStateKey("desktop_window_geometry"), "")
    return object : mihon.desktop.platform.DesktopWindowGeometryStore {
        override fun read(): String = preference.get()

        override fun write(value: String): Boolean = mihon.desktop.settings.saveDesktopPreference(preference, value)
    }
}

/**
 * Initializes all desktop DI bindings.
 * Call once at application startup before showing any UI.
 */
suspend fun initDesktopDI(
    syncRepositoryScope: mihon.data.sync.auth.SyncRepositoryScope = mihon.data.sync.auth.SyncRepositoryScope.Default,
) {
    val paths = DesktopPlatformPaths.current(createDirectories = false)
    initDesktopDI(paths, syncRepositoryScope = syncRepositoryScope)
}

internal suspend fun initDesktopDI(
    paths: DesktopPlatformPaths,
    preferenceStore: DesktopPreferenceStore = paths.recoveryProfileRoot
        ?.let(mihon.desktop.platform.DesktopRecoveryProfile::preferences) ?: DesktopPreferenceStore(),
    syncRepositoryScope: mihon.data.sync.auth.SyncRepositoryScope = mihon.data.sync.auth.SyncRepositoryScope.Default,
) {
    mihon.desktop.startup.DesktopStartupTrace.mark("di-begin")
    initAndroidCompatApplication()
    prepareDesktopProfile(paths, preferenceStore)
    initConfigLayer(paths.configDir, preferenceStore)
    mihon.desktop.startup.DesktopStartupTrace.mark("di-config")
    paths.recoveryProfileRoot?.let { root ->
        Injekt.addSingleton<FolderProvider>(DesktopStorageFolderProvider(File(root, "storage")))
    }
    // Opening the database loads the JDBC driver, extracts the native library and
    // runs the pending migration. None of that touches the container, so it runs
    // while the network layer is being built.
    val (networkHelper, handler) = coroutineScope {
        val driverJob = async(Dispatchers.IO) { createDriver(paths.databaseFile) }
        val networkHelper = initNetworkLayer(paths, preferenceStore)
        mihon.desktop.startup.DesktopStartupTrace.mark("di-network")
        val handler = initDataLayer(paths, driver = driverJob.await())
        mihon.desktop.startup.DesktopStartupTrace.mark("di-data")
        networkHelper to handler
    }
    initExtensionLayer(paths, networkHelper, handler)
    mihon.desktop.startup.DesktopStartupTrace.mark("di-extension")
    initDomainLayer(handler)
    mihon.desktop.startup.DesktopStartupTrace.mark("di-domain")
    try {
        initUILayer(
            paths,
            preferenceStore,
            networkHelper,
            handler,
            startDownloadWorker = false,
            syncRepositoryScope = syncRepositoryScope,
        )
    } catch (failure: Throwable) {
        try {
            (handler as JvmDatabaseHandler).close()
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        try {
            networkHelper.close()
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
    mihon.desktop.startup.DesktopStartupTrace.mark("di-ui")
}

internal fun initDesktopConfigurationForTest(appDir: File, preferenceStore: PreferenceStore) {
    registerDesktopSettings(preferenceStore)
    registerDesktopReader(preferenceStore)
    Injekt.addSingleton<PreferenceStore>(preferenceStore)
    Injekt.addSingleton<FolderProvider>(DesktopStorageFolderProvider(appDir))
    Injekt.addSingleton<PlatformInfo>(DesktopPlatformInfo())
}

private fun initAndroidCompatApplication() {
    AndroidCompat.initialize()
    val application = Application()
    AndroidCompat.startApp(application)
    Injekt.addSingleton(application)
}

internal suspend fun initDesktopDIForTest(
    appDir: File,
    preferenceStore: PreferenceStore,
    libraryProvider: (suspend () -> List<tachiyomi.domain.library.model.LibraryManga>)? = null,
    updateManga: (suspend (tachiyomi.domain.manga.model.Manga) -> LibraryUpdateChecker.UpdateResult)? = null,
    startDownloadWorker: Boolean = false,
    downloadFileOperations: mihon.desktop.download.DownloadFileOperations =
        mihon.desktop.download.DefaultDownloadFileOperations,
    browserOpener: DesktopBrowserOpener? = null,
    artifactAuthenticator: DesktopArtifactAuthenticator = DefaultDesktopArtifactAuthenticator,
    credentialBackendFactory: (CredentialNamespace) -> mihon.desktop.platform.CredentialBackend =
        { namespace -> OsCredentialBackend(namespace = namespace) },
    profileDirectoryOpener: (File) -> Boolean = mihon.desktop.ui.settings.DesktopDirectoryOpener::open,
    nativeSharePort: DesktopNativeSharePort = defaultDesktopNativeSharePort(),
    trackerServiceRegistry: TrackerServiceRegistry? = null,
    trackerConnectivity: mihon.desktop.tracking.DesktopNetworkConnectivity =
        mihon.desktop.tracking.JvmDesktopNetworkConnectivity,
    chapterRepositoryOverride: ((ChapterRepository) -> ChapterRepository)? = null,
    categoryRepositoryOverride: ((CategoryRepository) -> CategoryRepository)? = null,
    mangaRepositoryOverride: ((MangaRepository) -> MangaRepository)? = null,
    builtInSources: List<CatalogueSource>? = null,
    taskStoreFactory: ((java.nio.file.Path) -> FileTaskCheckpointStore)? = null,
    deviceConditionsOverride: mihon.desktop.platform.DesktopDeviceConditions? = null,
    syncRepositoryScope: mihon.data.sync.auth.SyncRepositoryScope = mihon.data.sync.auth.SyncRepositoryScope.Default,
    sourceSessionCookieContracts: mihon.domain.sync.session.SourceSessionCookieContracts =
        mihon.domain.sync.session.SourceSessionCookieContracts.production(),
    sourceSessionLogoutContracts: mihon.desktop.sync.DesktopSourceLogoutContracts =
        mihon.desktop.sync.DesktopSourceLogoutContracts.production(),
): DesktopTestDIContext {
    activeDesktopTestDIContext?.closeAndJoin()
    patchInjekt()
    initAndroidCompatApplication()
    val paths = desktopPaths(appDir)
    prepareDesktopProfile(paths, preferenceStore)
    initDesktopConfigurationForTest(appDir, preferenceStore)
    val networkHelper = initNetworkLayer(paths, preferenceStore, browserOpener)
    val handler = initDataLayer(paths, chapterRepositoryOverride, categoryRepositoryOverride, mangaRepositoryOverride)
    initExtensionLayer(paths, networkHelper, handler, artifactAuthenticator, trackerServiceRegistry, builtInSources)
    // Tests need a deterministic set of sources, so the background load is awaited.
    Injekt.get<DesktopExtensionManager>().awaitInitialized()
    initDomainLayer(handler, sourceSessionCookieContracts, sourceSessionLogoutContracts)
    try {
        initUILayer(
            paths,
            preferenceStore,
            networkHelper,
            handler,
            libraryProvider,
            updateManga,
            startDownloadWorker,
            downloadFileOperations,
            credentialBackendFactory,
            profileDirectoryOpener,
            nativeSharePort,
            trackerConnectivity,
            taskStoreFactory,
            deviceConditionsOverride,
            syncRepositoryScope,
        )
    } catch (failure: Throwable) {
        try {
            (handler as JvmDatabaseHandler).close()
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        try {
            networkHelper.close()
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
        throw failure
    }
    return DesktopTestDIContext(
        handler = handler as JvmDatabaseHandler,
        networkHelper = networkHelper,
        scheduler = Injekt.get(),
        creatorDiscoveryScheduler = Injekt.get(),
        downloadManager = Injekt.get(),
        extensionManager = Injekt.get(),
        extensionScreenModel = Injekt.get(),
        extensionController = Injekt.get(),
        libraryScreenModel = Injekt.get(),
        libraryController = Injekt.get(),
        runtime = Injekt.get(),
    ).also { activeDesktopTestDIContext = it }
}

private fun prepareDesktopProfile(paths: DesktopPlatformPaths, preferenceStore: PreferenceStore) {
    if (!paths.configDir.exists() && preferenceStore is DesktopPreferenceStore &&
        preferenceStore.getBoolean("use_biometric_lock", false).get()
    ) {
        preferenceStore.clearAndFlush()
    }
    paths.defaultDirectories().forEach(File::mkdirs)
}

private var activeDesktopTestDIContext: DesktopTestDIContext? = null

internal class DesktopTestDIContext(
    val handler: JvmDatabaseHandler,
    private val networkHelper: DesktopNetworkHelper,
    private val scheduler: LibraryUpdateScheduler,
    private val creatorDiscoveryScheduler: mihon.desktop.domain.CreatorDiscoveryScheduler,
    private val downloadManager: mihon.desktop.download.DesktopDownloadManager,
    private val extensionManager: DesktopExtensionManager,
    val extensionScreenModel: ExtensionsScreenModel,
    private val extensionController: SourceExtensionTestModeController,
    val libraryScreenModel: mihon.desktop.ui.library.LibraryScreenModel,
    val libraryController: mihon.desktop.test.http.LibraryMangaTestModeController,
    private val runtime: mihon.desktop.DesktopAppRuntime,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        if (closed) return
        libraryController.close()
        runtime.close()
        scheduler.stop()
        creatorDiscoveryScheduler.stop()
    }

    suspend fun closeAndJoin() {
        if (closed) return
        closed = true
        runtime.closeAndJoin()
        scheduler.stopAndJoin()
        creatorDiscoveryScheduler.stopAndJoin()
        libraryController.closeAndJoin()
        SourceExtensionTestModeBridge.clear(extensionController)
        extensionScreenModel.closeAndJoin()
        // Cancel calls before joining downloads because OkHttp execute() is blocking.
        networkHelper.client.dispatcher.cancelAll()
        downloadManager.stopAndJoin()
        extensionManager.close()
        networkHelper.close()
        handler.close()
        if (activeDesktopTestDIContext === this) activeDesktopTestDIContext = null
    }
}

// ── Config layer ─────────────────────────────────────────────────────────────
// Preferences, storage, platform metadata.
// No external dependencies.

internal fun initConfigLayer(
    appDir: File,
    preferenceStore: DesktopPreferenceStore = DesktopPreferenceStore(),
): DesktopPreferenceStore {
    Injekt.addSingleton<PreferenceStore>(preferenceStore)
    registerDesktopSettings(preferenceStore)
    registerDesktopReader(preferenceStore)
    Injekt.addSingleton<FolderProvider>(DesktopStorageFolderProvider())
    Injekt.addSingleton<PlatformInfo>(DesktopPlatformInfo())
    return preferenceStore
}

private fun registerDesktopSettings(preferenceStore: PreferenceStore) {
    val creatorPreferences = tachiyomi.domain.creator.service.CreatorDiscoveryPreferences(preferenceStore)
    Injekt.addSingleton(creatorPreferences)
    val titlePolicy = tachiyomi.domain.creator.service.CreatorTitleAttributionPolicy(creatorPreferences)
    Injekt.addSingleton(titlePolicy)
    Injekt.addSingleton(tachiyomi.domain.creator.interactor.ExtractCreatorsFromManga(titlePolicy))
    Injekt.addSingleton(tachiyomi.domain.creator.service.CreatorDiscoverySchedule(creatorPreferences::current))
    Injekt.addSingleton(
        if (preferenceStore is DesktopPreferenceStore) {
            DesktopAppPreferences(preferenceStore, preferenceStore.childNode("desktop/app"))
        } else {
            DesktopAppPreferences(preferenceStore)
        },
    )
    Injekt.addSingleton(SecurityPreferences(preferenceStore))
    Injekt.addSingleton(DesktopPrivacyCapabilities.production)
    Injekt.addSingleton(LibraryCategoryPrefs(preferenceStore))
}

private fun registerDesktopReader(preferenceStore: PreferenceStore) {
    Injekt.addSingleton(
        if (preferenceStore is DesktopPreferenceStore) {
            ReaderPreferences(preferenceStore, preferenceStore.childNode("desktop/reader"))
        } else {
            ReaderPreferences(preferenceStore)
        },
    )
}

// ── Network layer ─────────────────────────────────────────────────────────────
// HTTP client, JSON serializer, DoH, Cloudflare bypass.
// Depends on: config layer (preferenceStore for DoH setting).

internal fun initNetworkLayer(
    paths: DesktopPlatformPaths,
    preferenceStore: PreferenceStore,
    browserOpener: DesktopBrowserOpener? = null,
): DesktopNetworkHelper {
    return registerDesktopNetwork(paths, preferenceStore, browserOpener)
}

private fun registerDesktopNetwork(
    paths: DesktopPlatformPaths,
    preferenceStore: PreferenceStore,
    browserOpener: DesktopBrowserOpener?,
): DesktopNetworkHelper {
    installDesktopHttpAgentCompatibilityProperty()
    val dohProvider = preferenceStore.getObjectFromString(
        key = "doh_provider",
        defaultValue = mihon.desktop.settings.DohProvider.OFF,
        serializer = { it.name },
        deserializer = { mihon.desktop.settings.DohProvider.valueOf(it) },
    ).get()
    val appPreferences = Injekt.get<DesktopAppPreferences>()
    val browserBridge = DesktopChallengeBrowserLoginBridge(browserOpener = browserOpener)
    lateinit var networkHelper: DesktopNetworkHelper
    lateinit var authenticatedSessionCommitter: DesktopAuthenticatedSessionCommitter
    val challengeManager = mihon.desktop.network.CloudflareChallengeManager(
        browserAdapterProvider = browserBridge::adapterFor,
        openVerificationPage = { challenge, external ->
            if (external) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    challenge.verificationSite.isHttps &&
                        mihon.desktop.platform.DesktopUrlOpener.open(challenge.verificationSite.toString()).isSuccess
                }
            } else {
                Injekt.get<mihon.desktop.network.DesktopSourceBrowserEntryRuntime>()
                    .openVerificationPage(challenge).isSuccess
            }
        },
        committerProvider = { authenticatedSessionCommitter },
        flareSolverrClientProvider = {
            appPreferences.flareSolverrRuntimeConfig()?.let { config ->
                FlareSolverrClient(config.baseUrl.toString(), networkHelper.client)
            }
        },
        authenticatedCookieLookup = AuthenticatedCookieLookup { url ->
            networkHelper.cookieJar.get(url).map { cookie ->
                AuthenticatedCookie(
                    name = cookie.name,
                    value = cookie.value,
                    domain = cookie.domain,
                    hostOnly = cookie.hostOnly,
                    path = cookie.path,
                    expiresAt = cookie.expiresAt,
                    secure = cookie.secure,
                    httpOnly = cookie.httpOnly,
                )
            }
        },
    )
    networkHelper = DesktopNetworkHelper(
        cacheDir = paths.networkCacheDir,
        cookieStorageFile = paths.cookiesFile,
        dohProvider = dohProvider,
        globalMode = appPreferences.globalNetworkMode.get(),
        proxyConfig = appPreferences.proxyRuntimeConfig(),
        appPreferences = appPreferences,
        challengeManager = challengeManager,
    )
    networkHelper.bindCookieManagerAbi()
    authenticatedSessionCommitter = DesktopAuthenticatedSessionCommitter(networkHelper.cookieJar)
    Injekt.addSingleton(browserBridge)
    Injekt.addSingleton(challengeManager)
    Injekt.addSingleton(authenticatedSessionCommitter)
    Injekt.addSingleton<tachiyomi.domain.source.service.AuthenticatedSessionCommitter>(authenticatedSessionCommitter)
    Injekt.addSingleton(
        browserOpener?.let { DesktopSourceLoginSessionFactory(authenticatedSessionCommitter, it) }
            ?: DesktopSourceLoginSessionFactory(
                authenticatedSessionCommitter,
                nativeBrowserOpener = mihon.desktop.network.DesktopNativeBrowserLoginOpener {
                        context,
                        request,
                        ticket,
                    ->
                    Injekt.get<mihon.desktop.network.DesktopSourceBrowserEntryRuntime>().open(context, request, ticket)
                },
            ),
    )
    Injekt.addSingleton(networkHelper)
    Injekt.addSingleton(networkHelper.sourceSessionApplier)
    Injekt.addSingleton<DesktopNetworkMaintenancePort>(networkHelper)
    Injekt.addSingleton(networkHelper.client)
    Injekt.addSingleton(
        NetworkHelper(
            client = networkHelper.client,
            sourceClientProvider = networkHelper::clientForSource,
            extensionClientProvider = networkHelper::clientForCurrentExtension,
        ),
    )
    Injekt.addSingleton(
        Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        },
    )
    return networkHelper
}

// ── Data layer ────────────────────────────────────────────────────────────────
// SQLite database + all repository implementations.
// No dependency on network or extensions.

internal fun initDataLayer(
    paths: DesktopPlatformPaths,
    chapterRepositoryOverride: ((ChapterRepository) -> ChapterRepository)? = null,
    categoryRepositoryOverride: ((CategoryRepository) -> CategoryRepository)? = null,
    mangaRepositoryOverride: ((MangaRepository) -> MangaRepository)? = null,
    driver: SqlDriver? = null,
): DatabaseHandler {
    val handler = initDatabase(paths.databaseFile, driver)
    val categoryRepository: CategoryRepository = CategoryRepositoryImpl(handler).let { repository ->
        categoryRepositoryOverride?.invoke(repository) ?: repository
    }
    val historyRepository: HistoryRepository = HistoryRepositoryImpl(handler)
    val updatesRepository: UpdatesRepository = UpdatesRepositoryImpl(handler)
    val creatorArchiveBootstrap: CreatorArchiveBootstrap = CreatorArchiveLegacyBootstrap(
        CreatorArchiveLegacyBridge(handler),
    )
    val creatorRepositoryImpl = CreatorRepositoryImpl(
        handler = handler,
        bootstrap = creatorArchiveBootstrap,
        discoverySchedule = Injekt.get(),
        extractCreators = Injekt.get(),
    )
    val chapterRepository: ChapterRepository = ChapterRepositoryImpl(
        handler,
        creatorRepositoryImpl,
        Injekt.get(),
    ).let { repository ->
        chapterRepositoryOverride?.invoke(repository) ?: repository
    }
    val mangaRepositoryImpl = MangaRepositoryImpl(handler, creatorRepositoryImpl, Injekt.get())
    val mangaRepository: MangaRepository = mangaRepositoryOverride?.invoke(mangaRepositoryImpl) ?: mangaRepositoryImpl
    val creatorRepository: CreatorRepository = creatorRepositoryImpl
    val creatorLibraryIndexer = CreatorLibraryIndexer(
        mangaSource = mangaRepositoryImpl,
        indexWriter = creatorRepositoryImpl,
        extractCreators = Injekt.get(),
    )
    val authorArchiveBackupContributor = tachiyomi.data.backup.SqlDelightAuthorArchiveBackupContributor(
        handler,
        awaitIdentityReady = creatorRepositoryImpl::awaitIdentityReady,
    )
    val extensionRepoRepository: ExtensionRepoRepository = ExtensionRepoRepositoryImpl(handler)
    val trackRepository: TrackRepository = TrackRepositoryImpl(handler)
    Injekt.addSingleton(mangaRepository)
    Injekt.addSingleton(chapterRepository)
    Injekt.addSingleton(categoryRepository)
    Injekt.addSingleton(historyRepository)
    Injekt.addSingleton(updatesRepository)
    Injekt.addSingleton(creatorArchiveBootstrap)
    Injekt.addSingleton<mihon.data.sync.journal.BackupRestoreSync>(
        mihon.data.sync.journal.SyncBackupRestorer(handler, creatorArchiveBootstrap),
    )
    Injekt.addSingleton(creatorRepository)
    Injekt.addSingleton<CreatorArchiveRepository>(creatorRepositoryImpl)
    Injekt.addSingleton(CreatorArchive(creatorRepositoryImpl, creatorRepositoryImpl))
    Injekt.addSingleton<CreatorLibraryIndexWriter>(creatorRepositoryImpl)
    Injekt.addSingleton<CreatorLibraryMangaSource>(mangaRepositoryImpl)
    Injekt.addSingleton(creatorLibraryIndexer)
    Injekt.addSingleton(
        tachiyomi.domain.creator.service.CreatorTitleAttributionEditor(
            Injekt.get(),
            mangaRepository,
            mangaRepositoryImpl,
            creatorRepositoryImpl,
            Injekt.get(),
            Injekt.get(),
        ),
    )
    Injekt.addSingleton<tachiyomi.data.backup.AuthorArchiveBackupContributor>(authorArchiveBackupContributor)
    Injekt.addSingleton(extensionRepoRepository)
    Injekt.addSingleton(trackRepository)
    return handler
}

internal fun initDataLayer(appDir: File): DatabaseHandler = initDataLayer(
    desktopPaths(appDir),
)

private fun desktopPaths(appDir: File) =
    DesktopPlatformPaths(
        configDir = appDir,
        databaseFile = File(appDir, "mihon.db"),
        networkCacheDir = File(appDir, "cache/network"),
        cookiesFile = File(appDir, "cookies.json"),
        downloadsDir = File(appDir, "downloads"),
        extensionsDir = File(appDir, "extensions"),
        coversDir = File(appDir, "covers"),
        logsDir = File(appDir, "logs"),
        backupsDir = File(appDir, "backups"),
    )

// ── Extension layer ────────────────────────────────────────────────────────────
// Extension loader, source manager, extension API.
// Depends on: data layer (extensionRepoRepository), network layer.

internal fun initExtensionLayer(
    paths: DesktopPlatformPaths,
    networkHelper: DesktopNetworkHelper,
    handler: DatabaseHandler,
    artifactAuthenticator: DesktopArtifactAuthenticator = DefaultDesktopArtifactAuthenticator,
    trackerServiceRegistry: TrackerServiceRegistry? = null,
    builtInSources: List<CatalogueSource>? = null,
) {
    registerDesktopExtension(
        paths,
        networkHelper,
        handler,
        artifactAuthenticator,
        trackerServiceRegistry,
        builtInSources,
    )
}

private fun registerDesktopExtension(
    paths: DesktopPlatformPaths,
    networkHelper: DesktopNetworkHelper,
    handler: DatabaseHandler,
    artifactAuthenticator: DesktopArtifactAuthenticator,
    trackerServiceRegistry: TrackerServiceRegistry?,
    builtInSources: List<CatalogueSource>?,
) {
    val extensionRepoRepository = Injekt.get<ExtensionRepoRepository>()
    val extensionApi = DesktopExtensionApi(
        client = networkHelper.client,
        json = Injekt.get<Json>(),
        extensionRepoRepository = extensionRepoRepository,
    )
    val profileInjekt = Injekt
    val creativeComicGate = CreativeComicRequestGate {
        val applier = networkHelper.sourceSessionApplier
        applier.isMaterialRecoveryPending(CreativeComicMaterialSettlement.PARTICIPANT_ID) ||
            applier.isMaterialRecoveryPending(CreativeComicSessionRuntime.CLEAR_PARTICIPANT_ID) ||
            runCatching { profileInjekt.get<CreativeComicSessionRuntime>().publicationPending }.getOrDefault(true)
    }
    val extensionManager = DesktopExtensionManager(
        loader = DesktopExtensionLoader(paths.extensionsDir, networkHelper.extensionNetworkContext, creativeComicGate) {
            profileInjekt.get<mihon.domain.sync.security.SyncSecureStore>().read(CreativeComicBrowserStorage.RECORD_KEY)
        },
        artifactProvider = extensionApi::downloadArtifact,
        artifactAuthenticator = artifactAuthenticator,
    )
    extensionManager.loadAllAsync()
    networkHelper.bindSourceOwner(extensionManager::getExtensionPackage)
    Injekt.addSingleton(creativeComicGate)
    Injekt.addSingleton(extensionManager)
    Injekt.addSingleton(extensionApi)
    val appPreferences = Injekt.get<DesktopAppPreferences>()
    val sourceManager = if (builtInSources == null) {
        DesktopSourceManager(
            extensionManager = extensionManager,
            preferences = appPreferences,
            additionalSourceRegistrations = {
                mihon.desktop.test.http.ReaderTestModeSourceBridge.registrations() +
                    mihon.desktop.test.http.HistoryCatalogTestSourceBridge.registrations() +
                    mihon.desktop.test.http.SourceBrowserTestFixtureBridge.registrations()
            },
        )
    } else {
        DesktopSourceManager(
            extensionManager = extensionManager,
            preferences = appPreferences,
            builtinSources = builtInSources,
            additionalSourceRegistrations = {
                mihon.desktop.test.http.ReaderTestModeSourceBridge.registrations() +
                    mihon.desktop.test.http.HistoryCatalogTestSourceBridge.registrations() +
                    mihon.desktop.test.http.SourceBrowserTestFixtureBridge.registrations()
            },
        )
    }
    Injekt.addSingleton<SourceManager>(sourceManager)
    Injekt.addSingleton(sourceManager)
    val sourceRepository = DesktopSourceRepository(
        sourceManager,
        handler,
        unknownName = { MR.strings.unknown.localized() },
        failureIdentitySnapshot = {
            extensionManager.installedExtensions.value.flatMap { installed ->
                val metadata = installed.metadataSnapshot
                installed.sources.map { source ->
                    source to eu.kanade.tachiyomi.network.SourceFailureIdentity(
                        extensionPackage = metadata?.pkgName,
                        extensionName = metadata?.name,
                        versionName = metadata?.versionName,
                        versionCode = metadata?.versionCode,
                    )
                }
            }
        },
    )
    Injekt.addSingleton<SourceRepository>(sourceRepository)
    val suggestionObserver = ObserveExtensionSuggestions(sourceRepository, sourceManager)
    Injekt.addSingleton(suggestionObserver)
    val presentationPort = DesktopExtensionPresentationPort(
        extensionApi,
        extensionManager,
        sourcePreferences = DesktopExtensionSourcePreferenceAdapter(appPreferences),
        configuredRepositories = extensionRepoRepository.subscribeAll(),
        inventory = extensionManager.inventory,
    )
    Injekt.addSingleton(presentationPort)
    val extensionScreenModel = ExtensionsScreenModel(
        port = presentationPort,
        initialOptions = ExtensionPresentationOptions(
            showNsfw = appPreferences.showNsfwSources.get(),
            enabledLanguages = appPreferences.enabledLanguages.get(),
        ),
        onShowNsfwChanged = appPreferences.showNsfwSources::set,
        suggestionObserver = suggestionObserver,
        suggestionPreferences = mihon.domain.extension.suggestion.ExtensionSuggestionPreferences(Injekt.get()),
    )
    Injekt.addSingleton(extensionScreenModel)
    val extensionController = SourceExtensionTestModeController(extensionScreenModel)
    Injekt.addSingleton(extensionController)
    SourceExtensionTestModeBridge.install(extensionController)
    registerDesktopTracking(
        sourceManager,
        networkHelper.client,
        trackerServiceRegistry,
        DesktopCredentialStore(
            mihon.desktop.platform.DesktopRecoveryProfile.credentialBackend(
                paths.recoveryProfileRoot,
                OsCredentialBackend(),
            ),
        ),
    )
    val extensionRepoService = ExtensionRepoService(Injekt.get<NetworkHelper>(), Injekt.get<Json>())
    Injekt.addSingleton(extensionRepoService)
    Injekt.addSingleton(GetExtensionRepo(extensionRepoRepository))
    Injekt.addSingleton(CreateExtensionRepo(extensionRepoRepository, extensionRepoService))
    Injekt.addSingleton(DeleteExtensionRepo(extensionRepoRepository))
    Injekt.addSingleton(ReplaceExtensionRepo(extensionRepoRepository))
    Injekt.addSingleton(UpdateExtensionRepo(extensionRepoRepository, extensionRepoService))
}

private fun registerDesktopTracking(
    sourceManager: SourceManager,
    client: OkHttpClient,
    trackerServiceRegistry: TrackerServiceRegistry? = null,
    credentialStore: DesktopCredentialStore = DesktopCredentialStore(),
) {
    val trackRepository = Injekt.get<TrackRepository>()
    val chapterRepository = Injekt.get<ChapterRepository>()
    val oauthCallbackBroker = DesktopTrackerOAuthCallbackBroker()
    val enhancedTrackerContexts = mihon.desktop.tracking.DesktopEnhancedTrackerContextProvider().apply {
        attach(sourceManager)
    }
    val trackerRegistry = trackerServiceRegistry ?: DesktopTrackerServiceRegistry.production(
        client = client,
        json = Injekt.get<Json>(),
        credentialStore = credentialStore,
        enhancedContextProvider = enhancedTrackerContexts,
        sourceClient = enhancedTrackerContexts::sourceClient,
    )
    Injekt.addSingleton<TrackerServiceRegistry>(trackerRegistry)
    Injekt.addSingleton(oauthCallbackBroker)
    Injekt.addSingleton(credentialStore)
    Injekt.addSingleton<tachiyomi.domain.track.service.EnhancedTrackerContextProvider>(enhancedTrackerContexts)
    Injekt.addSingleton(enhancedTrackerContexts)
    Injekt.addSingleton<TrackerSessionProvider>(DesktopTrackerSessionProvider(trackerRegistry))
}

// ── Domain layer ──────────────────────────────────────────────────────────────
// All use cases. Only depends on repositories (data layer).
// Can be initialised in unit tests without network/extension/UI layers.

internal fun initDomainLayer(
    handler: DatabaseHandler,
    sourceSessionCookieContracts: mihon.domain.sync.session.SourceSessionCookieContracts =
        if (Platform.isWindows()) {
            mihon.domain.sync.session.SourceSessionCookieContracts.production()
        } else {
            mihon.domain.sync.session.SourceSessionCookieContracts()
        },
    sourceSessionLogoutContracts: mihon.desktop.sync.DesktopSourceLogoutContracts =
        if (Platform.isWindows()) {
            mihon.desktop.sync.DesktopSourceLogoutContracts.production()
        } else {
            mihon.desktop.sync.DesktopSourceLogoutContracts()
        },
) {
    Injekt.addSingleton(sourceSessionCookieContracts)
    Injekt.addSingleton(sourceSessionLogoutContracts)
    val mangaRepository = Injekt.get<MangaRepository>()
    val chapterRepository = Injekt.get<ChapterRepository>()
    val categoryRepository = Injekt.get<CategoryRepository>()
    val historyRepository = Injekt.get<HistoryRepository>()
    val updatesRepository = Injekt.get<UpdatesRepository>()
    val creatorRepository = Injekt.get<CreatorRepository>()
    val sourceMangaSearchService = SourceMangaSearchService()

    Injekt.addSingleton(sourceMangaSearchService)
    Injekt.addSingleton(GetLibraryManga(mangaRepository))
    Injekt.addSingleton(GetDuplicateLibraryManga(mangaRepository))
    Injekt.addSingleton(GetUpcomingManga(mangaRepository))
    Injekt.addSingleton(GetManga(mangaRepository))
    Injekt.addSingleton(GetMangaWithChapters(mangaRepository, chapterRepository))
    Injekt.addSingleton(GetChapter(chapterRepository))
    Injekt.addSingleton(GetBookmarkedChaptersByMangaId(chapterRepository))
    Injekt.addSingleton(GetChaptersByMangaId(chapterRepository))
    Injekt.addSingleton(GetCategories(categoryRepository))
    Injekt.addSingleton(GetExcludedScanlators(handler))
    Injekt.addSingleton(SetExcludedScanlators(handler))
    Injekt.addSingleton(GetAvailableScanlators(chapterRepository))
    Injekt.addSingleton(GetHistory(historyRepository))
    Injekt.addSingleton(
        GetNextChapters(
            Injekt.get<GetChaptersByMangaId>(),
            Injekt.get<GetManga>(),
            historyRepository,
        ),
    )
    Injekt.addSingleton(RemoveHistory(historyRepository))
    Injekt.addSingleton(GetUpdates(updatesRepository))
    Injekt.addSingleton(GetTracksPerManga(Injekt.get<TrackRepository>()))
    Injekt.addSingleton(GetTracks(Injekt.get<TrackRepository>()))
    Injekt.addSingleton(InsertTrack(Injekt.get<TrackRepository>()))
    Injekt.addSingleton(DeleteTrack(Injekt.get<TrackRepository>()))
    Injekt.addSingleton(LinkMangaCreator(creatorRepository))
    val getCreatorDetails = GetCreatorDetails(creatorRepository)
    Injekt.addSingleton(GetCreators(creatorRepository))
    Injekt.addSingleton(getCreatorDetails)
    Injekt.addSingleton(SetCreatorFollow(creatorRepository))

    val networkToLocalManga = NetworkToLocalManga(mangaRepository)
    val updateChapter = UpdateChapter(chapterRepository)
    val updateManga = UpdateManga(mangaRepository)
    val sourceDateExtensionIdentityProvider: (Long) -> SourceDateExtensionIdentity = { sourceId ->
        val manager = Injekt.get<DesktopExtensionManager>()
        SourceDateExtensionIdentity(
            packageName = manager.getExtensionPackage(sourceId) ?: "builtin.source",
            version = manager.getExtensionVersion(sourceId) ?: "builtin",
        )
    }
    val upsertHistory = UpsertHistory(historyRepository)
    Injekt.addSingleton(networkToLocalManga)
    Injekt.addSingleton(updateChapter)
    Injekt.addSingleton(
        SetChapterReadStatus(Injekt.get<GetChaptersByMangaId>(), updateChapter) { chapters ->
            Injekt.get<mihon.desktop.download.DesktopReadDownloadDeletion>().prepareManualRead(chapters)
        },
    )
    Injekt.addSingleton(updateManga)
    Injekt.addSingleton(SetMangaChapterFlags(mangaRepository))
    Injekt.addSingleton(upsertHistory)

    val catalogWriter = mihon.desktop.domain.SourceChapterCatalogWriter(
        chapterRepository,
        Injekt.get<CreatorArchiveRepository>(),
        Injekt.get<DatabaseHandler>(),
        Injekt.get<CreatorArchiveBootstrap>(),
        sourceDateExtensionIdentityProvider,
    )
    Injekt.addSingleton(catalogWriter)
    val saveSourceMangaForDetails = SaveSourceMangaForDetails(
        networkToLocalManga,
        mangaRepository,
        chapterRepository,
        Injekt.get<CreatorArchiveRepository>(),
        sourceDateExtensionIdentityProvider = sourceDateExtensionIdentityProvider,
        initialChapterFlags = { Injekt.get<SetMangaDefaultChapterFlags>().initialFlags() },
        finishPendingDirectory = { manga, phase -> Injekt.get<LibraryUpdateChecker>().finishPhase(manga, phase) },
        downloadPolicy = { manga -> Injekt.get<FilterChaptersForDownload>().snapshot(manga) },
        markDuplicateAsRead = {
            Injekt.get<LibraryPreferences>().markDuplicateReadChapterAsRead().get()
                .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
        },
        disallowNonAsciiFilenames = { Injekt.get<LibraryPreferences>().disallowNonAsciiFilenames().get() },
        directoryCommit = { manga, request -> Injekt.get<LibraryUpdateChecker>().commitDirectory(manga, request) },
        catalogWriter = catalogWriter,
    )
    Injekt.addSingleton(saveSourceMangaForDetails)
    Injekt.addSingleton(GetFavorites(mangaRepository))
    val setMangaCategories = SetMangaCategories(mangaRepository)
    Injekt.addSingleton(setMangaCategories)
    val updateLibraryMembership = UpdateLibraryMembership(mangaRepository)
    Injekt.addSingleton(updateLibraryMembership)
    Injekt.addSingleton(
        DesktopMigrateMangaUseCase(
            saveSourceMangaForDetails = saveSourceMangaForDetails,
            mangaRepository = mangaRepository,
            migrationFiles = { Injekt.get<mihon.desktop.domain.DesktopMigrationFiles>() },
            checkpointAccepted = { receipt ->
                DesktopBatchMigrationController.checkpointAccepts(Injekt.get(), receipt)
            },
        ),
    )
    Injekt.addSingleton(UpdateMangaNotes(mangaRepository))
    Injekt.addSingleton(ReaderModeMemoryCleaner(mangaRepository))
    Injekt.addSingleton(
        LibraryUpdateChecker(
            chapterRepository,
            mangaRepository,
            Injekt.get<CreatorArchiveRepository>(),
            sourceDateExtensionIdentityProvider,
            failureIdentityProvider = { source, sourceId ->
                val manager = Injekt.get<DesktopExtensionManager>()
                val metadata = manager.installedExtensions.value
                    .firstOrNull { it.sources.any { registered -> registered === source } }?.metadataSnapshot
                eu.kanade.tachiyomi.network.SourceFailureIdentity(
                    sourceId,
                    metadata?.pkgName,
                    metadata?.name,
                    metadata?.versionName,
                    metadata?.versionCode,
                )
            },
            renameDirectoryChapter = { phase, change ->
                Injekt.get<mihon.desktop.download.DesktopDownloadProvider>().renameDirectoryChapter(phase, change)
            },
            downloadPolicy = { manga -> Injekt.get<FilterChaptersForDownload>().snapshot(manga) },
            confirmTaskReceipt = { phase -> Injekt.get<DesktopTaskScheduler>().confirmLibraryReceipt(phase) },
            downloadCommitted = { manga, chapters ->
                val manager = Injekt.get<mihon.desktop.download.DesktopDownloadManager>()
                chapters.forEach { chapter ->
                    val existing = manager.queue.value.find { it.chapterId == chapter.id }
                    val downloaded = Injekt.get<mihon.desktop.download.DesktopDownloadProvider>().isChapterDownloaded(
                        manga.source,
                        Injekt.get<mihon.desktop.download.DesktopDownloadIdentityResolver>().resolve(manga, chapter),
                    )
                    check(
                        existing?.let { it.mangaId == manga.id && it.chapterUrl == chapter.url }
                            ?: (
                                downloaded || manager.enqueue(
                                    mihon.desktop.download.DownloadItem(
                                        manga.source,
                                        manga.title,
                                        chapter.name,
                                        chapter.id,
                                        manga.id,
                                        chapter.url,
                                    ),
                                )
                                ),
                    ) { "Committed chapter could not be accepted into the download queue" }
                }
            },
            directoryCommit = { _, request ->
                val manager = Injekt.get<mihon.desktop.download.DesktopDownloadManager>()
                val latestManga = mangaRepository.getMangaById(request.mangaId)
                val stored = chapterRepository.getChapterByMangaId(request.mangaId)
                val plan = tachiyomi.domain.chapter.service.ChapterDirectoryPlan.create(
                    stored,
                    request.source,
                    request.now,
                    request.markDuplicateAsRead,
                    emptySet(),
                )
                val titleChanged = request.mangaMetadata?.title?.let {
                    it != latestManga.title && (!request.metadataOnlyForNonFavorites || !latestManga.favorite)
                } == true
                val guarded = plan.affectedDownloadIds(stored, titleChanged)
                manager.withDirectoryChanges(guarded) {
                    val result = catalogWriter.commitDirectory(latestManga, request.copy(guardedChapterIds = guarded))
                    result.phase?.let { phase ->
                        chapterRepository.finishDirectoryFiles(phase) { p, change ->
                            Injekt.get<mihon.desktop.download.DesktopDownloadProvider>().renameDirectoryChapter(
                                p,
                                change,
                            )
                        }
                    }
                    result.copy(phase = chapterRepository.pendingDirectoryPhase(request.mangaId))
                }
            },
            fileReservation = { ids, operation ->
                Injekt.get<mihon.desktop.download.DesktopDownloadManager>().withDirectoryChanges(ids, operation)
            },
            markDuplicateAsRead = {
                Injekt.get<LibraryPreferences>().markDuplicateReadChapterAsRead().get()
                    .contains(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
            },
            disallowNonAsciiFilenames = { Injekt.get<LibraryPreferences>().disallowNonAsciiFilenames().get() },
            libraryPreferences = { Injekt.get<LibraryPreferences>() },
            fetchInterval = tachiyomi.domain.manga.interactor.FetchInterval(Injekt.get<GetChaptersByMangaId>()),
            hasCustomCover = { Injekt.get<DesktopCustomCoverStore>().customCoverExists(it) },
        ),
    )
    val creatorDiscoverySourcePort = CatalogueCreatorDiscoverySourceAdapter(
        enabledSourcesProvider = { Injekt.get<DesktopSourceManager>().getCatalogueSources() },
        sourceResolver = { Injekt.get<DesktopSourceManager>().get(it) as? CatalogueSource },
        registeredSourceIdProvider = { Injekt.get<DesktopSourceManager>().getRegisteredSourceId(it) },
        sourceMangaSearchService = sourceMangaSearchService,
        titleAttributionPolicy = Injekt.get(),
        registeredSourceEligibilityProvider = {
            val disabled = Injekt.get<DesktopAppPreferences>().disabledSources.get()
            val eligible: (Long) -> Boolean = { it.toString() !in disabled }
            eligible
        },
        languageEligibilityProvider = {
            val languages = Injekt.get<DesktopAppPreferences>().enabledLanguages.get()
            val eligible: (String) -> Boolean = { it in languages }
            eligible
        },
        identitySnapshotProvider = {
            val installed = Injekt.get<DesktopExtensionManager>().installedExtensions.value
            val lookup: tachiyomi.domain.creator.service.CreatorSourceIdentityLookup = { source, registeredId ->
                val metadata = installed.firstOrNull { owner -> owner.sources.any { it === source } }?.metadataSnapshot
                eu.kanade.tachiyomi.network.SourceFailureIdentity(
                    registeredId,
                    metadata?.pkgName,
                    metadata?.name,
                    metadata?.versionName,
                    metadata?.versionCode,
                )
            }
            lookup
        },
    )
    Injekt.addSingleton<CreatorDiscoverySourcePort>(creatorDiscoverySourcePort)
    val creatorDiscoveryService = CreatorDiscoveryService(
        creatorRepository = creatorRepository,
        archiveRepository = Injekt.get<CreatorArchiveRepository>(),
        sourcePort = creatorDiscoverySourcePort,
        schedule = Injekt.get(),
        titleAttributionPolicy = Injekt.get(),
    )
    Injekt.addSingleton(creatorDiscoveryService)
    Injekt.addSingleton(DiscoverCreatorWorks(creatorDiscoveryService, getCreatorDetails))
}

// ── UI / Service layer ────────────────────────────────────────────────────────
// Downloads, backup, JS engine, local source scanner, notifications,
// reader progress tracker, preferences used by UI.
// Depends on: all lower layers.

internal suspend fun initUILayer(
    paths: DesktopPlatformPaths,
    preferenceStore: PreferenceStore,
    networkHelper: DesktopNetworkHelper,
    handler: DatabaseHandler,
    libraryProvider: (suspend () -> List<tachiyomi.domain.library.model.LibraryManga>)? = null,
    updateManga: (suspend (tachiyomi.domain.manga.model.Manga) -> LibraryUpdateChecker.UpdateResult)? = null,
    startDownloadWorker: Boolean = true,
    downloadFileOperations: mihon.desktop.download.DownloadFileOperations =
        mihon.desktop.download.DefaultDownloadFileOperations,
    credentialBackendFactory: (CredentialNamespace) -> mihon.desktop.platform.CredentialBackend =
        { namespace ->
            mihon.desktop.platform.DesktopRecoveryProfile.credentialBackend(
                paths.recoveryProfileRoot,
                OsCredentialBackend(namespace = namespace),
            )
        },
    profileDirectoryOpener: (File) -> Boolean = mihon.desktop.ui.settings.DesktopDirectoryOpener::open,
    nativeSharePort: DesktopNativeSharePort = defaultDesktopNativeSharePort(),
    trackerConnectivity: mihon.desktop.tracking.DesktopNetworkConnectivity =
        mihon.desktop.tracking.JvmDesktopNetworkConnectivity,
    taskStoreFactory: ((java.nio.file.Path) -> FileTaskCheckpointStore)? = null,
    deviceConditionsOverride: mihon.desktop.platform.DesktopDeviceConditions? = null,
    syncRepositoryScope: mihon.data.sync.auth.SyncRepositoryScope = mihon.data.sync.auth.SyncRepositoryScope.Default,
) {
    Injekt.addSingleton<mihon.desktop.platform.DesktopDeviceConditions>(
        deviceConditionsOverride ?: mihon.desktop.platform.createDesktopDeviceConditions(),
    )
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val extensionRuntime = Injekt.get<DesktopExtensionManager>()
    val profileInjekt = Injekt
    val sourceBrowserController = mihon.desktop.platform.browser.DesktopSourceBrowserController(
        paths,
        networkHelper,
        registeredSources = { Injekt.get<SourceManager>().getOnlineSources() },
        registeredSourceId = { Injekt.get<SourceManager>().getRegisteredSourceId(it) },
        creativeComicRegistration = extensionRuntime::creativeComicSessionRevision,
        creativeComicSecureStore = { profileInjekt.get<mihon.domain.sync.security.SyncSecureStore>() },
        creativeComicClearRuntime = { profileInjekt.get<CreativeComicSessionRuntime>() },
    )
    val feedbackRuntime = mihon.desktop.feedback.DesktopFeedbackRuntime(
        mihon.desktop.feedback.createDesktopDiagnosticStore(paths, preferenceStore, applicationScope),
    )
    var initializedDownloadManager: mihon.desktop.download.DesktopDownloadManager? = null
    try {
        Injekt.addSingleton(sourceBrowserController)
        val sourceBrowserEntry = mihon.desktop.network.DesktopSourceBrowserEntryRuntime(
            sourceBrowserController,
            Injekt.get<SourceManager>(),
            networkHelper,
            creativeComicRegistration = extensionRuntime::creativeComicSessionRevision,
        )
        Injekt.addSingleton(sourceBrowserEntry)
        Injekt.addSingleton<mihon.desktop.ui.browse.SourceBrowserEntryPort>(sourceBrowserEntry)
        Injekt.addSingleton(feedbackRuntime)
        DiagnosticEvents.install(feedbackRuntime.store)
        val passphraseVerifier = DesktopPassphraseVerifier(
            DesktopCredentialStore(credentialBackendFactory(CredentialNamespace.APP_LOCK_V1)),
        )
        val appLock = DesktopAppLock(
            Injekt.get(),
            passphraseVerifier,
            profileDirectory = paths.configDir,
            openProfileDirectory = profileDirectoryOpener,
        )
        Injekt.addSingleton(passphraseVerifier)
        Injekt.addSingleton(appLock)
        val windowPrivacy = DesktopWindowPrivacy()
        Injekt.addSingleton(windowPrivacy)
        Injekt.addSingleton(DesktopWindowPrivacyController(Injekt.get(), Injekt.get(), windowPrivacy))
        Injekt.addSingleton<DesktopNativeSharePort>(nativeSharePort)
        Injekt.addSingleton(DesktopShareService(nativeSharePort = nativeSharePort))
        Injekt.addSingleton<DependencyNoticeProvider>(ClasspathDependencyNoticeProvider())
        val releaseService = ReleaseServiceImpl(networkHelper.client, Injekt.get<Json>(), Injekt.get<PlatformInfo>())
        Injekt.addSingleton<ReleaseService>(releaseService)
        val releaseChecker = GetApplicationRelease(releaseService, preferenceStore)
        val updateDownloader = DesktopUpdateDownloader(
            networkHelper.client,
            paths.networkCacheDir.toPath().resolve("update"),
            maxBytes = 512L * 1024 * 1024,
            maxRedirects = 3,
        )
        val installerTrust = InstallerTrust(
            windowsPublisher = BuildInfo.INSTALLER_WINDOWS_PUBLISHER.takeIf(String::isNotBlank),
            macTeamId = BuildInfo.INSTALLER_MAC_TEAM_ID.takeIf(String::isNotBlank),
        )
        val updateInstaller = DesktopUpdateInstaller(
            Injekt.get<PlatformInfo>().releaseTarget(isFoss = false),
            installerTrust,
        )
        Injekt.addSingleton(releaseChecker)
        Injekt.addSingleton(updateDownloader)
        Injekt.addSingleton(installerTrust)
        Injekt.addSingleton(updateInstaller)
        val updateController = DesktopUpdateController(releaseChecker, updateDownloader, updateInstaller)
        Injekt.addSingleton(updateController)
        val updatePreferences = ApplicationUpdatePreferences(preferenceStore)
        Injekt.addSingleton(updatePreferences)
        val updateScreenModel = DesktopUpdateScreenModel(
            updateController,
            applicationScope,
            preferences = updatePreferences,
            notifyUpdate = { release ->
                Injekt.get<DesktopNotificationService>().postWhenObserved(
                    DesktopNotification(
                        title = MR.strings.fork_update_available_title.localized(),
                        message = MR.strings.fork_update_available_message.localized(
                            java.util.Locale.getDefault(),
                            release.version,
                        ),
                    ),
                )
            },
        )
        Injekt.addSingleton(updateScreenModel)
        val mangaRepository = Injekt.get<MangaRepository>()
        val chapterRepository = Injekt.get<ChapterRepository>()
        val categoryRepository = Injekt.get<CategoryRepository>()
        val historyRepository = Injekt.get<HistoryRepository>()
        val appPreferences = Injekt.get<DesktopAppPreferences>()
        Injekt.addSingleton<DesktopFilePicker>(SwingDesktopFilePicker())
        Injekt.addSingleton<DesktopDirectoryOpenPort>(
            DesktopDirectoryOpenPort(mihon.desktop.ui.settings.DesktopDirectoryOpener::openResult),
        )
        Injekt.addSingleton(
            BackupRestoreScreenModelFactory(
                mangaRepository = mangaRepository,
                chapterRepository = chapterRepository,
                categoryRepository = categoryRepository,
                historyRepository = historyRepository,
                getExcludedScanlators = Injekt.get(),
                setExcludedScanlators = Injekt.get(),
                trackRepository = Injekt.get(),
                preferenceStore = preferenceStore,
                extensionRepoRepository = Injekt.get(),
                authorArchiveBackupContributor = Injekt.get(),
                backupRestoreSync = Injekt.get(),
            ),
        )

        val database = (handler as JvmDatabaseHandler).db
        val libraryPreferences = LibraryPreferences(preferenceStore)
        Injekt.addSingleton(
            SetMangaDefaultChapterFlags(libraryPreferences, Injekt.get(), Injekt.get()),
        )
        Injekt.addSingleton(libraryPreferences)
        val libraryPreferenceMigration = LibraryPreferenceMigration(
            preferenceStore,
            libraryPreferences,
            legacyUpdatePreferences = {
                val app = Injekt.get<DesktopAppPreferences>()
                Triple(app.updateCategoryIncludes, app.updateCategoryExcludes, app.libraryUpdateInterval)
            },
            legacyColumns = { Injekt.get<DesktopAppPreferences>().libraryGridColumns },
        )
        // The valid category identifiers are only needed when a migration is actually
        // pending, so the database query stays off the startup path.
        if (!libraryPreferenceMigration.isComplete()) {
            libraryPreferenceMigration.migrate(categoryRepository.getAll().map { it.id }.toSet() + 0L)
        }
        mihon.desktop.startup.DesktopStartupTrace.mark("di-ui:migration")
        Injekt.addSingleton(libraryPreferenceMigration)
        val downloadPreferences = DesktopDownloadPreferences(preferenceStore)
        val downloadDirectoryPreference = downloadPreferences.downloadDirectory(paths.downloadsDir)
        val downloadDirectoryState = downloadDirectoryPreference.state()
        val downloadDirectoryController = DesktopDownloadDirectoryController(
            preference = downloadDirectoryPreference,
            startupState = downloadDirectoryState,
        )
        val downloadManager = registerDesktopDownload(
            directoryState = downloadDirectoryState,
            directoryController = downloadDirectoryController,
            downloadPreferences = downloadPreferences,
            database = database,
            libraryPreferences = libraryPreferences,
            startWorker = false,
            fileOperations = downloadFileOperations,
        )
        initializedDownloadManager = downloadManager
        mihon.desktop.startup.DesktopStartupTrace.mark("di-ui:download")
        val readingProgress = RecordReadingProgress(SqlDelightReadingProgressRepository(database))
        Injekt.addSingleton<mihon.domain.download.DownloadRepository>(downloadManager)
        Injekt.addSingleton(mihon.domain.download.EnqueueDownload(downloadManager))
        Injekt.addSingleton(mihon.domain.download.IsChapterDownloaded(downloadManager))
        Injekt.addSingleton(mihon.domain.download.ObserveDownloadQueue(downloadManager))
        Injekt.addSingleton(mihon.domain.download.CancelDownload(downloadManager))
        Injekt.addSingleton(mihon.domain.download.RetryDownload(downloadManager))
        Injekt.addSingleton(mihon.domain.download.TransitionDownload(downloadManager))
        Injekt.addSingleton(mihon.domain.download.RecoverDownloads(downloadManager))
        Injekt.addSingleton(readingProgress)
        val sharedDownloadPreferences = DownloadPreferences(preferenceStore)
        if (
            preferenceStore.getBoolean("auto_download_new_chapters", false).get() &&
            !sharedDownloadPreferences.downloadNewChapters().get()
        ) {
            sharedDownloadPreferences.downloadNewChapters().set(true)
        }
        val filterChaptersForDownload = FilterChaptersForDownload(
            Injekt.get(),
            sharedDownloadPreferences,
            Injekt.get(),
        )
        Injekt.addSingleton(sharedDownloadPreferences)
        val readDownloadDeletion = mihon.desktop.download.DesktopReadDownloadDeletion(
            sharedDownloadPreferences,
            mangaRepository,
            chapterRepository,
            Injekt.get(),
            downloadManager,
            Injekt.get(),
            Injekt.get(),
        )
        Injekt.addSingleton(readDownloadDeletion)
        Injekt.addSingleton(filterChaptersForDownload)
        val notificationService = registerDesktopLibrary(
            paths,
            preferenceStore,
            categoryRepository,
            appPreferences,
            filterChaptersForDownload,
            Injekt.get(),
            libraryProvider,
            updateManga,
            trackerConnectivity,
            applicationScope,
            taskStoreFactory,
        )
        Injekt.addSingleton(
            mihon.desktop.domain.DesktopMigrationFiles(
                paths.configDir,
                Injekt.get(),
                downloadManager,
                Injekt.get<DesktopCustomCoverStore>(),
                Injekt.get(),
                Injekt.get<GetChaptersByMangaId>(),
            ),
        )
        mihon.desktop.startup.DesktopStartupTrace.mark("di-ui:library")
        // The prepared file list is restored before any producer starts. The scan
        // touches the file system, so it runs together with the download worker
        // after the window exists instead of blocking the dependency graph.
        val recoverPreparedFiles = DesktopPreparedFilesRecovery {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                Injekt.get<DesktopMigrateMangaUseCase>().recoverPendingFiles()
            }
        }
        Injekt.addSingleton(recoverPreparedFiles)
        if (startDownloadWorker) {
            recoverPreparedFiles.recover()
            downloadManager.start()
        }
        lateinit var trackSync: ReadingProgressTrackSync
        val trackerSyncScheduler =
            DesktopTrackerSyncScheduler(Injekt.get<DesktopTaskScheduler>(), connectivity = trackerConnectivity) {
                trackSync
            }
        trackSync = SyncReadingProgressWithTrack(
            repository = Injekt.get<TrackRepository>(),
            registry = Injekt.get<TrackerServiceRegistry>(),
            retryScheduler = trackerSyncScheduler,
        )
        Injekt.addSingleton<ReadingProgressTrackSync>(trackSync)
        Injekt.addSingleton(trackerSyncScheduler)

        val libraryScreenModel = mihon.desktop.library.LibraryScreenModelFactory.create()
        mihon.desktop.startup.DesktopStartupTrace.mark("di-ui:screen-model")
        val libraryTestController = mihon.desktop.test.http.LibraryMangaTestModeController(
            libraryScreenModel,
            deviceConditions = Injekt.get(),
        )
        Injekt.addSingleton(libraryScreenModel)
        Injekt.addSingleton(libraryTestController)
        mihon.desktop.test.http.LibraryMangaTestModeBridge.install(libraryTestController)

        lateinit var batchMigrationController: DesktopBatchMigrationController
        batchMigrationController = DesktopBatchMigrationController(
            scheduler = Injekt.get(),
            executeMigration = { mangaId, target, options ->
                val useCase = Injekt.get<DesktopMigrateMangaUseCase>()
                val owner = requireNotNull(options.checkpointOwner)
                val migrationOptions = MigrationOptions(
                    options.copyChapters,
                    options.copyCategories,
                    options.copyNotes,
                    options.copyCustomCover,
                    options.removeDownloads,
                )
                val accepted = options.accepted ?: run {
                    val sourceManga = Injekt.get<GetManga>().await(mangaId) ?: error("Source manga no longer exists")
                    val capture = useCase.accept(
                        sourceManga,
                        migrationOptions,
                        options.replace,
                        checkpointOwner = owner,
                    )
                    try {
                        batchMigrationController.attachAccepted(owner, mangaId, capture)
                    } catch (error: Throwable) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            useCase.cancelAccepted(capture)
                        }
                        throw error
                    }
                    capture
                }
                if (useCase.recoverAccepted(accepted, deferAcknowledgement = true) == null) {
                    val targetSource = Injekt.get<SourceManager>().get(target.sourceId) as? CatalogueSource
                        ?: error("Target source is not installed")
                    val targetManga = SManga.create().apply {
                        url = target.url
                        title = target.title
                        thumbnail_url = target.thumbnailUrl
                        author = target.author
                        artist = target.artist
                        description = target.description
                        genre = target.genre?.joinToString(", ")
                        status = target.status
                    }
                    val targetChapters = try {
                        guardSourceOperation(SourceOperationPhase.CHAPTERS) { targetSource.getChapterList(targetManga) }
                    } catch (error: SourceCompatibilityException) {
                        error.rethrowSourceControlFailure()
                        throw java.io.IOException(desktopSourceErrorMessage(error.toSourceAppError()), error)
                    }
                    useCase.await(
                        accepted.source,
                        targetManga,
                        target.sourceId,
                        targetChapters,
                        migrationOptions,
                        options.replace,
                        accepted,
                        deferAcknowledgement = true,
                    )
                }
            },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            onCommittedCheckpoint = { mangaId, options ->
                val accepted = requireNotNull(options.accepted)
                Injekt.get<DesktopMigrateMangaUseCase>().acknowledge(mangaId, accepted.operationId)
            },
            onInterruptedMigration = { mangaId, options ->
                val accepted = options.accepted
                val repository = Injekt.get<MangaRepository>()
                val receipt = repository.migrationReceipt(mangaId)
                if (accepted != null && receipt?.committed == true &&
                    receipt.request.operationId == accepted.operationId
                ) {
                    val useCase = Injekt.get<DesktopMigrateMangaUseCase>()
                    useCase.recoverAccepted(accepted, deferAcknowledgement = true)
                    batchMigrationController.recordCommittedReceipt(
                        requireNotNull(repository.migrationReceipt(mangaId)),
                    )
                    useCase.acknowledge(mangaId, accepted.operationId)
                } else if (accepted != null &&
                    (receipt == null || receipt.request.operationId == accepted.operationId)
                ) {
                    Injekt.get<DesktopMigrateMangaUseCase>().cancelAccepted(accepted)
                    batchMigrationController.clearAccepted(
                        requireNotNull(accepted.checkpointOwner),
                        mangaId,
                        accepted.operationId,
                    )
                }
            },
        )
        Injekt.addSingleton(batchMigrationController)
        MigrationBatchTestBridge.controller = batchMigrationController

        // The JavaScript sandbox initialises a Rhino interpreter, its standard library
        // and a polyfill script. Nothing on the start-up path uses it, so it is
        // registered lazily and the cost is only paid when a script is evaluated.
        Injekt.addSingletonFactory { DesktopJsEngine() }
        Injekt.addSingleton(
            LocalSourceScanService(
                prefs = appPreferences,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ),
        )
        val readerProgressTracker = ReaderProgressTracker(
            recordReadingProgress = readingProgress,
            appPreferences = appPreferences,
            downloadPreferences = downloadPreferences,
            downloadManager = downloadManager,
            trackSync = trackSync,
            readDownloadDeletion = readDownloadDeletion,
            extensionPackageForSource = Injekt.get<DesktopExtensionManager>()::getExtensionPackage,
        )
        Injekt.addSingleton(readerProgressTracker)
        val pairingRepository = tachiyomi.data.chapter.ChapterPairingRepositoryImpl(handler)
        val pairingCoordinator = mihon.desktop.reader.DesktopChapterPairingCoordinator(pairingRepository)
        Injekt.addSingleton<mihon.domain.reader.ChapterPairingRepository>(pairingRepository)
        Injekt.addSingleton(pairingCoordinator)
        Injekt.addSingleton(
            DesktopReaderRuntimeFactory(
                prefs = Injekt.get(),
                downloadProvider = Injekt.get(),
                sourceManager = Injekt.get(),
                networkHelper = Injekt.get(),
                progressTracker = readerProgressTracker,
                mangaRepository = mangaRepository,
                encodedCacheDirectory = paths.networkCacheDir.resolve("reader-encoded"),
                chapterRepository = chapterRepository,
                pairingCoordinator = pairingCoordinator,
                catalogPreparation = mihon.desktop.reader.DesktopReaderCatalogPreparation(
                    mangaRepository,
                    Injekt.get(),
                    Injekt.get(),
                ),
                readerIoProbe = mihon.desktop.test.http.ReaderIoTestModeBridge,
                readerIoGate = mihon.desktop.test.http.ReaderIoTestModeBridge,
                disallowNonAsciiFilenames = {
                    Injekt.get<LibraryPreferences>().disallowNonAsciiFilenames().get()
                },
                partialDownloadSnapshotLookup = downloadManager,
                partialPageReadLeaseSource = downloadManager.partialPageReadLeaseSource,
                partialDownloadIoProbe = mihon.desktop.test.http.ReaderIoTestModeBridge,
            ),
        )

        val syncSecureStore = mihon.desktop.sync.DesktopSyncSecureStore(
            File(paths.configDir, "sync-secrets"),
            credentialBackendFactory(CredentialNamespace.SYNC_V1),
        )
        Injekt.addSingleton<mihon.domain.sync.security.SyncSecureStore>(syncSecureStore)
        val creativeComicGate = Injekt.get<CreativeComicRequestGate>()
        val extensionManager = Injekt.get<DesktopExtensionManager>()
        val creativeComicRuntime = CreativeComicSessionRuntime(
            syncSecureStore,
            creativeComicGate,
            extensionManager,
            cookiesReady = {
                networkHelper.cookieJar.status.value == eu.kanade.tachiyomi.network.CookieApplyStatus.Ready
            },
        )
        Injekt.addSingleton(creativeComicRuntime)
        networkHelper.sourceSessionApplier.bindMaterialParticipant(
            CreativeComicMaterialSettlement.PARTICIPANT_ID,
            creativeComicRuntime::finishReturn,
        )
        val syncDiagnosticEnvironment = mihon.data.sync.runtime.SyncDiagnosticEnvironment(
            platform = "DESKTOP",
            appVersion = mihon.desktop.APP_VERSION,
            sourceRevision = BuildInfo.GIT_HASH,
            releaseIdentity = "mihon.desktop",
            build = mihon.desktop.AppVersion.BUILD.toString(),
            releaseBuild = !BuildInfo.IS_NON_RELEASE_BUILD,
        )
        val authSessionStore = mihon.data.sync.session.AuthSessionStore(handler)
        Injekt.addSingleton(authSessionStore)
        val creativeComicAccess = if (com.sun.jna.Platform.isWindows()) {
            mihon.data.sync.session.CreativeComicAccessSessionPort(
                registration = {
                    extensionManager.getSource(CreativeComicBrowserStorage.SOURCE_ID)
                        ?.let(creativeComicRuntime::accessAuthority)
                },
                client = { networkHelper.clientForSource(CreativeComicBrowserStorage.SOURCE_ID) },
                changes = creativeComicRuntime.localChanges,
                clock = System::currentTimeMillis,
                processEpoch = java.util.UUID.randomUUID().toString(),
            )
        } else {
            null
        }
        val desktopSourceSessionAdapter = mihon.desktop.sync.DesktopSourceSessionPlatformAdapter(
            cookieJar = networkHelper.cookieJar,
            sourceProvider = { Injekt.get<SourceManager>().getOnlineSources() },
            trustResolver = Injekt.get<DesktopExtensionManager>()::sourceSessionTrust,
            contracts = Injekt.get(),
            registrationRevision = Injekt.get<DesktopExtensionManager>()::sourceSessionCatalogRevision,
            logoutContracts = Injekt.get(),
            tokenSecureStore = syncSecureStore.takeIf { com.sun.jna.Platform.isWindows() },
            tokenClientProvider = {
                networkHelper.clientForSource(mihon.domain.sync.session.ZaimanhuaAccessTokenContract.SOURCE_ID)
            },
            creativeComic = creativeComicAccess,
            copyMangaWebsite = mihon.data.sync.session.CopyMangaWebsiteSessionHttp {
                networkHelper.clientForSource(mihon.domain.sync.session.CopyMangaWebsiteSession.source.sourceId)
            }.takeIf { com.sun.jna.Platform.isWindows() },
        )
        Injekt.addSingleton<mihon.data.sync.session.SourceSessionPlatformAdapter>(desktopSourceSessionAdapter)
        applicationScope.launch {
            extensionRuntime.installedExtensions.collect {
                desktopSourceSessionAdapter.recoverLocalTokenJournal()
                creativeComicRuntime.recoverAccessPublication()
            }
        }
        val authSessionExchangePort = mihon.data.sync.session.AuthSourceSessionExchangePort(
            store = authSessionStore,
            platformAdapter = desktopSourceSessionAdapter,
        )
        Injekt.addSingleton(authSessionExchangePort)
        val syncRuntime = mihon.data.sync.runtime.SyncRuntime(
            handler = handler,
            bootstrap = Injekt.get(),
            creatorIndexWriter = Injekt.get(),
            creatorRepository = Injekt.get(),
            extractCreators = Injekt.get(),
            sourceAvailable = { Injekt.get<SourceManager>().get(it) != null },
            secureStore = syncSecureStore,
            preferenceStore = preferenceStore,
            productionClient = networkHelper.client,
            persistentObjectCacheDirectory = paths.networkCacheDir.resolve("mihon-sync-objects").toOkioPath(),
            failureLogDirectory = paths.logsDir.resolve("sync-failures").toOkioPath(),
            repositoryScope = syncRepositoryScope,
            diagnosticDirectory = paths.networkCacheDir.resolve("sync-diagnostics").toOkioPath(),
            diagnosticEnvironment = syncDiagnosticEnvironment,
            diagnosticJournal = mihon.data.sync.runtime.SyncDiagnosticJournal(
                paths.logsDir.resolve("sync-diagnostics-journal").toOkioPath(),
                syncDiagnosticEnvironment,
            ),
            sourceSessionExchange = authSessionExchangePort,
        )
        paths.recoveryProfileRoot?.let(mihon.desktop.platform.DesktopRecoveryProfile::originalLabel)?.let {
            syncRuntime.markExternalUnverifiedRecoveryOrigin(it)
        }
        Injekt.addSingleton(syncRuntime)
        val syncScheduler = mihon.desktop.sync.DesktopSyncScheduler(
            syncRuntime.coordinator,
            syncRuntime.preferences,
            applicationScope,
            onStopped = syncRuntime::stopPanel,
            resumeIfNeeded = syncRuntime::resumeIfNeeded,
            scheduledRecoveryDelayMillis = syncRuntime::scheduledRecoveryDelayMillis,
            onRecoveryFailure = { failure ->
                syncRuntime.diagnosticJournal?.record(
                    mihon.data.sync.runtime.SyncJournalEventKind.EXCEPTION,
                    mihon.data.sync.runtime.SyncJournalStage.RECOVERY,
                    failure = failure,
                )
            },
            observeLocalSourceChanges = syncRuntime::observeLocalSourceChanges,
            sourceSessionWake = syncRuntime.sourceSessionWake,
        )
        Injekt.addSingleton(syncScheduler)
        val autoBackupScheduler = registerDesktopBackup(
            appPreferences,
            mangaRepository,
            chapterRepository,
            categoryRepository,
            historyRepository,
        )
        val runtime = mihon.desktop.DesktopAppRuntime.create(
            libraryUpdateScheduler = Injekt.get<LibraryUpdateScheduler>(),
            localSourceScanService = Injekt.get<LocalSourceScanService>(),
            autoBackupScheduler = autoBackupScheduler,
            readerModeMemoryCleaner = Injekt.get<ReaderModeMemoryCleaner>(),
            trackerSyncScheduler = trackerSyncScheduler,
            batchMigrationController = batchMigrationController,
            creatorLibraryIndexService = mihon.desktop.CreatorLibraryIndexRuntimeService(
                Injekt.get(),
                applicationScope,
            ),
            creatorDiscoveryScheduler = Injekt.get<mihon.desktop.domain.CreatorDiscoveryScheduler>(),
            creatorDiscoveryOutboxService = Injekt.get<mihon.desktop.domain.CreatorDiscoveryOutboxService>(),
            syncService = syncScheduler,
            chapterPairingService = pairingCoordinator,
            readerService = Injekt.get<DesktopReaderRuntimeFactory>(),
            appLock = appLock,
            scope = applicationScope,
            updateScreenModel = updateScreenModel,
        )
        runtime.attachCloseable(nativeSharePort)
        runtime.attachCloseable(
            AutoCloseable {
                // Normal close runs on the IO dispatcher. Stop sync callers before draining
                // rotations, and leave the shared network client open until they are saved.
                kotlinx.coroutines.runBlocking {
                    try {
                        syncRuntime.stopPanel()
                        syncRuntime.coordinator.cancelAndJoin()
                    } finally {
                        syncRuntime.finishCredentialRotation()
                    }
                }
            },
        )
        runtime.attachCloseable(
            AutoCloseable { kotlinx.coroutines.runBlocking { sourceBrowserController.closeAndJoin() } },
        )
        runtime.attachCloseable(networkHelper)
        runtime.attachCloseable(
            AutoCloseable {
                feedbackRuntime.memory.snapshot = null
                DiagnosticEvents.uninstall(feedbackRuntime.store)
            },
        )
        Injekt.addSingleton(runtime)
    } catch (failure: Throwable) {
        DiagnosticEvents.uninstall(feedbackRuntime.store)
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            try {
                sourceBrowserController.closeAndJoin()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            applicationScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            applicationScope.coroutineContext[kotlinx.coroutines.Job]?.join()
            try {
                initializedDownloadManager?.stopAndJoin()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            try {
                nativeSharePort.close()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
        }
        throw failure
    }
}

private suspend fun registerDesktopLibrary(
    paths: DesktopPlatformPaths,
    preferenceStore: PreferenceStore,
    categoryRepository: CategoryRepository,
    appPreferences: DesktopAppPreferences,
    filterChaptersForDownload: FilterChaptersForDownload,
    enqueueDownload: mihon.domain.download.EnqueueDownload,
    libraryProvider: (suspend () -> List<tachiyomi.domain.library.model.LibraryManga>)? = null,
    updateManga: (suspend (tachiyomi.domain.manga.model.Manga) -> LibraryUpdateChecker.UpdateResult)? = null,
    connectivity: mihon.desktop.tracking.DesktopNetworkConnectivity =
        mihon.desktop.tracking.JvmDesktopNetworkConnectivity,
    applicationScope: CoroutineScope,
    taskStoreFactory: ((java.nio.file.Path) -> FileTaskCheckpointStore)? = null,
): DesktopNotificationService {
    Injekt.addSingleton(paths)
    Injekt.addSingleton(DesktopCustomCoverStore(paths.coversDir))
    val notificationService = DesktopNotificationService()
    Injekt.addSingleton(notificationService)
    val taskFile = paths.configDir.toPath().resolve("background-tasks.json")
    val taskScheduler = DesktopTaskScheduler(taskStoreFactory?.invoke(taskFile) ?: FileTaskCheckpointStore(taskFile))
    val taskNotifier = DesktopSystemNotifier(system = { false }, fallback = notificationService)
    Injekt.addSingleton(taskScheduler)
    Injekt.addSingleton(taskNotifier)
    val creatorDiscoveryScheduler = mihon.desktop.domain.CreatorDiscoveryScheduler(
        taskScheduler = taskScheduler,
        taskNotifier = taskNotifier,
        discoverDue = { Injekt.get<CreatorDiscoveryService>().discoverDueWatches() },
        discoverCreator = { creatorId -> Injekt.get<CreatorDiscoveryService>().discoverCreator(creatorId) },
        hasDueWork = {
            Injekt.get<CreatorArchiveRepository>()
                .getDueWatchSources(System.currentTimeMillis(), 1)
                .isNotEmpty()
        },
        connectivity = connectivity,
    )
    Injekt.addSingleton(creatorDiscoveryScheduler)
    val creatorDiscoveryOutboxService = mihon.desktop.domain.CreatorDiscoveryOutboxService(
        worker = tachiyomi.domain.creator.service.CreatorDiscoveryOutboxWorker(
            store = tachiyomi.domain.creator.service.RepositoryCreatorDiscoveryOutboxStore(Injekt.get()),
            deliveryPort = mihon.desktop.domain.desktopCreatorDiscoveryNotificationPort(taskNotifier),
        ),
        scope = applicationScope,
    )
    Injekt.addSingleton(creatorDiscoveryOutboxService)
    val libraryPreferences = Injekt.get<LibraryPreferences>()
    Injekt.addSingleton(SetDisplayMode(libraryPreferences))
    Injekt.addSingleton(SetSortModeForCategory(libraryPreferences, categoryRepository))
    Injekt.addSingleton(CreateCategoryWithName(categoryRepository, libraryPreferences))
    Injekt.addSingleton(RenameCategory(categoryRepository))
    val categoryPreferenceOperations = kotlinx.coroutines.sync.Mutex()
    val deleteCategory =
        DeleteCategory(categoryRepository, libraryPreferences, Injekt.get(), categoryPreferenceOperations)
    Injekt.addSingleton(deleteCategory)
    val libraryCategoryPolicy = mihon.desktop.settings.DesktopLibraryCategoryPolicy(
        preferenceStore,
        libraryPreferences,
        Injekt.get<GetCategories>(),
        deleteCategory,
        categoryPreferenceOperations,
        applicationScope,
        migration = Injekt.get<LibraryPreferenceMigration>(),
    )
    libraryCategoryPolicy.recover()
    Injekt.addSingleton(libraryCategoryPolicy)
    val resetCategoryFlags = tachiyomi.domain.category.interactor.ResetCategoryFlags(
        libraryPreferences,
        categoryRepository,
    )
    Injekt.addSingleton(resetCategoryFlags)
    val categorySortSettings = mihon.desktop.settings.DesktopCategorySortSettings(
        preferenceStore,
        libraryPreferences,
        categoryRepository,
        resetCategoryFlags,
        categoryPreferenceOperations,
    )
    categorySortSettings.recover()
    Injekt.addSingleton(categorySortSettings)
    Injekt.addSingleton(ReorderCategory(categoryRepository))
    Injekt.addSingleton(
        LibraryUpdateScheduler(
            appPreferences = appPreferences,
            updateChecker = Injekt.get<LibraryUpdateChecker>(),
            categoryPolicy = libraryCategoryPolicy,
            libraryPreferences = libraryPreferences,
            getLibraryManga = Injekt.get<GetLibraryManga>(),
            getManga = Injekt.get<GetManga>(),
            sourceManager = Injekt.get<SourceManager>(),
            creatorDiscoveryScheduler = creatorDiscoveryScheduler,
            taskScheduler = taskScheduler,
            taskNotifier = taskNotifier,
            libraryProvider = libraryProvider,
            updateManga = updateManga,
            deviceConditions = Injekt.get(),
        ),
    )
    Injekt.addSingleton(UpdatesPreferences(preferenceStore))
    return notificationService
}

private fun registerDesktopDownload(
    directoryState: mihon.desktop.platform.DesktopDownloadDirectoryState,
    directoryController: DesktopDownloadDirectoryController,
    downloadPreferences: DesktopDownloadPreferences,
    database: tachiyomi.data.Database,
    libraryPreferences: LibraryPreferences,
    startWorker: Boolean = true,
    fileOperations: mihon.desktop.download.DownloadFileOperations =
        mihon.desktop.download.DefaultDownloadFileOperations,
): mihon.desktop.download.DesktopDownloadManager {
    val downloadProvider = mihon.desktop.download.DesktopDownloadProvider(directoryState.activeDirectory)
    val downloadIdentityResolver = mihon.desktop.download.DesktopDownloadIdentityResolver(
        sourceManager = Injekt.get(),
        chapterRepository = Injekt.get(),
        libraryPreferences = libraryPreferences,
    )
    val downloadManager = mihon.desktop.download.DesktopDownloadManager(
        provider = downloadProvider,
        downloadPreferences = downloadPreferences,
        store = PersistentDownloadStore(database),
        fileOperations = fileOperations,
        downloadIdentityResolver = downloadIdentityResolver::resolve,
        ioProbe = mihon.desktop.test.http.ReaderIoTestModeBridge,
        chapterRepository = Injekt.get(),
    )
    if (startWorker) downloadManager.start()
    Injekt.addSingleton(directoryState)
    Injekt.addSingleton(directoryController)
    Injekt.addSingleton(downloadPreferences)
    Injekt.addSingleton(downloadProvider)
    Injekt.addSingleton(downloadIdentityResolver)
    Injekt.addSingleton(downloadManager)
    return downloadManager
}

private fun registerDesktopBackup(
    appPreferences: DesktopAppPreferences,
    mangaRepository: MangaRepository,
    chapterRepository: ChapterRepository,
    categoryRepository: CategoryRepository,
    historyRepository: HistoryRepository,
): mihon.desktop.backup.AutoBackupScheduler {
    val scheduler = mihon.desktop.backup.AutoBackupScheduler(
        appPreferences = appPreferences,
        mangaRepository = mangaRepository,
        chapterRepository = chapterRepository,
        categoryRepository = categoryRepository,
        historyRepository = historyRepository,
        excludedScanlatorsForManga = { mangaId ->
            Injekt.get<GetExcludedScanlators>().await(mangaId).toList()
        },
        authorArchiveBackupContributor = Injekt.get(),
    )
    Injekt.addSingleton(scheduler)
    return scheduler
}

/**
 * Restores the finite prepared file list of the migration feature.
 *
 * The scan reads the download directory, so it is started together with the download
 * worker once the window exists instead of blocking the dependency graph.
 */
internal class DesktopPreparedFilesRecovery(
    private val action: suspend () -> Unit,
) {
    suspend fun recover() = action()
}

/**
 * Initializes the SQLDelight database backed by a JDBC SQLite file.
 *
 * For a fresh install, creates the schema from scratch (does NOT run Android
 * legacy migrations). For an existing database, migrates incrementally.
 * Migration failures are fatal and preserve the original database for diagnosis/recovery.
 */
internal fun createDriver(
    dbFile: File,
    schemaCreator: (SqlDriver) -> Unit = { tachiyomi.data.Database.Schema.create(it) },
): SqlDriver {
    val schema = tachiyomi.data.Database.Schema
    val isNew = !dbFile.exists() || dbFile.length() == 0L
    val sqliteProperties = Properties().apply { setProperty("foreign_keys", "true") }
    val driver = JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}", sqliteProperties)
    mihon.desktop.startup.DesktopStartupTrace.mark("di-data:driver")
    try {
        driver.execute(null, "PRAGMA foreign_keys = ON", 0, null)
        check(driver.foreignKeysEnabled()) { "SQLite foreign key enforcement could not be enabled" }
        // NOTE: `PRAGMA journal_mode = WAL` and `PRAGMA synchronous = NORMAL` were tried
        // here to keep the startup reads of the library grid off the rollback journal.
        // They change when the library state publishes a new revision, which in turn
        // invalidates the captured "clear the selection after an accepted enqueue"
        // callback, so the selection was no longer cleared after a successful download.
        // The rollback journal stays until a faster write path is available.
        if (isNew) {
            // The schema of a fresh database is created with a single commit. Every
            // statement of the generated schema is a transaction of its own otherwise,
            // and each of them flushes the rollback journal to the disk. That made the
            // very first start of a new installation seconds slower than every later
            // one, because only the first start creates the schema.
            createSchemaAtomically(driver, schemaCreator)
            mihon.desktop.startup.DesktopStartupTrace.mark("di-data:schema")
        } else {
            val currentVersion = driver.executeQuery(
                identifier = null,
                sql = "PRAGMA user_version",
                parameters = 0,
                mapper = { cursor ->
                    app.cash.sqldelight.db.QueryResult.Value(
                        if (cursor.next().value) cursor.getLong(0)?.toInt() ?: 0 else 0,
                    )
                },
                binders = null,
            ).value
            if (currentVersion < schema.version) {
                val migrationVersion = recoverInterruptedMigrationVersion(driver, currentVersion)
                tachiyomi.data.DatabaseMigration.migrateAtomically(
                    driver = driver,
                    oldVersion = migrationVersion.toLong(),
                    newVersion = schema.version,
                )
            }
        }
    } catch (e: Exception) {
        driver.close()
        if (isNew) {
            // A database whose creation failed must not be taken for an existing one:
            // the next start would migrate it instead of creating it, and the
            // migration would work on a schema that is only half there.
            dbFile.delete()
            throw IllegalStateException(
                "Unable to create the Mihon database at ${dbFile.absolutePath}; the incomplete database was removed",
                e,
            )
        }
        throw IllegalStateException(
            "Unable to open or migrate Mihon database at ${dbFile.absolutePath}; the original database was preserved",
            e,
        )
    }
    return driver
}

/**
 * Creates the schema of a fresh database with a single commit.
 *
 * The generated schema runs every statement on its own, and every statement of its
 * own is a transaction that flushes the rollback journal to the disk. One commit for
 * the whole schema keeps the first start of a new installation as fast as the later
 * ones.
 */
internal fun createSchemaAtomically(driver: SqlDriver, schemaCreator: (SqlDriver) -> Unit) {
    object : app.cash.sqldelight.TransacterImpl(driver) {}.transaction {
        schemaCreator(driver)
        driver.execute(null, "PRAGMA user_version = ${tachiyomi.data.Database.Schema.version}", 0, null)
    }
}

private fun SqlDriver.foreignKeysEnabled(): Boolean = executeQuery(
    identifier = null,
    sql = "PRAGMA foreign_keys",
    parameters = 0,
    mapper = { cursor ->
        app.cash.sqldelight.db.QueryResult.Value(cursor.next().value && cursor.getLong(0) == 1L)
    },
    binders = null,
).value

private fun recoverInterruptedMigrationVersion(driver: SqlDriver, recordedVersion: Int): Int {
    var recoveredVersion = recordedVersion
    if (recoveredVersion < 13 && driver.hasTable("download_queue")) recoveredVersion = 13
    if (recoveredVersion < 14 && driver.hasTable("reading_events")) recoveredVersion = 14
    if (recoveredVersion < 15 && driver.hasColumn("download_queue", "failure")) recoveredVersion = 15
    return recoveredVersion
}

private fun SqlDriver.hasTable(table: String): Boolean = executeQuery(
    identifier = null,
    sql = "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?)",
    parameters = 1,
    mapper = { cursor ->
        app.cash.sqldelight.db.QueryResult.Value(cursor.next().value && cursor.getLong(0) == 1L)
    },
    binders = { bindString(0, table) },
).value

private fun SqlDriver.hasColumn(table: String, column: String): Boolean {
    require(table.all { it.isLetterOrDigit() || it == '_' })
    require(column.all { it.isLetterOrDigit() || it == '_' })
    return executeQuery(
        identifier = null,
        sql = "SELECT EXISTS(SELECT 1 FROM pragma_table_info('$table') WHERE name = '$column')",
        parameters = 0,
        mapper = { cursor ->
            app.cash.sqldelight.db.QueryResult.Value(cursor.next().value && cursor.getLong(0) == 1L)
        },
        binders = null,
    ).value
}

private fun initDatabase(dbFile: File, existingDriver: SqlDriver? = null): DatabaseHandler {
    val driver = existingDriver ?: createDriver(dbFile)
    val database = tachiyomi.data.Database(
        driver = driver,
        historyAdapter = tachiyomi.data.History.Adapter(
            last_readAdapter = DateColumnAdapter,
        ),
        mangasAdapter = tachiyomi.data.Mangas.Adapter(
            genreAdapter = StringListColumnAdapter,
            update_strategyAdapter = UpdateStrategyColumnAdapter,
        ),
    )
    val handler = JvmDatabaseHandler(db = database, driver = driver)
    Injekt.addSingleton<DatabaseHandler>(handler)
    Injekt.addSingleton(database)
    Injekt.addSingleton(driver)
    return handler
}
