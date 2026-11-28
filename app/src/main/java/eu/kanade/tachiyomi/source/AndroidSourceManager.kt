package eu.kanade.tachiyomi.source

import android.content.Context
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.sync.AndroidPluginAccountSessions
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import mihon.domain.sync.session.ZerobywSourceSession
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.ConcurrentHashMap

class AndroidSourceManager(
    private val context: Context,
    private val extensionManager: ExtensionManager,
    private val sourceRepository: StubSourceRepository,
    private val scope: CoroutineScope = CoroutineScope(Job() + Dispatchers.IO),
) : SourceManager {

    private val _isInitialized = MutableStateFlow(false)
    override val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val downloadManager: DownloadManager by injectLazy()

    private val sourcesMapFlow = MutableStateFlow(ConcurrentHashMap<Long, Source>())

    private val stubSourcesMap = ConcurrentHashMap<Long, StubSource>()

    override val catalogueSources: Flow<List<CatalogueSource>> = sourcesMapFlow.map {
        it.values.filterIsInstance<CatalogueSource>()
    }

    override val querySources: Flow<List<Source>> = sourcesMapFlow.map { it.values.toList() }

    private fun useSecureZeroDefault(source: HttpSource) {
        try {
            val endpoint = ZerobywSourceSession.secureDefault(source.baseUrl) ?: return
            val prefs = context.getSharedPreferences("source_${source.id}", Context.MODE_PRIVATE)
            prefs.edit().putString(ZerobywSourceSession.URL_PREFERENCE, endpoint).commit()
        } catch (_: ClassCastException) {
            // Keep unreadable custom settings for the plugin's settings screen.
        }
    }

    init {
        scope.launch {
            extensionManager.isInitialized.first { it }
            extensionManager.installedExtensionsFlow
                .collectLatest { extensions ->
                    val mutableMap = ConcurrentHashMap<Long, Source>(
                        mapOf(
                            LocalSource.ID to LocalSource(
                                context,
                                Injekt.get(),
                                Injekt.get(),
                            ),
                        ),
                    )
                    extensions.forEach { extension ->
                        val zero = ZerobywSourceSession.cookieContract
                        if (extension.pkgName == zero.ownerPackage &&
                            extension.authenticatedSignerSha256 == zero.signerSha256 &&
                            extension.versionCode in zero.ownerVersionCodes
                        ) {
                            val source = extension.sources.singleOrNull() as? HttpSource
                            if (source != null && source.id in zero.sourceIds) useSecureZeroDefault(source)
                        }
                        extension.sources.forEach {
                            mutableMap[it.id] = it
                            registerStubSource(StubSource.from(it))
                        }
                    }
                    val accountSource = extensions.singleOrNull {
                        it.pkgName == AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE &&
                            ZaimanhuaAccessTokenContract.supportsVersion(it.versionCode) &&
                            it.authenticatedSignerSha256 == AndroidPluginAccountSessions.ZAIMANHUA_SIGNER_SHA256
                    }?.sources?.singleOrNull {
                        it.id == AndroidPluginAccountSessions.ZAIMANHUA_SOURCE_ID && mutableMap[it.id] === it
                    } as? ConfigurableSource
                    AndroidPluginAccountSessions.bindInstalledZaimanhua(accountSource) { source ->
                        val trust = extensionManager.sourceSessionTrust(source)
                        sourcesMapFlow.value[source.id] === source && trust.trusted &&
                            trust.identity.ownerPackage == AndroidPluginAccountSessions.ZAIMANHUA_PACKAGE &&
                            trust.identity.signerSha256 == AndroidPluginAccountSessions.ZAIMANHUA_SIGNER_SHA256
                    }
                    try {
                        mutableMap[AndroidPluginAccountSessions.ZAIMANHUA_SOURCE_ID]?.let { registered ->
                            eu.kanade.tachiyomi.data.sync.AndroidZaimanhuaSessionAuthority.registration(
                                registered,
                            )?.let {
                                mihon.data.sync.session.ZaimanhuaTokenSessionPort.restoreLocal(
                                    it,
                                    Injekt.get<mihon.domain.sync.security.SyncSecureStore>(),
                                )
                            }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Unreadable local recovery keeps this source's marker gate closed, not the whole catalog.
                    }
                    sourcesMapFlow.value = mutableMap
                    _isInitialized.value = true
                }
        }

        scope.launch {
            sourceRepository.subscribeAll()
                .collectLatest { sources ->
                    val mutableMap = stubSourcesMap.toMutableMap()
                    sources.forEach {
                        mutableMap[it.id] = it
                    }
                }
        }
    }

    override fun getRegisteredSourceId(source: Source): Long? =
        sourcesMapFlow.value.entries.firstOrNull { it.value === source }?.key

    override fun get(sourceKey: Long): Source? {
        return sourcesMapFlow.value[sourceKey]
    }

    override fun getOrStub(sourceKey: Long): Source {
        return sourcesMapFlow.value[sourceKey] ?: stubSourcesMap.getOrPut(sourceKey) {
            runBlocking { createStubSource(sourceKey) }
        }
    }

    override fun getOnlineSources() = sourcesMapFlow.value.values.filterIsInstance<HttpSource>()

    override fun getCatalogueSources() = sourcesMapFlow.value.values.filterIsInstance<CatalogueSource>()

    override fun getQuerySources(): List<Source> = sourcesMapFlow.value.values.toList()

    override fun getStubSources(): List<StubSource> {
        val onlineSourceIds = sourcesMapFlow.value.entries.filter { it.value is HttpSource }.map { it.key }
        return stubSourcesMap.values.filterNot { it.id in onlineSourceIds }
    }

    private fun registerStubSource(source: StubSource) {
        scope.launch {
            val dbSource = sourceRepository.getStubSource(source.id)
            if (dbSource == source) return@launch
            sourceRepository.upsertStubSource(source.id, source.lang, source.name)
            if (dbSource != null) {
                downloadManager.renameSource(dbSource, source)
            }
        }
    }

    private suspend fun createStubSource(id: Long): StubSource {
        sourceRepository.getStubSource(id)?.let {
            return it
        }
        extensionManager.getSourceData(id)?.let {
            registerStubSource(it)
            return it
        }
        return StubSource(id = id, lang = "", name = "")
    }
}
