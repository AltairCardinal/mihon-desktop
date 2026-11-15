package mihon.desktop.network

import okhttp3.Headers
import okhttp3.HttpUrl

sealed interface SourceBrowserRoute {
    data object Direct : SourceBrowserRoute
    data object System : SourceBrowserRoute
    data class HttpProxy(val host: String, val port: Int) : SourceBrowserRoute {
        override fun toString(): String = "HttpProxy(<redacted>)"
    }
}

class SourceBrowserNetworkContext(
    val userAgent: String,
    val headers: Headers,
    val allowedOrigins: Set<HttpUrl>,
    val route: SourceBrowserRoute,
    val isCurrent: () -> Boolean = { true },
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

enum class SourceBrowserOpenFailure { NetworkContextUnsupported, RuntimeMissing, Unavailable, Busy, InvalidSource }

class SourceBrowserOpenException(val reason: SourceBrowserOpenFailure) :
    IllegalStateException("Source browser unavailable")

sealed interface SourceBrowserContextResult {
    data class Ready(val context: SourceBrowserNetworkContext) : SourceBrowserContextResult
    data class Unsupported(val reason: SourceBrowserContextFailure) : SourceBrowserContextResult
}
