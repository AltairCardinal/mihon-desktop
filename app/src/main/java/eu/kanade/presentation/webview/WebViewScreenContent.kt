package eu.kanade.presentation.webview

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Message
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.stack.mutableStateStackOf
import com.kevinnzou.web.AccompanistWebChromeClient
import com.kevinnzou.web.AccompanistWebViewClient
import com.kevinnzou.web.LoadingState
import com.kevinnzou.web.WebContent
import com.kevinnzou.web.WebView
import com.kevinnzou.web.WebViewNavigator
import com.kevinnzou.web.WebViewState
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.presentation.components.WarningBanner
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.sync.AndroidCreativeComicBrowserReturn
import eu.kanade.tachiyomi.data.sync.AndroidCreativeComicCandidate
import eu.kanade.tachiyomi.data.sync.AndroidCreativeComicClear
import eu.kanade.tachiyomi.extension.util.CreativeComicAndroidClient
import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieSessions
import eu.kanade.tachiyomi.network.AndroidCookieWebViewReleases
import eu.kanade.tachiyomi.util.system.getHtml
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import java.io.ByteArrayInputStream

class WebViewWindow(webContent: WebContent, val navigator: WebViewNavigator) {
    var state by mutableStateOf(WebViewState(webContent))
    var popupMessage: Message? = null
        private set
    var webView: WebView? = null

    constructor(popupMessage: Message, navigator: WebViewNavigator) : this(WebContent.NavigatorOnly, navigator) {
        this.popupMessage = popupMessage
    }
}

