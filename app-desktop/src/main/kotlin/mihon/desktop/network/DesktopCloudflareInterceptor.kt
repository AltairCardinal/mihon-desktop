package mihon.desktop.network

import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.Jsoup
import tachiyomi.domain.source.service.SourceLoginRequest
import tachiyomi.domain.source.service.SourceVerificationChallengeException
import tachiyomi.i18n.session.SourceSessionMR
import java.io.IOException
import java.util.concurrent.TimeUnit

class CloudflareInterceptor(
    private val challengeManager: CloudflareChallengeManager,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val explicitCookieHeaders = originalRequest.headers("Cookie")
        val requestWithCookieProvenance = if (explicitCookieHeaders.isEmpty()) {
            originalRequest
        } else {
            originalRequest.newBuilder()
                .tag(ExplicitCookieProvenance::class.java, ExplicitCookieProvenance(explicitCookieHeaders))
                .build()
        }
        val response = chain.proceed(requestWithCookieProvenance)

        if (!shouldIntercept(response)) return response

        val verificationUrl = response.request.url
        val requestingExtension = response.request.tag(DesktopRequestingExtension::class.java)?.packageName
        response.close()
        val challenge = challengeManager.publishUnlessVerificationOpened(
            SourceLoginRequest(
                url = originalRequest.url,
                requiredCookieNames = setOf(mihon.desktop.network.CF_CLEARANCE_COOKIE_NAME),
                timeoutMillis = TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS),
            ),
            verificationUrl,
            requestingExtension,
            SourceQueryVerification.owner(chain.call().request()),
        ) ?: throw SourceVerificationChallengeException()
        when (challenge.awaitTerminal()) {
            ChallengeRecoveryTerminal.Recovered -> Unit
            ChallengeRecoveryTerminal.BrowserOpened -> {
                val state = challenge.stateAfterTerminal() as ChallengeRecoveryState.BrowserOpened
                if (!state.external) throw SourceVerificationChallengeException()
                throw IOException(SourceSessionMR.strings.desktop_challenge_verification_opened_internal.localized())
            }
            else -> throw IOException("Cloudflare bypass failed or timed out")
        }

        return chain.proceed(requestWithCookieProvenance)
    }

    internal fun shouldIntercept(response: Response): Boolean {
        if (response.code !in ERROR_CODES) return false
        if (response.header("Cf-Mitigated") == "challenge") return true
        if (response.header("Server") !in SERVER_CHECK) return false

        val body = response.peekBody(Long.MAX_VALUE).string()
        val document = Jsoup.parse(body, response.request.url.toString())

        return document.getElementById("challenge-error-title") != null ||
            document.getElementById("challenge-error-text") != null
    }

    companion object {
        private val ERROR_CODES = listOf(403, 503)
        private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
        internal const val TIMEOUT_SECONDS = 120L
    }
}

typealias DesktopCloudflareInterceptor = CloudflareInterceptor

class DesktopCloudflareCredentialInterceptor(
    private val challengeManager: CloudflareChallengeManager,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        originalRequest.tag(ExplicitCookieProvenance::class.java)?.let { provenance ->
            val explicitRequest = originalRequest.newBuilder()
                .removeHeader("Cookie")
                .apply {
                    provenance.headers.forEach { addHeader("Cookie", it) }
                }
                .build()
            return chain.proceed(explicitRequest)
        }
        val solverUserAgent = challengeManager.solverUserAgentForOutboundRequest(
            originalRequest.url,
            originalRequest.headers("Cookie"),
        ) ?: return chain.proceed(originalRequest)
        return chain.proceed(
            originalRequest.newBuilder()
                .header("User-Agent", solverUserAgent)
                .build(),
        )
    }
}

internal class DesktopRequestingExtension(val packageName: String)

private class ExplicitCookieProvenance(
    val headers: List<String>,
)
