package eu.kanade.tachiyomi.network.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.AndroidCookieWebViewReleases
import eu.kanade.tachiyomi.util.system.isOutdated
import eu.kanade.tachiyomi.util.system.toast
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.IOException
import java.util.concurrent.CountDownLatch

class CloudflareInterceptor(
    private val context: Context,
    private val cookieManager: AndroidCookieJar,
    defaultUserAgentProvider: () -> String,
) : WebViewInterceptor(context, defaultUserAgentProvider) {

    private val executor = ContextCompat.getMainExecutor(context)

    override fun shouldIntercept(response: Response): Boolean {
        // Check if Cloudflare anti-bot is on
        return if (response.code in ERROR_CODES && response.header("Server") in SERVER_CHECK) {
            val document = Jsoup.parse(
                response.peekBody(Long.MAX_VALUE).string(),
                response.request.url.toString(),
            )

            // solve with webview only on captcha, not on geo block
            document.getElementById("challenge-error-title") != null ||
                document.getElementById("challenge-error-text") != null
        } else {
            false
        }
    }

    override fun intercept(
        chain: Interceptor.Chain,
        request: Request,
        response: Response,
    ): Response {
        try {
            response.close()
            val profile = AndroidCookieSessions.browserProfileForCall(chain.call(), request.url.host)
                ?: throw CloudflareBypassException()
            resolveWithWebView(request, profile)

            return chain.proceed(request)
        }
        // Because OkHttp's enqueue only handles IOExceptions, wrap the exception so that
        // we don't crash the entire app
        catch (e: CloudflareBypassException) {
            throw IOException(context.stringResource(MR.strings.information_cloudflare_bypass_failure), e)
        } catch (e: Exception) {
            throw IOException(e)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun resolveWithWebView(originalRequest: Request, profile: AndroidCookieSessions.BrowserProfile) {
        val cookieVisit = AndroidCookieChanges.openWebView(originalRequest.url, profile)
        // We need to lock this thread until the WebView finds the challenge solution url, because
        // OkHttp doesn't support asynchronous interceptors.
        val latch = CountDownLatch(1)

        var webview: WebView? = null

        var challengeFound = false
        var cloudflareBypassed = false
        var isWebViewOutdated = false

        val origRequestUrl = originalRequest.url.toString()
        val headers = parseHeaders(originalRequest.headers)

        executor.execute {
            try {
                val owned = WebView(context).also { webview = it }
                check(profile.bind(owned)) { "Cookie recovery is pending" }
                configureWebView(owned, originalRequest)
                val oldCookie = cookieManager.expireBrowserCookie(originalRequest.url, profile, CLEARANCE_COOKIE)

                owned.webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        url?.toHttpUrlOrNull()?.let { AndroidCookieChanges.webViewNavigation(cookieVisit, it) }
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        fun isCloudFlareBypassed(): Boolean {
                            return cookieManager.readBrowserCookies(originalRequest.url, profile)
                                .firstOrNull { it.name == CLEARANCE_COOKIE }
                                .let { it != null && it != oldCookie }
                        }

                        if (isCloudFlareBypassed()) {
                            cloudflareBypassed = true
                            latch.countDown()
                        }

                        if (url == origRequestUrl && !challengeFound) {
                            // The first request didn't return the challenge, abort.
                            latch.countDown()
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            if (errorResponse?.statusCode in ERROR_CODES) {
                                // Found the Cloudflare challenge page.
                                challengeFound = true
                            } else {
                                // Unlock thread, the challenge wasn't found.
                                latch.countDown()
                            }
                        }
                    }
                }

                owned.loadUrl(origRequestUrl, headers)
            } catch (_: RuntimeException) {
                latch.countDown()
            }
        }

        try {
            latch.awaitFor30Seconds()
        } finally {
            executor.execute {
                try {
                    if (!cloudflareBypassed) isWebViewOutdated = webview?.isOutdated() == true
                } catch (_: RuntimeException) {
                    // Capability probing must not prevent native owner cleanup.
                } finally {
                    fun returned() {
                        AndroidCookieChanges.returnFromWebView(cookieVisit)
                        profile.release()
                    }
                    val owned = webview
                    if (owned == null) {
                        returned()
                    } else {
                        AndroidCookieWebViewReleases.release(owned, ::returned)
                    }
                }
            }
        }

        // Throw exception if we failed to bypass Cloudflare
        if (!cloudflareBypassed) {
            // Prompt user to update WebView if it seems too outdated
            if (isWebViewOutdated) {
                context.toast(MR.strings.information_webview_outdated, Toast.LENGTH_LONG)
            }

            throw CloudflareBypassException()
        }
    }
}

private val ERROR_CODES = listOf(403, 503)
private val SERVER_CHECK = arrayOf("cloudflare-nginx", "cloudflare")
private const val CLEARANCE_COOKIE = "cf_clearance"

private class CloudflareBypassException : Exception()