@Composable
fun WebViewScreenContent(
    onNavigateUp: () -> Unit,
    initialTitle: String?,
    url: String,
    onShare: (String) -> Unit,
    onOpenInBrowser: (String) -> Unit,
    onClearCookies: (String) -> Unit,
    headers: Map<String, String> = emptyMap(),
    onUrlChange: (String) -> Unit = {},
    nativeWebViewFactory: (Context) -> WebView = { WebView(it) },
    sourceId: Long? = null,
) {
    val context = LocalContext.current
    var returnEntry by remember(sourceId, url) {
        mutableStateOf<AndroidCreativeComicBrowserReturn.Companion.Entry?>(null)
    }
    var openAttempt by remember(sourceId, url) { mutableStateOf(0) }
    LaunchedEffect(sourceId, url, openAttempt) {
        var opened: AndroidCreativeComicBrowserReturn.Companion.Entry? = null
        try {
            returnEntry = null
            opened = try {
                AndroidCreativeComicBrowserReturn.open(context, sourceId, url)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                AndroidCreativeComicBrowserReturn.Companion.Entry(false)
            }
            returnEntry = opened
            kotlinx.coroutines.awaitCancellation()
        } finally {
            opened?.session?.cancel()
        }
    }
    val entry = returnEntry
    if (entry == null) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        return
    }
    if (entry.preparationFailed) {
        Scaffold(
            topBar = {
                AppBar(
                    title = initialTitle,
                    subtitle = url,
                    navigateUp = onNavigateUp,
                    navigationIcon = Icons.Outlined.Close,
                )
            },
        ) { contentPadding ->
            Column(Modifier.padding(contentPadding)) {
                WarningBanner(textRes = SourceSessionMR.strings.source_session_ccc_prepare_failed)
                TextButton(onClick = { openAttempt++ }) {
                    Text(stringResource(MR.strings.action_retry))
                }
            }
        }
        return
    }
    val returnedSession = entry.session
    var clearQueued by remember { mutableStateOf(false) }
    if (clearQueued) {
        WarningBanner(textRes = MR.strings.requires_app_restart)
        return
    }
    val profile = remember(url, returnedSession) {
        val target = url.toHttpUrlOrNull()
        if (returnedSession == null && CreativeComicAndroidClient.allowsBrowserUrl(
                target,
            )
        ) {
            AndroidCookieSessions.browserProfile(target?.host)
        } else {
            null
        }
    }
    if (profile == null && returnedSession == null) {
        WarningBanner(textRes = SourceSessionMR.strings.source_session_recovery_pending)
        return
    }
    val coroutineScope = rememberCoroutineScope()

    val windowStack = remember {
        mutableStateStackOf(
            WebViewWindow(
                WebContent.Url(url = url, additionalHttpHeaders = headers),
                WebViewNavigator(coroutineScope),
            ),
        )
    }

    val ownerDisposing = remember { booleanArrayOf(false) }
    val cookieVisit = remember(profile) { profile?.let { AndroidCookieChanges.openWebView(url.toHttpUrlOrNull(), it) } }
    val pageOwner = remember(cookieVisit, returnedSession) {
        CookieWebViewPageOwner(cookieVisit, profile, returnedSession?.lease)
    }
    DisposableEffect(pageOwner) {
        onDispose {
            ownerDisposing[0] = true
            pageOwner.finish()
        }
    }

    val currentWindow = windowStack.lastItemOrNull!!
    val navigator = currentWindow.navigator

    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var returning by remember { mutableStateOf(false) }
    var returnFailed by remember { mutableStateOf(false) }

    var currentUrl by remember { mutableStateOf(url) }
    var confirmClearUrl by remember { mutableStateOf<String?>(null) }
    var recordingClear by remember { mutableStateOf(false) }
    var showCloudflareHelp by remember { mutableStateOf(false) }
    var profileUnavailable by remember { mutableStateOf(false) }

    val webClient = remember {
        object : AccompanistWebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!CreativeComicAndroidClient.allowsBrowserUrl(url?.toHttpUrlOrNull())) {
                    view.stopLoading()
                    profileUnavailable = true
                    return
                }
                super.onPageStarted(view, url, favicon)
                url?.let {
                    currentUrl = it
                    it.toHttpUrlOrNull()?.let { target ->
                        cookieVisit?.let { visit -> AndroidCookieChanges.webViewNavigation(visit, target) }
                    }
                    onUrlChange(it)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                scope.launch {
                    val html = view.getHtml()
                    showCloudflareHelp = "window._cf_chl_opt" in html || "Ray ID is" in html
                }
            }

            override fun doUpdateVisitedHistory(
                view: WebView,
                url: String?,
                isReload: Boolean,
            ) {
                super.doUpdateVisitedHistory(view, url, isReload)
                url?.let {
                    currentUrl = it
                    it.toHttpUrlOrNull()?.let { target ->
                        cookieVisit?.let { visit -> AndroidCookieChanges.webViewNavigation(visit, target) }
                    }
                    onUrlChange(it)
                }
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (CreativeComicAndroidClient.allowsBrowserUrl(request.url.toString().toHttpUrlOrNull())) {
                    return super.shouldInterceptRequest(view, request)
                }
                return WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    403,
                    "Forbidden",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(byteArrayOf()),
                )
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (!CreativeComicAndroidClient.allowsBrowserUrl(url.toHttpUrlOrNull())) {
                    profileUnavailable = true
                    return true
                }

                // Ignore intents urls
                if (url.startsWith("intent://")) return true

                // Only open valid web urls
                if (url.startsWith("http") || url.startsWith("https")) {
                    if (url != view?.url) {
                        view?.loadUrl(url, headers)
                        return true
                    }
                }

                return false
            }
        }
    }

    val webChromeClient = remember {
        object : AccompanistWebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                // if it wasn't initiated by a user gesture, we should ignore it like a normal browser would
                if (isUserGesture) {
                    windowStack.push(WebViewWindow(resultMsg, WebViewNavigator(coroutineScope)))
                    return true
                }
                return false
            }
        }
    }

    fun initializePopup(webView: WebView, message: Message): WebView {
        val transport = message.obj as WebView.WebViewTransport
        transport.webView = webView
        message.sendToTarget()
        return webView
    }

    val popState = remember<() -> Unit> {
        {
            if (windowStack.size == 1) {
                onNavigateUp()
            } else {
                windowStack.pop()
            }
        }
    }

    BackHandler(windowStack.size > 1, popState)

    confirmClearUrl?.let { confirmedUrl ->
        AlertDialog(
            onDismissRequest = { confirmClearUrl = null },
            title = { Text(stringResource(SourceSessionMR.strings.source_session_ccc_clear_title)) },
            text = { Text(stringResource(SourceSessionMR.strings.source_session_ccc_clear_body)) },
            dismissButton = {
                TextButton(onClick = { confirmClearUrl = null }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearUrl = null
                    val page = confirmedUrl.toHttpUrlOrNull()
                    if (page != null && currentUrl == confirmedUrl && !recordingClear) {
                        recordingClear = true
                        scope.launch(Dispatchers.Main.immediate) {
                            try {
                                if (AndroidCreativeComicClear.request(page)) {
                                    clearQueued = true
                                    context.toast(MR.strings.requires_app_restart, android.widget.Toast.LENGTH_LONG)
                                    onNavigateUp()
                                } else {
                                    context.toast(MR.strings.cache_delete_error)
                                }
                            } finally {
                                recordingClear = false
                            }
                        }
                    }
                }) {
                    Text(stringResource(SourceSessionMR.strings.sync_source_sessions_local_clear))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            Box {
                Column {
                    AppBar(
                        title = currentWindow.state.pageTitle ?: initialTitle,
                        subtitle = currentUrl,
                        navigateUp = onNavigateUp,
                        navigationIcon = Icons.Outlined.Close,
                        actions = {
                            if (entry.relevant) {
                                TextButton(
                                    enabled = !returning,
                                    onClick = {
                                        if (returnedSession == null) {
                                            context.toast(SourceSessionMR.strings.source_session_ccc_return_limited)
                                        } else {
                                            returnFailed = false
                                            returning = true
                                            scope.launch {
                                                try {
                                                    if (returnedSession.complete()) {
                                                        onNavigateUp()
                                                    } else {
                                                        returnFailed = true
                                                        context.toast(
                                                            if (returnedSession.requiresRestart) {
                                                                MR.strings.requires_app_restart
                                                            } else {
                                                                SourceSessionMR.strings
                                                                    .desktop_source_browser_return_failed
                                                            },
                                                        )
                                                    }
                                                } finally {
                                                    returning = false
                                                }
                                            }
                                        }
                                    },
                                ) { Text(stringResource(SourceSessionMR.strings.desktop_source_browser_return)) }
                            }
                            AppBarActions(
                                persistentListOf(
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_back),
                                        icon = Icons.AutoMirrored.Outlined.ArrowBack,
                                        onClick = {
                                            if (navigator.canGoBack) {
                                                navigator.navigateBack()
                                            }
                                        },
                                        enabled = navigator.canGoBack,
                                    ),
                                    AppBar.Action(
                                        title = stringResource(MR.strings.action_webview_forward),
                                        icon = Icons.AutoMirrored.Outlined.ArrowForward,
                                        onClick = {
                                            if (navigator.canGoForward) {
                                                navigator.navigateForward()
                                            }
                                        },
                                        enabled = navigator.canGoForward,
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_webview_refresh),
                                        onClick = { navigator.reload() },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_share),
                                        onClick = { onShare(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.action_open_in_browser),
                                        onClick = { onOpenInBrowser(currentUrl) },
                                    ),
                                    AppBar.OverflowAction(
                                        title = stringResource(MR.strings.pref_clear_cookies),
                                        onClick = {
                                            if (CreativeComicAndroidClient.isSiteUrl(currentUrl.toHttpUrlOrNull())) {
                                                if (!recordingClear) confirmClearUrl = currentUrl
                                            } else {
                                                onClearCookies(currentUrl)
                                            }
                                        },
                                    ),
                                ).builder().apply {
                                    if (windowStack.size > 1) {
                                        add(
                                            0,
                                            AppBar.Action(
                                                title = stringResource(MR.strings.action_webview_close_tab),
                                                icon = ImageVector.vectorResource(R.drawable.ic_tab_close_24px),
                                                onClick = popState,
                                            ),
                                        )
                                    }
                                }.build(),
                            )
                        },
                    )

                    if (entry.relevant && returnedSession == null) {
                        WarningBanner(textRes = SourceSessionMR.strings.source_session_ccc_return_limited)
                    } else if (profileUnavailable) {
                        WarningBanner(textRes = SourceSessionMR.strings.source_session_recovery_pending)
                    } else if (showCloudflareHelp) {
                        Surface(
                            modifier = Modifier.padding(8.dp),
                        ) {
                            WarningBanner(
                                textRes = MR.strings.information_cloudflare_help,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable {
                                        uriHandler.openUri(
                                            "https://mihon.app/docs/guides/troubleshooting/#cloudflare",
                                        )
                                    },
                            )
                        }
                    }
                }
                when (val loadingState = currentWindow.state.loadingState) {
                    is LoadingState.Initializing -> LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    is LoadingState.Loading -> LinearProgressIndicator(
                        progress = { loadingState.progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter),
                    )
                    else -> {}
                }
            }
        },
    ) { contentPadding ->
        // We need to key the WebView composable to the window object since simply updating the WebView composable will
        // not cause it to re-invoke the WebView factory and render the new current window's WebView. This lets us
        // completely reset the WebView composable when the current window switches.
        if (returnedSession != null && (returning || returnFailed || returnedSession.lease.frozen)) {
            if (returning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(contentPadding))
            } else {
                WarningBanner(
                    textRes = if (returnedSession.requiresRestart) {
                        MR.strings.requires_app_restart
                    } else {
                        SourceSessionMR.strings.desktop_source_browser_return_failed
                    },
                )
            }
        } else {
            key(currentWindow) {
                WebView(
                    state = currentWindow.state,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding),
                    navigator = navigator,
                    onCreated = { webView ->
                        webView.setDefaultSettings()

                        // Debug mode (chrome://inspect/#devices)
                        if (BuildConfig.DEBUG &&
                            0 != webView.context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE
                        ) {
                            WebView.setWebContentsDebuggingEnabled(true)
                        }

                        headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value?.let {
                            webView.settings.userAgentString = it
                        }
                    },
                    onDispose = dispose@{ webView ->
                        if (ownerDisposing[0]) return@dispose
                        val window = windowStack.items.find { it.webView === webView }
                        if (window == null) {
                            // If we couldn't find any window on the stack that owns this WebView, it means that we can
                            // safely dispose of it because the window containing it has been closed.
                            pageOwner.release(webView)
                        } else {
                            // The composable is being disposed but the WebView object is not.
                            // When the WebView element is recomposed, we will want the WebView to resume from its state
                            // before it was unmounted, we won't want it to reset back to its original target.
                            window.state.content = WebContent.NavigatorOnly
                        }
                    },
                    client = webClient,
                    chromeClient = webChromeClient,
                    factory = { context ->
                        (
                            currentWindow.webView
                                ?: nativeWebViewFactory(context).also { webView ->
                                    currentWindow.webView = webView
                                    if (returnedSession?.bind(webView) ?: (profile?.bind(webView) == true)) {
                                        currentWindow.popupMessage?.let {
                                            initializePopup(webView, it)
                                        }
                                    } else {
                                        webView.settings.blockNetworkLoads = true
                                        currentWindow.state.content = WebContent.NavigatorOnly
                                        profileUnavailable = true
                                    }
                                }
                            ).also { pageOwner.register(currentWindow, it) }
                    },
                )
            }
        }
    }
}

