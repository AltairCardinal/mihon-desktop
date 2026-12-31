package mihon.desktop.platform

import eu.kanade.tachiyomi.network.DesktopCookieHttpObservation
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import mihon.desktop.extension.DesktopExtensionNetworkContext
import mihon.desktop.network.CF_CLEARANCE_COOKIE_NAME
import mihon.desktop.network.CloudflareChallengeManager
import mihon.desktop.network.CookieImportResult
import mihon.desktop.network.DesktopCloudflareCookieImportResult
import mihon.desktop.network.DesktopCloudflareCredentialInterceptor
import mihon.desktop.network.DesktopCloudflareInterceptor
import mihon.desktop.network.DesktopConnectionTestResult
import mihon.desktop.network.DesktopExtensionCookiePort
import mihon.desktop.network.DesktopNetworkMaintenancePort
import mihon.desktop.network.DesktopNetworkRoutingPort
import mihon.desktop.network.DesktopPluginNetworkSupport
import mihon.desktop.network.DesktopRequestingExtension
import mihon.desktop.network.DesktopRouteObservation
import mihon.desktop.network.SourceBrowserClientMode
import mihon.desktop.network.SourceQueryVerification
import mihon.desktop.network.validateCloudflareCookieInput
import mihon.desktop.settings.DesktopAppPreferences
import mihon.desktop.settings.DesktopProxyRuntimeConfig
import mihon.desktop.settings.DohProvider
import mihon.desktop.settings.GlobalNetworkMode
import mihon.desktop.settings.PluginNetworkMode
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps
import tachiyomi.core.common.feedback.DiagnosticNetworkInterceptor
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal const val DEFAULT_DESKTOP_HTTP_AGENT = "Mihon Desktop/1.0"

private const val HTTP_AGENT_PROPERTY = "http.agent"

internal fun installDesktopHttpAgentCompatibilityProperty() {
    if (System.getProperty(HTTP_AGENT_PROPERTY) == null) {
        System.setProperty(HTTP_AGENT_PROPERTY, DEFAULT_DESKTOP_HTTP_AGENT)
    }
}

