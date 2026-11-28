package mihon.desktop.extension

import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import mihon.domain.error.AppError
import mihon.domain.extension.model.ExtensionArtifact
import mihon.domain.extension.service.ExtensionInstallCoordinator
import mihon.domain.extension.service.ExtensionInstallFailure
import mihon.domain.extension.service.ExtensionInstallRequest
import mihon.domain.extension.service.ExtensionInstallState
import mihon.domain.extension.suggestion.ExtensionInventory
import tachiyomi.domain.source.service.SourceRegistration

/**
 * Manages desktop extensions lifecycle: loading, tracking, and providing access to sources.
 */
class DesktopExtensionManager(
    private val loader: DesktopExtensionLoader = DesktopExtensionLoader(),
    artifactProvider: DesktopArtifactProvider = { _, _ ->
        error("This extension manager was created without an artifact provider")
    },
    apkConverter: ApkToJarConverter = ApkToJarConverter(),
    fileSystem: DesktopExtensionFileSystem = DefaultDesktopExtensionFileSystem,
    artifactAuthenticator: DesktopArtifactAuthenticator = DefaultDesktopArtifactAuthenticator,
    initializationScope: CoroutineScope? = null,
) : AutoCloseable, DesktopExtensionPresentationService, DesktopSourceExtensionLookup {

    private val loadedExtensions = mutableListOf<LoadedExtension>()
    private val runtimeLock = Any()
    private val lifecycleGate = DesktopExtensionLifecycleGate()
    private val installScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadScope = CoroutineScope(
        (initializationScope?.coroutineContext ?: Dispatchers.IO) +
            SupervisorJob(initializationScope?.coroutineContext?.get(Job)),
    )
    private val installPort = DesktopExtensionInstallPort(
        extensionsDirectory = loader.extensionsDirectory,
        artifactProvider = artifactProvider,
        apkConverter = apkConverter,
        loader = loader,
        artifactAuthenticator = artifactAuthenticator,
        releaseRuntime = ::releaseRuntime,
        reloadRuntime = { packageName, sourceIds -> reloadRuntime(packageName, sourceIds) },
        fileSystem = fileSystem,
        lifecycleGate = lifecycleGate,
    )
    private val installCoordinator = ExtensionInstallCoordinator(installPort, installScope)
    private val mutableRuntimeSnapshot = MutableStateFlow(DesktopExtensionRuntimeSnapshot())
    override val runtimeSnapshot = mutableRuntimeSnapshot.asStateFlow()
    override val installedExtensions = runtimeSnapshot.projectRuntimeState { it.installed }
    val loadFailures = runtimeSnapshot.projectRuntimeState { it.loadFailures }
    val inventory = runtimeSnapshot.projectRuntimeState { it.inventory }
    private var runtimeLoadFailures = emptyList<ExtensionLoadDiagnostic>()

    /** Loads all extensions from the extensions directory. */
    fun loadAll() {
        lifecycleGate.withPublicOperation {
            val replacements = loader.loadExtensions()
            val previous = synchronized(runtimeLock) {
                loadedExtensions.toList().also {
                    loadedExtensions.clear()
                    loadedExtensions.addAll(replacements)
                    runtimeLoadFailures = loader.diagnostics
                    runtimeRevision++
                }
            }
            closeLoaders(previous)
            publishInstalledExtensions()
        }
    }

    private val mutableInitialized = MutableStateFlow(false)

    /** Whether the extensions have been loaded at least once. */
    val isInitialized: StateFlow<Boolean> = mutableInitialized.asStateFlow()

    @Volatile
    private var loadJob: Job? = null
    private var loadCompletion: CompletableDeferred<Unit>? = null

    /**
     * Loads every installed extension in the background.
     *
     * Reading the extension jars and instantiating their sources costs a noticeable
     * part of the startup, so the application starts with the window and lets the
     * extensions arrive while the user interface is already usable.
     */
    fun loadAllAsync() {
        synchronized(runtimeLock) {
            if (loadJob?.isActive == true) return
            val completion = CompletableDeferred<Unit>()
            loadCompletion = completion
            loadJob = loadScope.launch {
                try {
                    loadAll()
                    mutableInitialized.value = true
                    completion.complete(Unit)
                } catch (error: Throwable) {
                    completion.completeExceptionally(error)
                    throw error
                }
            }.also { job ->
                job.invokeOnCompletion { error ->
                    if (error != null) completion.completeExceptionally(error)
                }
            }
        }
    }

    /** Suspends until the background extension load has finished. */
    suspend fun awaitInitialized() {
        synchronized(runtimeLock) { loadCompletion }?.await()
        mutableInitialized.value = true
    }

    @Volatile private var runtimeRevision = 0L
    private var publishedRuntimeRevision = -1L

    init {
        loader.zaimanhuaSessionTrust = ::sourceSessionTrust
    }

    /** Returns all loaded sources. */
    fun getInstalledSources(): List<Source> = synchronized(runtimeLock) { loadedExtensions.map { it.source } }

    /** Returns a source by its ID, or null if not found. */
    fun getSource(sourceId: Long): Source? =
        synchronized(runtimeLock) { loadedExtensions.find { it.registeredSourceId == sourceId }?.source }

    /** Current runtime registration only; never call a foreign getter during lookup. */
    fun getRegisteredSourceId(source: Source): Long? = synchronized(runtimeLock) {
        loadedExtensions.firstOrNull { it.source === source }?.registeredSourceId
    }

    /** Returns the installed extension package that owns [sourceId]. */
    override fun getExtensionPackage(sourceId: Long): String? = synchronized(runtimeLock) {
        loadedExtensions.find { it.registeredSourceId == sourceId }?.jarFile?.nameWithoutExtension
    }

    fun sourceSessionCatalogRevision(): String = runtimeRevision.toString()

    internal fun creativeComicSessionRevision(source: Source): String? = synchronized(runtimeLock) {
        loadedExtensions.singleOrNull { it.source === source }
            ?.takeIf { it.isCreativeComicSessionSource() }
            ?.let { runtimeRevision.toString() }
    }

    /** Serialize an authenticated CCC material replacement with install, removal and runtime reload. */
    internal suspend fun replaceCreativeComicSession(
        onPublished: ((previousCatalog: String, currentCatalog: String) -> Unit)? = null,
        settle: suspend () -> Boolean,
    ): Boolean =
        lifecycleGate.withPublicOperation {
            val (current, previousCatalog) = synchronized(runtimeLock) {
                loadedExtensions.singleOrNull {
                    it.jarFile.nameWithoutExtension == CreativeComicBrowserStorage.PACKAGE
                } to runtimeRevision.toString()
            }
            if (current?.isCreativeComicSessionSource() != true || !settle()) return@withPublicOperation false

            reloadRuntime(CreativeComicBrowserStorage.PACKAGE, setOf(CreativeComicBrowserStorage.SOURCE_ID)) {
                it.singleOrNull()?.isCreativeComicSessionSource() == true
            }
            publishInstalledExtensions()
            val currentCatalog = synchronized(runtimeLock) { runtimeRevision.toString() }
            onPublished?.invoke(previousCatalog, currentCatalog)
            true
        }

    private fun LoadedExtension.isCreativeComicSessionSource(): Boolean =
        authenticatedSignerSha256 == CreativeComicBrowserStorage.SIGNER &&
            metadata?.pkgName == CreativeComicBrowserStorage.PACKAGE &&
            registeredSourceId == CreativeComicBrowserStorage.SOURCE_ID &&
            (classLoader as? ExtensionClassLoader)?.hasCreativeComicCompatibility == true

    fun sourceSessionTrust(source: Source): mihon.domain.sync.session.SourceSessionSourceTrust = synchronized(
        runtimeLock,
    ) {
        val loaded = loadedExtensions.singleOrNull { it.source === source }
        val signer = loaded?.authenticatedSignerSha256
        mihon.domain.sync.session.SourceSessionSourceTrust(
            mihon.domain.sync.session.SourceSessionSourceIdentity(
                loaded?.registeredSourceId ?: source.id,
                loaded?.metadata?.pkgName ?: "builtin.source",
                signer ?: "0".repeat(64),
            ),
            signer != null,
            runtimeRevision.toString(),
            loaded?.metadata?.versionCode,
        )
    }

    fun getExtensionVersion(sourceId: Long): String? = synchronized(runtimeLock) {
        loadedExtensions.find { it.registeredSourceId == sourceId }?.let { loaded ->
            val meta = loaded.metadata
            "${meta?.versionName.orEmpty()}+${meta?.versionCode ?: 0L}"
        }
    }

    fun requiresApkReconversion(sourceId: Long): Boolean =
        installedExtensions.value.any { extension ->
            extension.requiresApkReconversion && extension.registeredSources.any { it.sourceId == sourceId }
        }

    /**
     * Returns installed extensions grouped by JAR file.
     * Each entry represents one JAR that may expose multiple sources.
     * Version info is read from the sidecar meta file when available.
     */
    fun getInstalledExtensions(): List<InstalledExtension> = installedExtensions.value

    private fun snapshotInstalledExtensions(): InstalledSnapshot {
        val (revision, extensions, failures) = synchronized(runtimeLock) {
            Triple(runtimeRevision, loadedExtensions.toList(), runtimeLoadFailures)
        }
        return InstalledSnapshot(
            revision = revision,
            failures = failures,
            extensions = extensions
                .groupBy { it.jarFile }
                .map { (jarFile, exts) ->
                    val meta = exts.first().metadata
                    InstalledExtension(
                        jarFile = jarFile,
                        sources = exts.map { it.source },
                        versionCode = meta?.versionCode ?: 0L,
                        versionName = meta?.versionName ?: "",
                        iconUrl = meta?.iconUrl ?: "",
                        repoUrl = meta?.repoUrl ?: "",
                        repoName = meta?.repoName ?: "",
                        repoFingerprint = meta?.repoFingerprint ?: "",
                        installedAt = meta?.installedAt ?: 0L,
                        artifactSha256 = meta?.artifactSha256 ?: "",
                        origin = meta?.source ?: ExtensionOrigin.COMPILED_JAR,
                        apkConversionVersion = meta?.apkConversionVersion ?: 0,
                        displayName = meta?.name.orEmpty(),
                        language = meta?.language.orEmpty(),
                        isNsfw = meta?.isNsfw == true,
                        metadataSnapshot = meta,
                        registeredSources = exts.mapNotNull { loaded ->
                            loaded.registeredSourceId?.let { SourceRegistration(loaded.source, it) }
                        },
                    )
                },
        )
    }

    private fun publishInstalledExtensions() {
        val snapshot = snapshotInstalledExtensions()
        snapshot.extensions.firstOrNull { it.pkgName == ZerobywBrowserCompatibility.PACKAGE }
            ?.sources?.singleOrNull()?.let(ZerobywBrowserCompatibility::useSecureDefault)
        val inventorySnapshot = scanDesktopExtensionInventory(loader.extensionsDirectory, snapshot.extensions)
        synchronized(runtimeLock) {
            // Snapshot projection performs file I/O outside the runtime lock. A slower, older
            // projection must not overwrite a newer installation snapshot that already won.
            if (snapshot.revision >= publishedRuntimeRevision) {
                mutableRuntimeSnapshot.value = DesktopExtensionRuntimeSnapshot(
                    snapshot.extensions,
                    snapshot.failures,
                    inventorySnapshot,
                )
                publishedRuntimeRevision = snapshot.revision
            }
        }
    }

    /**
     * Deletes the JAR file for [extension] and removes its sources from the loaded list.
     * @return true if the JAR was deleted successfully.
     */
    fun removeExtension(extension: InstalledExtension): Boolean {
        val removed = lifecycleGate.withPublicOperation {
            releaseRuntime(extension.pkgName)
            extension.jarFile.delete().also { deleted ->
                if (!deleted) reloadRuntime(extension.pkgName, extension.registeredSources.map { it.sourceId }.toSet())
            }
        }
        publishInstalledExtensions()
        return removed
    }

    /**
     * Deletes the JAR file and its meta sidecar for [extension].
     * @return true if both the JAR and its metadata were deleted successfully.
     */
    override fun removeExtensionWithMeta(extension: InstalledExtension): Boolean {
        val removed = lifecycleGate.withPublicOperation {
            releaseRuntime(extension.pkgName)
            extension.jarFile.delete().let { deleted ->
                if (deleted) {
                    try {
                        deleteExtensionMeta(extension.jarFile)
                        true
                    } catch (_: java.io.IOException) {
                        false
                    }
                } else {
                    reloadRuntime(extension.pkgName, extension.registeredSources.map { it.sourceId }.toSet())
                    false
                }
            }
        }
        publishInstalledExtensions()
        return removed
    }

    /** Re-scans the extensions directory and reloads all extensions. */
    override fun reloadAll() = loadAll()

    internal suspend fun installExtension(artifact: ExtensionArtifact): ExtensionInstallState =
        installExtensionStates(artifact).last()

    override fun installExtensionStates(
        artifact: ExtensionArtifact,
        beforeCommit: (() -> Unit)?,
    ): Flow<ExtensionInstallState> =
        installCoordinator.install(ExtensionInstallRequest(artifact, beforeCommit))
            .onCompletion { publishInstalledExtensions() }

    private fun releaseRuntime(packageName: String) {
        val previous = synchronized(runtimeLock) {
            loadedExtensions.filter { it.jarFile.nameWithoutExtension == packageName }
                .also {
                    loadedExtensions.removeAll(it.toSet())
                    if (it.isNotEmpty()) runtimeRevision++
                }
        }
        closeLoaders(previous)
    }

    private fun reloadRuntime(
        packageName: String,
        expectedSourceIds: Set<Long>?,
        validate: (List<LoadedExtension>) -> Boolean = { true },
    ) {
        val replacements = loader.loadPackage(packageName)
        val jarName = "$packageName.jar"
        val jarExists = java.io.File(loader.extensionsDirectory, jarName).isFile
        val valid = when {
            expectedSourceIds == null -> !jarExists || replacements.isNotEmpty()
            replacements.isEmpty() -> false
            expectedSourceIds.isEmpty() -> true
            else -> replacements.mapNotNull { it.registeredSourceId }.toSet().containsAll(expectedSourceIds)
        }
        if (!valid || !validate(replacements)) {
            closeLoaders(replacements)
            val diagnostic = loader.diagnostics.lastOrNull { it.jarName == jarName }
            synchronized(runtimeLock) {
                runtimeLoadFailures =
                    runtimeLoadFailures.filterNot { it.jarName == jarName } + listOfNotNull(diagnostic)
                runtimeRevision++
            }
            throw ExtensionInstallFailure(
                diagnostic?.error
                    ?: AppError.MalformedData(
                        IllegalStateException("Extension runtime reload failed for $packageName"),
                    ),
            )
        }

        val previous = synchronized(runtimeLock) {
            loadedExtensions.filter { it.jarFile.nameWithoutExtension == packageName }.also {
                loadedExtensions.removeAll(it.toSet())
                loadedExtensions.addAll(replacements)
                runtimeLoadFailures = runtimeLoadFailures.filterNot { it.jarName == jarName }
                runtimeRevision++
            }
        }
        closeLoaders(previous)
    }

    override fun close() {
        lifecycleGate.closeAndAwait {
            installScope.cancel()
            loadScope.cancel()
        }
        lifecycleGate.withShutdownOperation {
            val previous = synchronized(runtimeLock) {
                loadedExtensions.toList().also {
                    loadedExtensions.clear()
                    runtimeRevision++
                    publishedRuntimeRevision = runtimeRevision
                }
            }
            closeLoaders(previous)
        }
    }

    private fun closeLoaders(extensions: List<LoadedExtension>) {
        extensions.map { it.classLoader }.distinct().forEach { (it as? AutoCloseable)?.close() }
    }

    /** Returns the directory where extensions should be placed. */
    override val extensionsDirectory get() = loader.extensionsDirectory

    private data class InstalledSnapshot(
        val revision: Long,
        val extensions: List<InstalledExtension>,
        val failures: List<ExtensionLoadDiagnostic>,
    )
}

