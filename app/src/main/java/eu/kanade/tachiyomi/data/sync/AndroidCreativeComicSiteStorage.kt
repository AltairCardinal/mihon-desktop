package eu.kanade.tachiyomi.data.sync

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.util.Log
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.util.system.WebViewUtil
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Fixed default-profile primitive, called only by the owner of the durable CCC clear intent and request gate.
 * It never navigates to the site or changes process-wide proxy/Worker settings. Existing Workers and other
 * WebViews remain outside this instance's network policy; the caller must own cold-start browser admission.
 * Fresh-owner readback verifies visibility, not a public API guarantee of localStorage disk fsync.
 */
internal object AndroidCreativeComicSiteStorage {
    internal interface ReadProfile {
        fun bind(view: WebView): Boolean
        fun verify(view: WebView): Boolean
    }

    internal sealed interface ReadResult {
        class Value internal constructor(val value: String, private val lease: () -> Boolean) : ReadResult {
            fun isCurrent(): Boolean = try {
                lease()
            } catch (_: Exception) {
                false
            }

            override fun toString(): String = "CreativeComicAccessToken(<redacted>)"
        }

        data object Absent : ReadResult
        data object Unavailable : ReadResult
    }

    /** Default-profile baseline only; a safe return transaction must capture an isolated candidate profile. */
    suspend fun readAccessToken(context: Context, isCurrent: () -> Boolean): ReadResult =
        readToken(context, null, null, isCurrent)

    suspend fun readAccessToken(
        context: Context,
        profile: ReadProfile,
        release: ((WebView) -> Boolean)? = null,
        isCurrent: () -> Boolean,
    ): ReadResult = readToken(context, profile, release, isCurrent)

    private suspend fun readToken(
        context: Context,
        profile: ReadProfile?,
        release: ((WebView) -> Boolean)?,
        isCurrent: () -> Boolean,
    ): ReadResult {
        if (!WebViewUtil.storageAccessible) return ReadResult.Unavailable
        return try {
            val result = withTimeoutOrNull(10_000) {
                withContext(Dispatchers.Main.immediate) {
                    if (!isCurrent()) return@withContext ReadResult.Unavailable
                    val owner = Document(context.applicationContext, isCurrent, profile)
                    var captured: ReadResult = ReadResult.Unavailable
                    var cleaned = false
                    try {
                        if (owner.configure() && owner.load()) captured = owner.readAccessToken()
                    } finally {
                        cleaned = withContext(NonCancellable + Dispatchers.Main.immediate) { owner.close(release) }
                    }
                    if (cleaned && owner.completionCurrent()) captured else ReadResult.Unavailable
                }
            } ?: ReadResult.Unavailable
            currentCoroutineContext().ensureActive()
            if (isCurrent()) result else ReadResult.Unavailable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ReadResult.Unavailable
        }
    }

    private const val ORIGIN = "https://www.creative-comic.tw/"
    private const val MARKER_ID = "mihon-ccc-storage-document"
    private const val KEY_ARRAY = "['accessToken','refreshToken','userId','isTaskSign']"
    private const val MAX_TOKEN_BYTES = 8192
    private const val MAX_READ_REPLY_CHARS = 65_536
    private val keys = listOf("accessToken", "refreshToken", "userId", "isTaskSign")