/** One composition owns every actual peer, including a popped child whose release failed. */
private class CookieWebViewPageOwner(
    private val visit: eu.kanade.tachiyomi.network.AndroidCookieVisit?,
    private val profile: AndroidCookieSessions.BrowserProfile?,
    private val candidate: AndroidCreativeComicCandidate.Lease?,
) {
    private val peers = java.util.IdentityHashMap<WebView, WebViewWindow>()
    private var finished = false
    private var returned = false

    fun register(window: WebViewWindow, peer: WebView) {
        if (peers[peer] === window) return
        peers[peer] = window
        candidate?.observeBrowserRelease(peer) {
            peers.remove(peer)
            if (window.webView === peer) window.webView = null
            returnWhenClosed()
        }
    }

    fun release(peer: WebView) {
        val window = peers[peer] ?: return
        val released = {
            peers.remove(peer)
            if (window.webView === peer) window.webView = null
            returnWhenClosed()
        }
        if (candidate != null) {
            candidate.releaseBrowser(peer, released)
        } else if (AndroidCookieWebViewReleases.release(peer, released)) {
            released()
        }
    }

    fun finish() {
        finished = true
        peers.keys.toList().forEach(::release)
        returnWhenClosed()
    }

    private fun returnWhenClosed() {
        if (finished && peers.isEmpty() && !returned) {
            returned = true
            visit?.let { AndroidCookieChanges.returnFromWebView(it) }
            profile?.release()
        }
    }
}
