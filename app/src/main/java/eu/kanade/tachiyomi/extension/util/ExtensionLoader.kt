package eu.kanade.tachiyomi.extension.util

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.ExtensionLoadFailure
import eu.kanade.tachiyomi.extension.model.LoadResult
import eu.kanade.tachiyomi.network.SourceCompatibilityException
import eu.kanade.tachiyomi.network.SourceOperationPhase
import eu.kanade.tachiyomi.network.guardSourceOperation
import eu.kanade.tachiyomi.network.rethrowSourceControlFailure
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.util.lang.Hash
import eu.kanade.tachiyomi.util.storage.copyAndSetReadOnlyTo
import eu.kanade.tachiyomi.util.system.ChildFirstPathClassLoader
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import mihon.domain.extension.model.EXTENSION_LIB_VERSION_MAX
import mihon.domain.extension.model.EXTENSION_LIB_VERSION_MIN
import mihon.domain.extension.model.isSupportedExtensionLibVersion
import mihon.domain.extension.suggestion.ExtensionInventory
import mihon.domain.extension.suggestion.ExtensionInventoryLocation
import mihon.domain.extension.suggestion.ExtensionInventoryRecord
import mihon.domain.extension.suggestion.ExtensionPresence
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.service.toSourceAppError
import uy.kohesive.injekt.injectLazy
import java.io.File

/**
 * Class that handles the loading of the extensions. Supports two kinds of extensions:
 *
 * 1. Shared extension: This extension is installed to the system with package
 * installer, so other variants of Tachiyomi and its forks can also use this extension.
 *
 * 2. Private extension: This extension is put inside private data directory of the
 * running app, so this extension can only be used by the running app and not shared
 * with other apps.
 *
 * When both kinds of extensions are installed with a same package name, shared
 * extension will be used unless the version codes are different. In that case the
 * one with higher version code will be used.
 */
internal object ExtensionLoader {