class DesktopNetworkHelper(
    cacheDir: File = DesktopPlatformPaths.current().networkCacheDir,
    cookieStorageFile: File = DesktopPlatformPaths.current().cookiesFile,
    dohProvider: DohProvider = DohProvider.OFF,
    proxyConfig: DesktopProxyRuntimeConfig? = null,
    globalMode: GlobalNetworkMode = if (proxyConfig == null) GlobalNetworkMode.SYSTEM else GlobalNetworkMode.MANUAL,
    private val systemProxySelector: ProxySelector = desktopSystemProxySelector(),
    private val appPreferences: DesktopAppPreferences? = null,
    private val connectionTestTimeoutMillis: Long = 15_000,
    private val challengeManager: CloudflareChallengeManager? = null,
    internal val extensionNetworkContext: DesktopExtensionNetworkContext = DesktopExtensionNetworkContext(),
    cookieJarOverride: DesktopCookieJar? = null,
) : AutoCloseable, DesktopExtensionCookiePort, DesktopNetworkMaintenancePort, DesktopNetworkRoutingPort {
    private val routeMonitor = DesktopRouteMonitor()
    private val pluginClients = ConcurrentHashMap<String, OkHttpClient>()
    @Volatile
    private var sourceOwner: (Long) -> String? = { null }

    override val routeObservations: StateFlow<List<DesktopRouteObservation>> = routeMonitor.observations
    override val activeGlobalMode: GlobalNetworkMode = globalMode
    override val activeGlobalProxy: DesktopProxyRuntimeConfig? = proxyConfig
    val activeDohProvider: DohProvider = dohProvider

    val cookieJar = cookieJarOverride ?: DesktopCookieJar(
        storageFile = cookieStorageFile,
    )
    private val cookieObservation = DesktopCookieHttpObservation(cookieJar)

    val sourceSessionApplier = mihon.desktop.network.DesktopSourceSessionApplier(
        cookieJar,
        cookieStorageFile.absoluteFile.parentFile,
    )

    private var cookieManagerBinding: AutoCloseable? = null

    internal fun bindCookieManagerAbi() {
        check(cookieManagerBinding == null) { "Cookie ABI is already bound" }
        cookieManagerBinding = android.webkit.CookieManager.bind(cookieJar)
    }

    /** Base client without DoH — used to bootstrap DnsOverHttps. */
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieObservation.cookieJar)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.MINUTES)
        .cache(
            Cache(
                directory = cacheDir.also { it.mkdirs() },
                maxSize = 5L * 1024 * 1024, // 5 MiB
            ),
        )
        .addInterceptor(cookieObservation.bindingInterceptor)
        .addNetworkInterceptor(cookieObservation.networkInterceptor)
        .addInterceptor(UncaughtExceptionInterceptor())
        .addInterceptor(UserAgentInterceptor(::defaultUserAgentProvider))
        .addInterceptor(DiagnosticNetworkInterceptor())
        .eventListenerFactory { routeMonitor.listener(GlobalScope, cookieObservation) }
        .apply {
            when (globalMode) {
                GlobalNetworkMode.SYSTEM -> proxySelector(systemProxySelector)
                GlobalNetworkMode.DIRECT -> proxy(Proxy.NO_PROXY)
                GlobalNetworkMode.MANUAL -> {
                    val effectiveProxy = proxyConfig?.let {
                        Proxy(it.type, InetSocketAddress(it.host, it.port))
                    } ?: InvalidManualProxy
                    proxy(effectiveProxy)
                }
            }
            challengeManager?.let {
                addInterceptor(DesktopCloudflareInterceptor(it))
                addNetworkInterceptor(DesktopCloudflareCredentialInterceptor(it))
            }
        }
        .build()

    val client: OkHttpClient = if (dohProvider == DohProvider.OFF) {
        baseClient
    } else {
        val dohUrl = when (dohProvider) {
            DohProvider.GOOGLE -> "https://dns.google/dns-query"
            DohProvider.CLOUDFLARE -> "https://cloudflare-dns.com/dns-query"
            DohProvider.ADGUARD -> "https://dns.adguard.com/dns-query"
            DohProvider.OFF -> error("unreachable")
        }
        val dns = DnsOverHttps.Builder()
            .client(baseClient)
            .url(dohUrl.toHttpUrl())
            .includeIPv6(false)
            .build()
        baseClient.newBuilder().dns(dns).build()
    }

    fun bindSourceOwner(owner: (Long) -> String?) {
        sourceOwner = owner
    }

    internal fun ownsSource(packageName: String, sourceId: Long): Boolean = sourceOwner(sourceId) == packageName

    fun clientForSource(sourceId: Long): OkHttpClient {
        val packageName = sourceOwner(sourceId) ?: return client
        return clientForPlugin(packageName)
    }

    internal fun browserNetworkContext(
        sourceId: Long,
        actualClient: OkHttpClient,
        headers: okhttp3.Headers,
        target: okhttp3.HttpUrl,
        headerOrigin: okhttp3.HttpUrl = target,
        clientMode: SourceBrowserClientMode = SourceBrowserClientMode.Managed,
        cookieHosts: Set<String> = setOf(headerOrigin.host),
    ): mihon.desktop.network.SourceBrowserContextResult {
        fun unsupported(reason: mihon.desktop.network.SourceBrowserContextFailure) =
            mihon.desktop.network.SourceBrowserContextResult.Unsupported(reason)
        if (activeDohProvider != DohProvider.OFF) {
            return unsupported(mihon.desktop.network.SourceBrowserContextFailure.DohUnsupported)
        }
        val expected = clientForSource(sourceId)
        val isolatedBrowse = clientMode == SourceBrowserClientMode.IsolatedBrowse
        val usesCookieManager = clientMode == SourceBrowserClientMode.BrowseWithCookieManager
        val cookieJarCompatible = when (clientMode) {
            SourceBrowserClientMode.IsolatedBrowse -> true
            SourceBrowserClientMode.BrowseWithCookieManager, SourceBrowserClientMode.BrowseWithSiteCookies ->
                actualClient.cookieJar === okhttp3.CookieJar.NO_COOKIES
            else -> actualClient.cookieJar === expected.cookieJar
        }
        fun cookieManagerCurrent() = !usesCookieManager || android.webkit.CookieManager.isBoundTo(cookieJar)
        val useWebsiteDns = clientMode == SourceBrowserClientMode.BrowseWithSiteDns
        if (actualClient.proxy != expected.proxy || actualClient.proxySelector !== expected.proxySelector ||
            actualClient.connectionSpecs != expected.connectionSpecs || actualClient.protocols != expected.protocols ||
            actualClient.sslSocketFactory !== expected.sslSocketFactory ||
            actualClient.hostnameVerifier !== expected.hostnameVerifier ||
            actualClient.certificatePinner != expected.certificatePinner ||
            actualClient.socketFactory !== expected.socketFactory ||
            !cookieJarCompatible || !cookieManagerCurrent() ||
            (!isolatedBrowse && !useWebsiteDns && actualClient.dns !== expected.dns) ||
            (
                clientMode == SourceBrowserClientMode.Managed && (
                    actualClient.interceptors != expected.interceptors ||
                        actualClient.networkInterceptors != expected.networkInterceptors
                    )
                )
        ) {
            return unsupported(mihon.desktop.network.SourceBrowserContextFailure.SourceClientUnsupported)
        }
        val forbidden =
            setOf(
                "host",
                "connection",
                "proxy-authorization",
                "proxy-connection",
                "content-length",
                "transfer-encoding",
            )
        val browserHeaders = if (clientMode == SourceBrowserClientMode.Managed) headers else okhttp3.Headers.headersOf()
        if (browserHeaders.size > 64 || browserHeaders.names().size != browserHeaders.size ||
            browserHeaders.names().any { it.lowercase() in forbidden } ||
            browserHeaders.sumOf { (name, value) ->
                name.toByteArray(Charsets.UTF_8).size +
                    value.toByteArray(Charsets.UTF_8).size
            } >
            65_536 ||
            target.username.isNotEmpty() || target.password.isNotEmpty() ||
            headerOrigin.username.isNotEmpty() || headerOrigin.password.isNotEmpty()
        ) {
            return unsupported(mihon.desktop.network.SourceBrowserContextFailure.InvalidHeaders)
        }
        fun baseAgent() = headers["User-Agent"].takeUnless { it.isNullOrBlank() } ?: defaultUserAgentProvider()
        fun selection(snapshot: eu.kanade.tachiyomi.network.CookieRequestBindingSnapshot) =
            if (browserHeaders.values("Cookie").isNotEmpty()) {
                null
            } else {
                challengeManager?.solverUserAgentSelectionForOutboundRequest(
                    target,
                    snapshot.cookies.takeIf { it.isNotEmpty() }?.let { cookies ->
                        listOf(cookies.joinToString("; ") { "${it.name}=${it.value}" })
                    }.orEmpty(),
                    pruneInvalid = false,
                )
            }
        val bindingSnapshot = if (isolatedBrowse) null else cookieJar.requestBindingSnapshot(target)
        val binding = bindingSnapshot?.let(::selection)
        val agent = binding?.userAgent ?: baseAgent()
        if (agent.length > 2048 || runCatching { okhttp3.Headers.headersOf("User-Agent", agent) }.isFailure) {
            return unsupported(mihon.desktop.network.SourceBrowserContextFailure.InvalidHeaders)
        }
        val revoked = java.util.concurrent.atomic.AtomicBoolean()
        val policy = browserPolicy(sourceId)
        val systemSnapshot = if (policy.mode == GlobalNetworkMode.SYSTEM) {
            (systemProxySelector as? SystemBrowserProxySelector)?.browserSnapshot(target.toUri())
                ?: return unsupported(mihon.desktop.network.SourceBrowserContextFailure.SystemProxyUnsupported)
        } else {
            null
        }
        val route = when (policy.mode) {
            GlobalNetworkMode.DIRECT -> mihon.desktop.network.SourceBrowserRoute.Direct
            GlobalNetworkMode.SYSTEM -> {
                val snapshot = checkNotNull(systemSnapshot)
                val proxy = snapshot.proxy
                when {
                    proxy.type() == Proxy.Type.DIRECT -> mihon.desktop.network.SourceBrowserRoute.Direct
                    proxy.type() == Proxy.Type.SOCKS || snapshot.bypassHosts.isNotEmpty() ->
                        mihon.desktop.network.SourceBrowserRoute.WindowsSystemProxy(proxy, snapshot.bypassHosts)
                    else -> {
                        val address = proxy.address() as InetSocketAddress
                        mihon.desktop.network.SourceBrowserRoute.HttpProxy(address.hostString, address.port)
                    }
                }
            }
            GlobalNetworkMode.MANUAL -> {
                val proxy = policy.proxy
                    ?: return unsupported(mihon.desktop.network.SourceBrowserContextFailure.SourceClientUnsupported)
                if (proxy.type != Proxy.Type.HTTP) {
                    return unsupported(mihon.desktop.network.SourceBrowserContextFailure.SocksUnsupported)
                }
                mihon.desktop.network.SourceBrowserRoute.HttpProxy(proxy.host, proxy.port)
            }
        }
        return mihon.desktop.network.SourceBrowserContextResult.Ready(
            mihon.desktop.network.SourceBrowserNetworkContext(
                agent,
                browserHeaders.newBuilder().removeAll("User-Agent").build(),
                setOf(headerOrigin.newBuilder().encodedPath("/").query(null).fragment(null).build()),
                route,
                isCurrent = {
                    val valid = !revoked.get() && browserPolicy(sourceId) == policy && cookieManagerCurrent() &&
                        systemSnapshot?.isCurrent() != false && (
                            bindingSnapshot == null || runCatching {
                                val now = cookieJar.requestBindingSnapshot(target)
                                val selected = selection(now)
                                now.epoch == bindingSnapshot.epoch && selected?.identity === binding?.identity &&
                                    (selected?.userAgent ?: baseAgent()) == agent
                            }.getOrDefault(false)
                            )
                    if (!valid) revoked.set(true)
                    valid
                },
                isolatedBrowse = isolatedBrowse,
                cookieHosts = cookieHosts,
            ),
        )
    }

    private data class BrowserPolicy(
        val owner: String?,
        val pluginMode: PluginNetworkMode?,
        val mode: GlobalNetworkMode,
        val proxy: DesktopProxyRuntimeConfig?,
    )

    internal suspend fun bindBrowserUserAgent(
        url: okhttp3.HttpUrl,
        userAgent: String,
        base: eu.kanade.tachiyomi.network.CookieSnapshot,
        web: eu.kanade.tachiyomi.network.CookieSnapshot,
        target: eu.kanade.tachiyomi.network.CookieSnapshot,
        isCurrent: () -> Boolean,
    ): Boolean = challengeManager?.bindBrowserCredential(url, userAgent, base, web, target) {
        val current = cookieJar.snapshot(target.scope)
        isCurrent() && current.revision == target.revision && current.epoch == target.epoch
    } ?: true

    private fun browserPolicy(sourceId: Long): BrowserPolicy {
        val owner = sourceOwner(sourceId)
        val mode = owner?.let { appPreferences?.pluginNetworkMode(it)?.get() }
        return when (mode) {
            PluginNetworkMode.DIRECT -> BrowserPolicy(owner, mode, GlobalNetworkMode.DIRECT, null)
            PluginNetworkMode.SYSTEM -> BrowserPolicy(owner, mode, GlobalNetworkMode.SYSTEM, null)
            PluginNetworkMode.MANUAL -> BrowserPolicy(
                owner,
                mode,
                GlobalNetworkMode.MANUAL,
                appPreferences?.pluginProxyRuntimeConfig(checkNotNull(owner)),
            )
            else -> BrowserPolicy(owner, mode, activeGlobalMode, activeGlobalProxy)
        }
    }

    internal fun clientForCurrentExtension(): OkHttpClient =
        extensionNetworkContext.currentPackage()?.let(::clientForPlugin) ?: client

    private fun clientForPlugin(packageName: String): OkHttpClient {
        val preferences = appPreferences ?: return client
        return pluginClients.computeIfAbsent(packageName) {
            val connectionPool = ConnectionPool()
            val policy = PluginRoutingPolicy(
                packageName = packageName,
                preferences = preferences,
                globalMode = activeGlobalMode,
                globalProxy = activeGlobalProxy,
                systemProxySelector = systemProxySelector,
            )
            client.newBuilder()
                .proxy(null)
                .proxySelector(PluginRoutingProxySelector(policy))
                .connectionPool(connectionPool)
                .addInterceptor(PluginPolicyRefreshInterceptor(policy, connectionPool))
                .addNetworkInterceptor(PluginDomainObservationInterceptor(packageName, preferences))
                .eventListenerFactory { call ->
                    SourceQueryVerification.track(call.request())
                    routeMonitor.listener(packageName, cookieObservation)
                }
                .build()
        }
    }

    override fun pluginNetworkSupport(sources: List<Source>): DesktopPluginNetworkSupport {
        val clients = sources.mapNotNull { source ->
            val packageName = sourceOwner(source.id) ?: return@mapNotNull null
            sourceClient(source)?.let { packageName to it }
        }
        if (clients.isEmpty()) return DesktopPluginNetworkSupport.UNKNOWN
        val fullyManaged = clients.count { (packageName, sourceClient) ->
            sourceClient.hasCompletePluginNetworkChain(packageName)
        }
        val partlyManaged = clients.count { (packageName, sourceClient) ->
            sourceClient.hasAnyPluginNetworkChain(packageName)
        }
        return when {
            fullyManaged == clients.size -> DesktopPluginNetworkSupport.FULL
            partlyManaged > 0 -> DesktopPluginNetworkSupport.PARTIAL
            else -> DesktopPluginNetworkSupport.UNKNOWN
        }
    }

    override fun pluginEffectiveRoute(packageName: String): String {
        routeObservations.value.lastOrNull { it.scope == packageName }?.let { route ->
            return "${route.proxyType.name}${route.proxyAddress?.let { " $it" }.orEmpty()}"
        }
        val preferences = appPreferences ?: return activeGlobalRouteLabel()
        return when (preferences.pluginNetworkMode(packageName).get()) {
            PluginNetworkMode.INHERIT_GLOBAL -> activeGlobalRouteLabel()
            PluginNetworkMode.SYSTEM -> "SYSTEM (per destination)"
            PluginNetworkMode.DIRECT -> "DIRECT"
            PluginNetworkMode.MANUAL -> preferences.pluginProxyRuntimeConfig(packageName)?.let {
                "${it.type.name} ${it.host}:${it.port}"
            } ?: "INVALID MANUAL PROXY"
        }
    }

    override suspend fun testConnection(url: String, sourceId: Long?): DesktopConnectionTestResult =
        withContext(Dispatchers.IO) {
            val parsed = url.toHttpUrlOrNull()
                ?: return@withContext DesktopConnectionTestResult("", null, null, "Invalid URL")
            val scope = sourceId?.let(sourceOwner) ?: GlobalScope
            val applicationClient = sourceId?.let(::clientForSource) ?: client
            val request = okhttp3.Request.Builder().url(parsed).head().build()
            val firstAttempt = applicationClient
                .newBuilder()
                .callTimeout(connectionTestTimeoutMillis, TimeUnit.MILLISECONDS)
                .build()
            try {
                firstAttempt.newCall(request).execute().use { response ->
                    return@withContext response.toConnectionTestResult(parsed.host, scope)
                }
            } catch (error: Exception) {
                if (!error.isTransientConnectionTimeout()) {
                    return@withContext failedConnectionTestResult(parsed.host, scope, error)
                }
            }

            val isolatedDispatcher = Dispatcher()
            val isolatedPool = ConnectionPool()
            val retryClient = applicationClient.newBuilder()
                .dispatcher(isolatedDispatcher)
                .connectionPool(isolatedPool)
                .callTimeout(connectionTestTimeoutMillis, TimeUnit.MILLISECONDS)
                .build()
            try {
                retryClient.newCall(request).execute().use { response ->
                    response.toConnectionTestResult(parsed.host, scope)
                }
            } catch (error: Exception) {
                failedConnectionTestResult(parsed.host, scope, error)
            } finally {
                isolatedPool.evictAll()
                isolatedDispatcher.executorService.shutdown()
            }
        }

    private fun okhttp3.Response.toConnectionTestResult(host: String, scope: String) =
        DesktopConnectionTestResult(
            host = host,
            statusCode = code,
            route = routeObservations.value.lastOrNull { it.scope == scope && it.host == host },
            error = null,
        )

    private fun failedConnectionTestResult(host: String, scope: String, error: Exception) =
        DesktopConnectionTestResult(
            host = host,
            statusCode = null,
            route = routeObservations.value.lastOrNull { it.scope == scope && it.host == host },
            error = error.message ?: error.javaClass.simpleName,
        )

    override fun clearCookies(sources: List<Source>): Int {
        val domains = sources
            .filterIsInstance<HttpSource>()
            .mapNotNull { runCatching { URI(it.baseUrl).host }.getOrNull() }
            .toSet()
        return cookieJar.clearDomains(domains)
    }

    override fun importCloudflareCookie(
        domain: String,
        value: String,
    ): DesktopCloudflareCookieImportResult = when (val validated = validateCloudflareCookieInput(domain, value)) {
        CookieImportResult.InvalidDomain -> DesktopCloudflareCookieImportResult.InvalidDomain
        CookieImportResult.InvalidValue -> DesktopCloudflareCookieImportResult.InvalidValue
        is CookieImportResult.Valid -> {
            val url = "https://${validated.domain}".toHttpUrlOrNull()
                ?: return DesktopCloudflareCookieImportResult.DomainParseFailed
            cookieJar.addManual(url, CF_CLEARANCE_COOKIE_NAME, validated.value)
            DesktopCloudflareCookieImportResult.Imported(url.host)
        }
    }

    override fun clearCookies() = cookieJar.clear()

    override fun close() {
        sourceSessionApplier.close()
        cookieManagerBinding?.close()
        cookieManagerBinding = null
        pluginClients.values.map { it.connectionPool }.distinct().forEach(ConnectionPool::evictAll)
        pluginClients.clear()
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        client.cache?.close()
        if (client !== baseClient) {
            baseClient.dispatcher.cancelAll()
            baseClient.dispatcher.executorService.shutdown()
            baseClient.connectionPool.evictAll()
            baseClient.cache?.close()
        }
    }

    private fun defaultUserAgentProvider(): String = DEFAULT_DESKTOP_HTTP_AGENT

    private fun activeGlobalRouteLabel(): String = when (activeGlobalMode) {
        GlobalNetworkMode.SYSTEM -> "SYSTEM (per destination)"
        GlobalNetworkMode.DIRECT -> "DIRECT"
        GlobalNetworkMode.MANUAL -> activeGlobalProxy?.let { "${it.type.name} ${it.host}:${it.port}" }
            ?: "INVALID MANUAL PROXY"
    }

    private fun sourceClient(source: Source): OkHttpClient? = when (source) {
        is HttpSource -> runCatching { source.client }.getOrNull()
        else -> runCatching {
            source.javaClass.methods
                .firstOrNull { it.name == "getClient" && it.parameterCount == 0 }
                ?.invoke(source) as? OkHttpClient
        }.getOrNull()
    }

    private fun OkHttpClient.hasCompletePluginNetworkChain(packageName: String): Boolean =
        (proxySelector as? PluginRoutingProxySelector)?.packageName == packageName &&
            interceptors.any { it is PluginPolicyRefreshInterceptor && it.packageName == packageName } &&
            networkInterceptors.any { it is PluginDomainObservationInterceptor && it.packageName == packageName }

    private fun OkHttpClient.hasAnyPluginNetworkChain(packageName: String): Boolean =
        (proxySelector as? PluginRoutingProxySelector)?.packageName == packageName ||
            interceptors.any { it is PluginPolicyRefreshInterceptor && it.packageName == packageName } ||
            networkInterceptors.any { it is PluginDomainObservationInterceptor && it.packageName == packageName }

    private data class PluginPolicySnapshot(
        val mode: PluginNetworkMode,
        val manualProxy: DesktopProxyRuntimeConfig?,
    )

    private class PluginRoutingPolicy(
        val packageName: String,
        private val preferences: DesktopAppPreferences,
        private val globalMode: GlobalNetworkMode,
        private val globalProxy: DesktopProxyRuntimeConfig?,
        private val systemProxySelector: ProxySelector,
    ) {
        fun snapshot(): PluginPolicySnapshot {
            val mode = preferences.pluginNetworkMode(packageName).get()
            return PluginPolicySnapshot(
                mode = mode,
                manualProxy = preferences.pluginProxyRuntimeConfig(packageName).takeIf {
                    mode == PluginNetworkMode.MANUAL
                },
            )
        }

        fun select(uri: URI): List<Proxy> {
            val current = snapshot()
            return when (current.mode) {
                PluginNetworkMode.INHERIT_GLOBAL -> selectGlobal(uri)
                PluginNetworkMode.SYSTEM -> systemProxySelector.select(uri)
                PluginNetworkMode.DIRECT -> listOf(Proxy.NO_PROXY)
                PluginNetworkMode.MANUAL -> listOf(current.manualProxy.toProxyOrInvalid())
            }
        }

        fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) {
            val mode = snapshot().mode
            if (mode == PluginNetworkMode.SYSTEM || (mode == PluginNetworkMode.INHERIT_GLOBAL && globalMode == GlobalNetworkMode.SYSTEM)) {
                systemProxySelector.connectFailed(uri, address, failure)
            }
        }

        private fun selectGlobal(uri: URI): List<Proxy> = when (globalMode) {
            GlobalNetworkMode.SYSTEM -> systemProxySelector.select(uri)
            GlobalNetworkMode.DIRECT -> listOf(Proxy.NO_PROXY)
            GlobalNetworkMode.MANUAL -> listOf(globalProxy.toProxyOrInvalid())
        }

        private fun DesktopProxyRuntimeConfig?.toProxyOrInvalid(): Proxy = this?.let {
            Proxy(it.type, InetSocketAddress(it.host, it.port))
        } ?: InvalidManualProxy
    }

    private class PluginRoutingProxySelector(
        private val policy: PluginRoutingPolicy,
    ) : ProxySelector() {
        val packageName: String get() = policy.packageName

        override fun select(uri: URI): List<Proxy> = policy.select(uri)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) =
            policy.connectFailed(uri, sa, ioe)
    }

    private class PluginPolicyRefreshInterceptor(
        private val policy: PluginRoutingPolicy,
        private val connectionPool: ConnectionPool,
    ) : Interceptor {
        val packageName: String get() = policy.packageName

        @Volatile
        private var previousPolicy: PluginPolicySnapshot? = null

        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val current = policy.snapshot()
            if (current != previousPolicy) {
                synchronized(this) {
                    if (current != previousPolicy) {
                        if (previousPolicy != null) connectionPool.evictAll()
                        previousPolicy = current
                    }
                }
            }
            val request = chain.request().newBuilder()
                .tag(DesktopRequestingExtension::class.java, DesktopRequestingExtension(packageName))
                .build()
            return chain.proceed(request)
        }
    }

    private class PluginDomainObservationInterceptor(
        val packageName: String,
        private val preferences: DesktopAppPreferences,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val host = chain.request().url.host
            val domainPreference = preferences.pluginObservedDomains(packageName)
            synchronized(domainPreference) {
                val current = domainPreference.get()
                if (host !in current) {
                    domainPreference.set((current + host).sorted().take(MaxObservedDomains).toSet())
                }
            }
            return chain.proceed(chain.request())
        }
    }

    private companion object {
        const val GlobalScope = "mihon-global"
        const val MaxObservedDomains = 256

        val InvalidManualProxy = Proxy(
            Proxy.Type.HTTP,
            InetSocketAddress.createUnresolved("invalid-manual-proxy.mihon.invalid", 9),
        )

    }
}