/**
 * An installed extension: one JAR file containing one or more [Source] implementations.
 * Version info is populated from the sidecar meta file when available.
 */
data class InstalledExtension(
    val jarFile: java.io.File,
    val sources: List<Source>,
    val versionCode: Long = 0L,
    val versionName: String = "",
    val iconUrl: String = "",
    val repoUrl: String = "",
    val repoName: String = "",
    val repoFingerprint: String = "",
    val installedAt: Long = 0L,
    val artifactSha256: String = "",
    val origin: ExtensionOrigin = ExtensionOrigin.COMPILED_JAR,
    val apkConversionVersion: Int = 0,
    val displayName: String = "",
    val language: String = "",
    val isNsfw: Boolean = false,
    val metadataSnapshot: ExtensionMeta? = null,
    val registeredSources: List<SourceRegistration> = emptyList(),
) {
    val name: String get() = displayName.ifBlank { jarFile.nameWithoutExtension }
    val pkgName: String get() = jarFile.nameWithoutExtension
    val requiresApkReconversion: Boolean
        get() = origin == ExtensionOrigin.CONVERTED_APK && apkConversionVersion < requiredApkConversionVersion

    private val requiredApkConversionVersion: Int
        get() = if (
            pkgName == "eu.kanade.tachiyomi.extension.zh.komiic" &&
            versionCode == 106011L && metadataSnapshot?.strictProvider == true
        ) {
            KOMIIC_1_6_11_APK_CONVERSION_VERSION
        } else {
            CURRENT_APK_CONVERSION_VERSION
        }
}