    suspend fun clear(
        context: Context,
        authorizeWrite: ((() -> Unit) -> Boolean)? = null,
        isCurrent: () -> Boolean,
    ): Boolean {
        if (!WebViewUtil.storageAccessible) return false
        return try {
            val cleared = withTimeoutOrNull(10_000) {
                operate(context.applicationContext, isCurrent, delete = true, authorizeWrite) &&
                    operate(context.applicationContext, isCurrent, delete = false)
            } ?: false
            currentCoroutineContext().ensureActive()
            cleared && isCurrent()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun operate(
        context: Context,
        current: () -> Boolean,
        delete: Boolean,
        authorizeWrite: ((() -> Unit) -> Boolean)? = null,
    ): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (!current()) return@withContext false
            val owner = Document(context, current)
            var accepted = false
            var cleaned = false
            try {
                if (owner.configure() && owner.load()) {
                    var valid = true
                    if (delete) {
                        for (key in keys) {
                            val quoted = JSONObject.quote(key)
                            if (!owner.evaluate(
                                    "localStorage.removeItem($quoted); return localStorage.getItem($quoted) === null;",
                                    authorizeWrite,
                                )
                            ) {
                                valid = false
                                break
                            }
                        }
                    }
                    accepted = valid && owner.evaluate(
                        "return $KEY_ARRAY.every(key => localStorage.getItem(key) === null);",
                    )
                }
            } finally {
                // No renderer, network, or JavaScript acknowledgement is awaited during destruction.
                cleaned = withContext(NonCancellable + Dispatchers.Main.immediate) { owner.close() }
            }
            accepted && cleaned && owner.completionCurrent()
        }

    private class Document(
        context: Context,
        private val isCurrent: () -> Boolean,
        private val readProfile: ReadProfile? = null,
    ) {
        private val view = WebView(context)
        private val nonce = UUID.randomUUID().toString()
        private val admittedDocument = AtomicBoolean()
        private val csp = "default-src 'none'; script-src 'none'; connect-src 'none'; " +
            "frame-src 'none'; form-action 'none'; base-uri 'none'"
        private val document = "<!doctype html><html><head><meta http-equiv=\"Content-Security-Policy\" " +
            "content=\"$csp\"><meta id=\"$MARKER_ID\" content=\"$nonce\"></head><body></body></html>"
        private val active = AtomicBoolean(true)
        private val failed = AtomicBoolean()
        private val waiting = AtomicReference<CancellableContinuation<Boolean>?>()
        private val waitingRead = AtomicReference<CancellableContinuation<ReadResult>?>()
        private var started = false
        private var finished = false

        private fun complete(value: Boolean) {
            waiting.getAndSet(null)?.let { if (it.isActive) it.resume(value) }
        }

        private fun fail(stage: String) {
            if (failed.compareAndSet(false, true)) Log.w("CccSiteStorage", "Offline document rejected at $stage")
            complete(false)
            completeRead(ReadResult.Unavailable)
        }

        private fun completeRead(result: ReadResult) {
            waitingRead.getAndSet(null)?.let { if (it.isActive) it.resume(result) }
        }

        private fun callerCurrent(): Boolean = try {
            isCurrent()
        } catch (_: Exception) {
            false
        }

        private fun current(): Boolean = active.get() && !failed.get() && callerCurrent()

        fun completionCurrent(): Boolean = !failed.get() && callerCurrent()

        private fun nativeLocationMatches(): Boolean = try {
            view.url == ORIGIN
        } catch (_: Exception) {
            failed.set(true)
            false
        }

        private fun profileMatches(): Boolean = try {
            if (readProfile == null) {
                AndroidCookieSessions.isDefaultNativeProfile(view)
            } else {
                !AndroidCookieSessions.isDefaultNativeProfile(view) && readProfile.verify(view)
            }
        } catch (_: Exception) {
            false
        }

        private fun currentDocument(): Boolean = current() && finished && nativeLocationMatches() && profileMatches()

        // Only native fixed expressions execute; document CSP denies page scripts.
        @SuppressLint("SetJavaScriptEnabled")
        fun configure(): Boolean {
            if (!current()) return false
            // Binding must precede all profile inspection, and a named request may never read default storage.
            if ((readProfile != null && !readProfile.bind(view)) || !profileMatches()) {
                return false
            }
            with(view.settings) {
                javaScriptEnabled = true
                domStorageEnabled = true
                blockNetworkLoads = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                loadsImagesAutomatically = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageStarted(peer: WebView, url: String?, favicon: Bitmap?) {
                    if (peer !== view || url != ORIGIN || started ||
                        finished
                    ) {
                        fail("navigation start")
                    } else {
                        started = true
                    }
                }

                override fun onPageFinished(peer: WebView, url: String?) {
                    if (peer !== view || url != ORIGIN || !nativeLocationMatches() || finished || !current()) {
                        fail(
                            "navigation finish (callback: ${url == ORIGIN}, view: ${nativeLocationMatches()}, " +
                                "first: ${!finished}, current: ${current()})",
                        )
                    } else {
                        // loadDataWithBaseURL need not emit onPageStarted on every supported provider.
                        finished = true
                        complete(true)
                    }
                }

                override fun shouldOverrideUrlLoading(peer: WebView, request: WebResourceRequest): Boolean {
                    fail("navigation")
                    return true
                }

                @Deprecated("Compatibility callback")
                override fun shouldOverrideUrlLoading(peer: WebView, url: String?): Boolean {
                    fail("navigation")
                    return true
                }

                override fun shouldInterceptRequest(
                    peer: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? {
                    // loadDataWithBaseURL builds a local data request. Only that document can pass.
                    // The exact committed origin and the private marker are checked before any storage access.
                    if (peer === view && request.isForMainFrame && !request.isRedirect &&
                        request.method == "GET" && request.url.scheme == "data" &&
                        current() && admittedDocument.compareAndSet(false, true)
                    ) {
                        return null
                    }
                    return denied()
                }

                @Deprecated("Compatibility callback")
                override fun shouldInterceptRequest(peer: WebView, url: String?): WebResourceResponse = denied()

                override fun onReceivedError(
                    peer: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (request.isForMainFrame) fail("document load")
                }

                override fun onReceivedHttpError(
                    peer: WebView,
                    request: WebResourceRequest,
                    response: WebResourceResponse,
                ) {
                    if (request.isForMainFrame) fail("document HTTP")
                }

                override fun onReceivedSslError(peer: WebView, handler: SslErrorHandler, error: SslError) {
                    handler.cancel()
                    fail("TLS")
                }

                override fun onRenderProcessGone(peer: WebView, detail: RenderProcessGoneDetail): Boolean {
                    fail("navigation")
                    return true
                }
            }
            return current()
        }

        // Resource attempts cannot leave this view. A denied optional asset does not replace the main document.
        private fun denied(): WebResourceResponse = WebResourceResponse(
            "text/plain",
            "UTF-8",
            403,
            "Forbidden",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(byteArrayOf()),
        )

        suspend fun load(): Boolean = suspendCancellableCoroutine { continuation ->
            waiting.set(continuation)
            continuation.invokeOnCancellation { active.set(false) }
            if (!current()) {
                complete(false)
            } else {
                view.loadDataWithBaseURL(ORIGIN, document, "text/html", "UTF-8", ORIGIN)
            }
        }

        suspend fun evaluate(body: String, authorizeWrite: ((() -> Unit) -> Boolean)? = null): Boolean =
            suspendCancellableCoroutine { continuation ->
                waiting.set(continuation)
                continuation.invokeOnCancellation { active.set(false) }
                if (!currentDocument()) {
                    complete(false)
                } else {
                    val script = "(() => { const marker = document.getElementById('$MARKER_ID');" +
                        "if (top !== self || location.origin !== 'https://www.creative-comic.tw' || " +
                        "!marker || marker.content !== '$nonce') return false; $body })()"
                    val submit: () -> Unit = {
                        view.evaluateJavascript(script) { result ->
                            if (waiting.compareAndSet(continuation, null) && continuation.isActive) {
                                val verified = currentDocument() && result == "true"
                                if (!verified) fail("script verification")
                                continuation.resume(verified)
                            }
                        }
                    }
                    if (authorizeWrite == null) {
                        submit()
                    } else if (!authorizeWrite(submit)) {
                        complete(false)
                    }
                }
            }

        suspend fun readAccessToken(): ReadResult = suspendCancellableCoroutine { continuation ->
            waitingRead.set(continuation)
            continuation.invokeOnCancellation { active.set(false) }
            if (!currentDocument()) {
                completeRead(ReadResult.Unavailable)
            } else {
                val script = "(() => { const marker = document.getElementById('$MARKER_ID');" +
                    "if (top !== self || location.origin !== 'https://www.creative-comic.tw' || " +
                    "!marker || marker.content !== '$nonce') return JSON.stringify(['unavailable']);" +
                    "const value = localStorage.getItem('accessToken');" +
                    "if (value === null) return JSON.stringify(['absent']);" +
                    "if (value.length < 1 || value.length > $MAX_TOKEN_BYTES || " +
                    "/[\\u0000-\\u001f\\u007f-\\u009f]/.test(value)) return JSON.stringify(['unavailable']);" +
                    "return JSON.stringify(['value',value]); })()"
                view.evaluateJavascript(script) { raw ->
                    if (waitingRead.compareAndSet(continuation, null) && continuation.isActive) {
                        val result = try {
                            if (!currentDocument() || raw == null || raw.length > MAX_READ_REPLY_CHARS) {
                                ReadResult.Unavailable
                            } else {
                                val encoded = JSONTokener(raw).nextValue() as? String
                                val reply = encoded?.let(::JSONArray)
                                when {
                                    reply?.length() == 1 && reply.get(0) == "absent" -> ReadResult.Absent
                                    reply?.length() == 2 && reply.get(0) == "value" -> {
                                        val value = reply.get(1) as? String
                                        if (value != null && value.length in 1..MAX_TOKEN_BYTES &&
                                            value.encodeToByteArray().size <= MAX_TOKEN_BYTES &&
                                            value.none(Char::isISOControl)
                                        ) {
                                            ReadResult.Value(value, isCurrent)
                                        } else {
                                            ReadResult.Unavailable
                                        }
                                    }
                                    else -> ReadResult.Unavailable
                                }
                            }
                        } catch (_: Exception) {
                            ReadResult.Unavailable
                        }
                        continuation.resume(result)
                    }
                }
            }
        }

        fun close(release: ((WebView) -> Boolean)? = null): Boolean {
            active.set(false)
            complete(false)
            completeRead(ReadResult.Unavailable)
            if (release != null) return release(view)
            var clean = true
            try {
                view.stopLoading()
            } catch (_: Exception) {
                clean = false
            }
            try {
                view.destroy()
            } catch (_: Exception) {
                clean = false
            }
            return clean
        }
    }
}