    /** Read package existence without class loading, trust checks, or modifying private files. */
    fun scanInventory(context: Context): ExtensionInventory = try {
        val packages = installedSharedPackages(context).filter(::isPackageAnExtension)
            .associateTo(mutableMapOf()) { info ->
                val location = ExtensionInventoryLocation.ANDROID_SHARED
                val repository = runCatching {
                    readAndroidExtensionTrust(context, info.packageName, AndroidInstallLocation.SYSTEM)?.repository
                }.getOrNull()
                info.packageName to ExtensionInventoryRecord(
                    ExtensionPresence.PRESENT,
                    setOf(location),
                    repository?.let { mapOf(location to it) }.orEmpty(),
                )
            }
        val directory = getPrivateExtensionDir(context)
        val files = if (directory.exists()) directory.listFiles() else emptyArray()
        var unknown = files == null
        files.orEmpty().filter { it.isFile && it.extension == PRIVATE_EXTENSION_EXTENSION }.forEach { file ->
            val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, PACKAGE_FLAGS)
            if (info != null && isPackageAnExtension(info)) {
                val location = ExtensionInventoryLocation.ANDROID_PRIVATE
                val previous = packages[info.packageName]
                val repository = runCatching {
                    readAndroidExtensionTrust(context, info.packageName, AndroidInstallLocation.PRIVATE)?.repository
                }.getOrNull()
                packages[info.packageName] = ExtensionInventoryRecord(
                    ExtensionPresence.PRESENT,
                    previous?.locations.orEmpty() + location,
                    previous?.repositoriesByLocation.orEmpty() + repository?.let { mapOf(location to it) }.orEmpty(),
                )
            } else {
                packages.putIfAbsent(
                    file.nameWithoutExtension,
                    ExtensionInventoryRecord(
                        ExtensionPresence.UNKNOWN,
                        setOf(ExtensionInventoryLocation.ANDROID_PRIVATE),
                    ),
                )
                unknown = true
            }
        }
        ExtensionInventory(true, unknown, packages)
    } catch (_: Exception) {
        ExtensionInventory(initialized = true, hasUnknownArtifacts = true)
    }

    private fun installedSharedPackages(context: Context): List<PackageInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(PACKAGE_FLAGS.toLong()))
        } else {
            context.packageManager.getInstalledPackages(PACKAGE_FLAGS)
        }

    private val preferences: SourcePreferences by injectLazy()
    private val trustExtension: TrustExtension by injectLazy()
    private val loadNsfwSource by lazy {
        preferences.showNsfwSource().get()
    }

    private const val EXTENSION_FEATURE = "tachiyomi.extension"
    private const val METADATA_SOURCE_CLASS = "tachiyomi.extension.class"
    private const val METADATA_SOURCE_FACTORY = "tachiyomi.extension.factory"
    const val LIB_VERSION_MIN = EXTENSION_LIB_VERSION_MIN
    const val LIB_VERSION_MAX = EXTENSION_LIB_VERSION_MAX

    @Suppress("DEPRECATION")
    private val PACKAGE_FLAGS = PackageManager.GET_CONFIGURATIONS or
        PackageManager.GET_META_DATA or
        PackageManager.GET_SIGNATURES or
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0)

    private const val PRIVATE_EXTENSION_EXTENSION = "ext"

    private fun getPrivateExtensionDir(context: Context) = File(context.filesDir, "exts")

    fun installPrivateExtensionFile(context: Context, file: File): Boolean {
        val extension = context.packageManager.getPackageArchiveInfo(file.absolutePath, PACKAGE_FLAGS)
            ?.takeIf { isPackageAnExtension(it) } ?: return false
        val extensionSignatures = getSignatures(extension)
        if (extensionSignatures.isNullOrEmpty()) {
            logcat(LogPriority.ERROR) { "Extension to be installed is not signed." }
            return false
        }
        val currentExtension = getExtensionPackageInfoFromPkgName(context, extension.packageName)

        if (currentExtension != null) {
            if (PackageInfoCompat.getLongVersionCode(extension) <
                PackageInfoCompat.getLongVersionCode(currentExtension)
            ) {
                logcat(LogPriority.ERROR) { "Installed extension version is higher. Downgrading is not allowed." }
                return false
            }

            val currentSignatures = getSignatures(currentExtension)
            if (currentSignatures.isNullOrEmpty() || !extensionSignatures.containsAll(currentSignatures)) {
                logcat(LogPriority.ERROR) { "Installed extension signature is not matched." }
                return false
            }
        }

        val target = File(getPrivateExtensionDir(context), "${extension.packageName}.$PRIVATE_EXTENSION_EXTENSION")
        return try {
            target.delete()
            file.copyAndSetReadOnlyTo(target, overwrite = true)
            if (currentExtension != null) {
                ExtensionInstallReceiver.notifyReplaced(context, extension.packageName)
            } else {
                ExtensionInstallReceiver.notifyAdded(context, extension.packageName)
            }
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to copy extension file." }
            target.delete()
            false
        }
    }

    fun uninstallPrivateExtension(context: Context, pkgName: String) {
        File(getPrivateExtensionDir(context), "$pkgName.$PRIVATE_EXTENSION_EXTENSION").delete()
    }

    /**
     * Return a list of all the available extensions initialized concurrently.
     *
     * @param context The application context.
     */
    suspend fun loadExtensions(context: Context): List<LoadResult> = loadExtensions(context, includeShared = true)

    suspend fun loadExtensions(context: Context, includeShared: Boolean): List<LoadResult> {
        val pkgManager = context.packageManager

        val installedPkgs = if (includeShared) installedSharedPackages(context) else emptyList()

        val sharedExtPkgs = installedPkgs
            .asSequence()
            .filter { isPackageAnExtension(it) }
            .map { ExtensionInfo(packageInfo = it, isShared = true) }

        val privateExtPkgs = getPrivateExtensionDir(context)
            .listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.extension == PRIVATE_EXTENSION_EXTENSION }
            ?.mapNotNull {
                // Just in case, since Android 14+ requires them to be read-only
                if (it.canWrite()) {
                    it.setReadOnly()
                }

                val path = it.absolutePath
                pkgManager.getPackageArchiveInfo(path, PACKAGE_FLAGS)
                    ?.apply { applicationInfo?.fixBasePaths(path) }
            }
            ?.filter { isPackageAnExtension(it) }
            ?.map { ExtensionInfo(packageInfo = it, isShared = false) }
            ?: emptySequence()

        val extPkgs = (sharedExtPkgs + privateExtPkgs)
            // Remove duplicates. Shared takes priority than private by default
            .distinctBy { it.packageInfo.packageName }
            // Compare version number
            .mapNotNull { sharedPkg ->
                val privatePkg = privateExtPkgs
                    .singleOrNull { it.packageInfo.packageName == sharedPkg.packageInfo.packageName }
                selectExtensionPackage(sharedPkg, privatePkg)
            }
            .toList()

        if (extPkgs.isEmpty()) return emptyList()

        // Load each extension concurrently and wait for completion
        return coroutineScope {
            extPkgs.map {
                async { loadExtension(context, it) }
            }.awaitAll()
        }
    }

    /**
     * Attempts to load an extension from the given package name. It checks if the extension
     * contains the required feature flag before trying to load it.
     */
    suspend fun loadExtensionFromPkgName(context: Context, pkgName: String): LoadResult =
        loadExtensionFromPkgName(context, pkgName) { path, parent -> ChildFirstPathClassLoader(path, null, parent) }

    /** The OS classloader boundary is injectable for JVM platform tests; admission and loading stay production. */
    internal suspend fun loadExtensionFromPkgName(
        context: Context,
        pkgName: String,
        classLoaderFactory: (String, ClassLoader) -> ClassLoader,
    ): LoadResult {
        val extensionPackage = getExtensionInfoFromPkgName(context, pkgName)
        if (extensionPackage == null) {
            logcat(LogPriority.ERROR) { "Extension package is not found ($pkgName)" }
            return LoadResult.Error
        }
        return loadExtension(context, extensionPackage, classLoaderFactory)
    }

    fun getExtensionPackageInfoFromPkgName(context: Context, pkgName: String): PackageInfo? {
        return getExtensionInfoFromPkgName(context, pkgName)?.packageInfo
    }

    private fun getExtensionInfoFromPkgName(context: Context, pkgName: String): ExtensionInfo? {
        val privateExtensionFile = File(getPrivateExtensionDir(context), "$pkgName.$PRIVATE_EXTENSION_EXTENSION")
        val privatePkg = if (privateExtensionFile.isFile) {
            context.packageManager.getPackageArchiveInfo(privateExtensionFile.absolutePath, PACKAGE_FLAGS)
                ?.takeIf { isPackageAnExtension(it) }
                ?.let {
                    it.applicationInfo?.fixBasePaths(privateExtensionFile.absolutePath)
                    ExtensionInfo(
                        packageInfo = it,
                        isShared = false,
                    )
                }
        } else {
            null
        }

        val sharedPkg = try {
            context.packageManager.getPackageInfo(pkgName, PACKAGE_FLAGS)
                .takeIf { isPackageAnExtension(it) }
                ?.let {
                    ExtensionInfo(
                        packageInfo = it,
                        isShared = true,
                    )
                }
        } catch (error: PackageManager.NameNotFoundException) {
            null
        }

        return selectExtensionPackage(sharedPkg, privatePkg)
    }

    /**
     * Loads an extension
     *
     * @param context The application context.
     * @param extensionInfo The extension to load.
     */
    private suspend fun loadExtension(
        context: Context,
        extensionInfo: ExtensionInfo,
        classLoaderFactory: (
            String,
            ClassLoader,
        ) -> ClassLoader = { path, parent -> ChildFirstPathClassLoader(path, null, parent) },
    ): LoadResult {
        val pkgManager = context.packageManager
        val pkgInfo = extensionInfo.packageInfo
        val appInfo = pkgInfo.applicationInfo ?: return LoadResult.Error
        val pkgName = pkgInfo.packageName

        val metadata = readExtensionPackageMetadata(
            appInfo.metaData,
            pkgManager.getApplicationLabel(appInfo).toString(),
            pkgInfo.versionName,
        )
        val extName = metadata.name
        val versionName = pkgInfo.versionName
        val versionCode = PackageInfoCompat.getLongVersionCode(pkgInfo)

        if (versionName.isNullOrEmpty()) {
            logcat(LogPriority.WARN) { "Missing versionName for extension $extName" }
            return LoadResult.Error
        }

        // Validate lib version
        val libVersion = metadata.libVersion
        if (libVersion == null || !isSupportedExtensionLibVersion(libVersion)) {
            logcat(LogPriority.WARN) {
                "Unsupported extension lib version: $libVersion"
            }
            return LoadResult.Error
        }

        val signatures = getSignatures(pkgInfo)
        if (signatures.isNullOrEmpty()) {
            logcat(LogPriority.WARN) { "Package $pkgName isn't signed" }
            return LoadResult.Error
        } else if (!trustExtension.isTrusted(pkgInfo, signatures)) {
            val extension = Extension.Untrusted(
                extName,
                pkgName,
                versionName,
                versionCode,
                libVersion,
                signatures.last(),
            )
            logcat(LogPriority.WARN) { "Extension $pkgName isn't trusted" }
            return LoadResult.Untrusted(extension)
        }

        val isNsfw = metadata.isNsfw
        if (!loadNsfwSource && isNsfw) {
            logcat(LogPriority.WARN) { "NSFW extension $pkgName not allowed" }
            return LoadResult.Error
        }

        val sourceClasses = appInfo.metaData?.getString(METADATA_SOURCE_CLASS)
            ?.takeIf { it.isNotBlank() } ?: return LoadResult.Error

        fun failure(error: Throwable): LoadResult {
            error.rethrowSourceControlFailure()
            if (error !is SourceCompatibilityException) return LoadResult.Error
            return LoadResult.Failure(
                ExtensionLoadFailure(
                    extName,
                    pkgName,
                    versionName,
                    versionCode,
                    extensionInfo.isShared,
                    error.phase ?: SourceOperationPhase.CONSTRUCTION,
                    error.toSourceAppError(),
                ),
            )
        }

        val sessionArtifact = java.io.File(appInfo.sourceDir)
        val sessionArtifactLength = sessionArtifact.length()
        val sessionArtifactModifiedAt = sessionArtifact.lastModified()
        val classLoader = try {
            guardSourceOperation(SourceOperationPhase.CONSTRUCTION) {
                eu.kanade.tachiyomi.data.sync.AndroidZaimanhuaSessionAuthority.assertLoadAllowed(
                    context,
                    pkgName,
                    versionCode,
                    getCurrentSigner(pkgInfo),
                    sessionArtifact,
                )
                classLoaderFactory(appInfo.sourceDir, context.classLoader)
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Extension load error: $extName ($pkgName)" }
            return failure(e)
        }

        val sources = sourceClasses
            .split(";")
            .map {
                val sourceClass = it.trim()
                if (sourceClass.startsWith(".")) {
                    pkgInfo.packageName + sourceClass
                } else {
                    sourceClass
                }
            }
            .flatMap {
                try {
                    when (
                        val obj = guardSourceOperation(SourceOperationPhase.CONSTRUCTION) {
                            Class.forName(it, false, classLoader).getDeclaredConstructor().newInstance()
                        }
                    ) {
                        is Source -> listOf(obj)
                        is SourceFactory -> guardSourceOperation(SourceOperationPhase.FACTORY) {
                            obj.createSources().toList()
                        }
                        else -> throw Exception("Unknown source class type: ${obj.javaClass}")
                    }
                } catch (e: Throwable) {
                    logcat(LogPriority.ERROR, e) { "Extension load error: $extName ($it)" }
                    return failure(e)
                }
            }

        val langs = try {
            sources.map { source ->
                guardSourceOperation(SourceOperationPhase.METADATA) {
                    // These are consumed by source registration and the installed-source list.
                    // client/baseUrl/filter getters remain lazy until their real business call.
                    source.id
                    source.name
                    source.lang
                }
            }.toSet()
        } catch (error: Throwable) {
            return failure(error)
        }
        val lang = when (langs.size) {
            0 -> ""
            1 -> langs.first()
            else -> "all"
        }

        val currentSigner = getCurrentSigner(pkgInfo)
        try {
            AndroidCopyMangaBrowserAuthorization.bindIfPinned(
                pkgName,
                versionCode,
                currentSigner,
                sessionArtifact,
                classLoader,
                sources,
            )
            CreativeComicAndroidClient.bindIfPinned(
                pkgName,
                versionCode,
                currentSigner,
                sessionArtifact,
                classLoader,
                sources,
            )
            eu.kanade.tachiyomi.data.sync.AndroidZaimanhuaSessionAuthority.bindIfPinned(
                pkgName,
                versionCode,
                currentSigner,
                sessionArtifact,
                classLoader,
                sources,
            )
            eu.kanade.tachiyomi.data.sync.AndroidZaimanhuaSessionAuthority.ensureBoundWhenPending(
                context,
                pkgName,
                sources,
            )
        } catch (error: Throwable) {
            error.rethrowSourceControlFailure()
            return failure(SourceCompatibilityException(error, SourceOperationPhase.CONSTRUCTION))
        }

        val extension = Extension.Installed(
            name = extName,
            pkgName = pkgName,
            versionName = versionName,
            versionCode = versionCode,
            libVersion = libVersion,
            lang = lang,
            isNsfw = isNsfw,
            sources = sources,
            pkgFactory = appInfo.metaData.getString(METADATA_SOURCE_FACTORY),
            icon = appInfo.loadIcon(pkgManager),
            isShared = extensionInfo.isShared,
            authenticatedSignerSha256 = currentSigner,
            sourceSessionArtifactPath = sessionArtifact.absolutePath,
            sourceSessionArtifactLength = sessionArtifactLength,
            sourceSessionArtifactModifiedAt = sessionArtifactModifiedAt,
        )
        return LoadResult.Success(extension)
    }

    /**
     * Choose which extension package to use based on version code
     *
     * @param shared extension installed to system
     * @param private extension installed to data directory
     */
    private fun selectExtensionPackage(shared: ExtensionInfo?, private: ExtensionInfo?): ExtensionInfo? {
        when {
            private == null && shared != null -> return shared
            shared == null && private != null -> return private
            shared == null && private == null -> return null
        }

        return if (PackageInfoCompat.getLongVersionCode(shared!!.packageInfo) >=
            PackageInfoCompat.getLongVersionCode(private!!.packageInfo)
        ) {
            shared
        } else {
            private
        }
    }

    /**
     * Returns true if the given package is an extension.
     *
     * @param pkgInfo The package info of the application.
     */
    private fun isPackageAnExtension(pkgInfo: PackageInfo): Boolean {
        return pkgInfo.reqFeatures.orEmpty().any { it.name == EXTENSION_FEATURE }
    }

    /**
     * Returns the signatures of the package or null if it's not signed.
     *
     * @param pkgInfo The package info of the application.
     * @return List SHA256 digest of the signatures
     */
    internal fun getSignatures(pkgInfo: PackageInfo): List<String>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo ?: return null
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.signatures
        }
            ?.map { Hash.sha256(it.toByteArray()) }
            ?.toList()
    }

    /** History is valid trust input, but a session identity must name the actual loaded APK signer. */
    internal fun getCurrentSigner(pkgInfo: PackageInfo): String? {
        val signers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.signatures
        }
        return signers?.singleOrNull()?.let { Hash.sha256(it.toByteArray()) }
    }

    /**
     * On Android 13+ the ApplicationInfo generated by getPackageArchiveInfo doesn't
     * have sourceDir which breaks assets loading (used for getting icon here).
     */
    private fun ApplicationInfo.fixBasePaths(apkPath: String) {
        if (sourceDir == null) {
            sourceDir = apkPath
        }
        if (publicSourceDir == null) {
            publicSourceDir = apkPath
        }
    }

    private data class ExtensionInfo(
        val packageInfo: PackageInfo,
        val isShared: Boolean,
    )
}
