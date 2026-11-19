package eu.kanade.tachiyomi.network

import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.core.content.pm.PackageInfoCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import eu.kanade.tachiyomi.util.system.WebViewUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Durable routing metadata. Cookie values remain in the native backend. */
@Serializable
internal data class AndroidCookieActivationState(
    val version: Int,
    val activeRoutes: Map<String, Route>,
    val pendingRetirements: List<JsonObject>,
) {
    @Serializable
    data class Route(val generation: Long, val profile: Profile)

    @Serializable
    data class Profile(val name: String, val providerPackage: String, val providerVersionCode: Long)

    companion object {
        private const val MAX_BYTES = 32 * 1024
        private const val MAX_ROUTES = 8
        private val profileName = Regex("mihon-auth-[0-9a-f]{32}")

        suspend fun restore(journal: AndroidCookieJournal): Map<String, CookieManager?> {
            val raw = journal.read() ?: return emptyMap()
            require(raw.encodeToByteArray().size <= MAX_BYTES)
            val state = Json.decodeFromString<AndroidCookieActivationState>(raw)
            require(state.version == 2 && state.activeRoutes.size <= MAX_ROUTES && state.pendingRetirements.isEmpty())
            require(state.activeRoutes.values.map { it.profile.name }.distinct().size == state.activeRoutes.size)
            state.activeRoutes.forEach { (host, route) ->
                require(SourceSessionMerge.canonicalCookieDomain(host) == host && ':' !in host)
                require(route.generation > 0 && profileName.matches(route.profile.name))
                require(route.profile.providerPackage.isNotBlank() && route.profile.providerVersionCode > 0)
            }
            if (state.activeRoutes.isEmpty()) return emptyMap()
            if (!WebViewUtil.storageAccessible || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return state.activeRoutes.mapValues { null }
            }
            return withContext(Dispatchers.Main.immediate) {
                restoreNative(state.activeRoutes)
            }
        }

        private fun restoreNative(routes: Map<String, Route>): Map<String, CookieManager?> {
            val provider = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
            val providerVersion = provider?.let(PackageInfoCompat::getLongVersionCode)
            val store = runCatching {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return@runCatching null
                ProfileStore.getInstance()
            }.getOrNull()
            val names = runCatching { store?.allProfileNames?.toSet() }.getOrNull()
            return routes.mapValues { (host, route) ->
                val reference = route.profile
                if (provider == null || store == null || names == null || reference.name !in names ||
                    reference.providerPackage != provider.packageName ||
                    reference.providerVersionCode != providerVersion
                ) {
                    return@mapValues null
                }
                runCatching {
                    val profile = store.getProfile(reference.name) ?: return@runCatching null
                    if (profile.name != reference.name) return@runCatching null
                    profile.cookieManager.takeUnless { it === CookieManager.getInstance() }?.also {
                        // A provider may expose a registry object whose native manager is unavailable.
                        it.getCookie("https://$host/")
                    }
                }.getOrNull()
            }
        }
    }
}