private fun Exception.isTransientConnectionTimeout(): Boolean =
    this is SocketTimeoutException ||
        (this is InterruptedIOException && message.orEmpty().contains("timeout", ignoreCase = true))

internal fun desktopSystemProxySelector(): ProxySelector {
    System.setProperty("java.net.useSystemProxies", "true")
    val fallback = ProxySelector.getDefault() ?: object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }
    return when (OperatingSystem.detect()) {
        OperatingSystem.WINDOWS -> WindowsSystemProxySelector(fallback)
        OperatingSystem.MACOS -> MacSystemProxySelector(fallback)
        else -> fallback
    }
}

private class DesktopRouteMonitor {
    private val mutableObservations = MutableStateFlow<List<DesktopRouteObservation>>(emptyList())
    val observations: StateFlow<List<DesktopRouteObservation>> = mutableObservations.asStateFlow()

    fun listener(scope: String, cookies: DesktopCookieHttpObservation): EventListener = object : EventListener() {
        override fun cacheHit(call: Call, response: okhttp3.Response) {
            cookies.cacheHit(call, response)
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            val route = connection.route()
            val observation = DesktopRouteObservation(
                scope = scope,
                host = route.address.url.host,
                proxyType = route.proxy.type(),
                proxyAddress = route.proxy.address()?.toString(),
                observedAtMillis = System.currentTimeMillis(),
            )
            synchronized(mutableObservations) {
                mutableObservations.value = (mutableObservations.value + observation).takeLast(MaxRouteObservations)
            }
        }
    }

    private companion object {
        const val MaxRouteObservations = 100
    }
}
