package mihon.desktop.network

import mihon.desktop.platform.matchesWindowsProxyBypass
import okhttp3.Headers
import okhttp3.HttpUrl
import java.net.Proxy

sealed interface SourceBrowserRoute {
    data object Direct : SourceBrowserRoute
    data object System : SourceBrowserRoute
    data class HttpProxy(val host: String, val port: Int) : SourceBrowserRoute {
        override fun toString(): String = "HttpProxy(<redacted>)"
    }

    data class WindowsSystemProxy(val proxy: Proxy, val bypassHosts: List<String>) : SourceBrowserRoute {
        fun proxyFor(host: String): Proxy = if (matchesWindowsProxyBypass(host, bypassHosts)) Proxy.NO_PROXY else proxy
        override fun toString(): String = "WindowsSystemProxy(<redacted>)"
    }
}

class SourceBrowserNetworkContext(
    val userAgent: String,
    val headers: Headers,
    val allowedOrigins: Set<HttpUrl>,
    val route: SourceBrowserRoute,
    val isCurrent: () -> Boolean = { true },
    internal val isolatedBrowse: Boolean = false,
    internal val cookieHosts: Set<String> = allowedOrigins.mapTo(linkedSetOf()) { it.host },
) {
    fun headersFor(url: HttpUrl): Headers = if (allowedOrigins.any {
            it.scheme == url.scheme && it.host == url.host && it.port == url.port
        }
    ) {
        headers
    } else {
        Headers.headersOf()
    }
    override fun toString(): String = "SourceBrowserNetworkContext(<redacted>)"
}

enum class SourceBrowserContextFailure {
    InvalidHeaders,
    SourceClientUnsupported,
    DohUnsupported,
    SocksUnsupported,
    SystemProxyUnsupported,
}

internal enum class SourceBrowserClientMode {
    Managed,
    BrowseWithManagedCookies,
    BrowseWithCookieManager,
    BrowseWithSiteCookies,
    BrowseWithSiteDns,
    IsolatedBrowse,
}

enum class SourceBrowserOpenFailure { NetworkContextUnsupported, RuntimeMissing, Unavailable, Busy, InvalidSource }

class SourceBrowserOpenException(val reason: SourceBrowserOpenFailure) :
    IllegalStateException("Source browser unavailable")

sealed interface SourceBrowserContextResult {
    data class Ready(val context: SourceBrowserNetworkContext) : SourceBrowserContextResult
    data class Unsupported(val reason: SourceBrowserContextFailure) : SourceBrowserContextResult
}
