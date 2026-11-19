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

/** Durable routing metadata. Cookie values remain in the native backend. */
@Serializable
internal data class AndroidCookieActivationState(
    val version: Int,
    val activeRoutes: Map<String, Route>,
    val pendingRetirements: List<Retirement>,
) {
    @Serializable
    data class Route(val generation: Long, val profile: Profile)

    @Serializable
    data class Profile(val name: String, val providerPackage: String, val providerVersionCode: Long)

    @Serializable
    data class Retirement(
        val host: String,
        val generation: Long,
        val keys: Set<CookieKey>,
        val cleared: Boolean = false,
        val profile: Profile? = null,
    )

    data class Restored(
        val recorded: String,
        val state: AndroidCookieActivationState,
        val managers: Map<String, CookieManager?>,
        val namedManagers: Map<Profile, CookieManager?>,
    )

    companion object {
        private const val MAX_BYTES = 32 * 1024
        private const val MAX_ROUTES = 8
        private const val MAX_RETIRED_NAMED = 8
        private const val MAX_RETIRED_NAMED_PER_HOST = 2
        private val profileName = Regex("mihon-auth-[0-9a-f]{32}")

        suspend fun restore(journal: AndroidCookieJournal): Restored? {
            val raw = journal.read() ?: return null
            require(raw.encodeToByteArray().size <= MAX_BYTES)
            val state = Json.decodeFromString<AndroidCookieActivationState>(raw)
            require(state.version == 2 && state.activeRoutes.size <= MAX_ROUTES)
            state.activeRoutes.forEach { (host, route) ->
                require(SourceSessionMerge.canonicalCookieDomain(host) == host && ':' !in host)
                require(route.generation > 0 && validProfile(route.profile))
            }
            val retiredNamed = state.pendingRetirements.filter { it.profile != null }
            require(retiredNamed.size <= MAX_RETIRED_NAMED)
            require(retiredNamed.groupingBy { it.host }.eachCount().values.all { it <= MAX_RETIRED_NAMED_PER_HOST })
            val allProfiles = state.activeRoutes.values.map { it.profile } + retiredNamed.mapNotNull { it.profile }
            require(allProfiles.map { it.name }.distinct().size == allProfiles.size)
            val retiredGenerations = state.pendingRetirements.map { it.host to it.generation }
            require(retiredGenerations.distinct().size == retiredGenerations.size)
            state.pendingRetirements.forEach { item ->
                val active = requireNotNull(state.activeRoutes[item.host])
                require(item.generation in 0L until active.generation && item.keys.size in 1..16)
                require((item.profile == null) == (item.generation == 0L))
                require(item.profile == null || validProfile(item.profile))
                require(item.keys.all { it.canonicalDomain == item.host && it.partitionKey == null })
            }
            val references = state.activeRoutes.entries.associate { (host, route) -> route.profile to host } +
                retiredNamed.filterNot { it.cleared }.associate { requireNotNull(it.profile) to it.host }
            val named = if (references.isEmpty() ||
                !WebViewUtil.storageAccessible || Build.VERSION.SDK_INT < Build.VERSION_CODES.O
            ) {
                emptyMap()
            } else {
                withContext(Dispatchers.Main.immediate) { restoreNative(references) }
            }
            return Restored(raw, state, state.activeRoutes.mapValues { (_, route) -> named[route.profile] }, named)
        }

        private fun validProfile(profile: Profile): Boolean = profileName.matches(profile.name) &&
            profile.providerPackage.isNotBlank() && profile.providerVersionCode > 0

        private fun restoreNative(references: Map<Profile, String>): Map<Profile, CookieManager?> {
            val provider = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
            val providerVersion = provider?.let(PackageInfoCompat::getLongVersionCode)
            val store = runCatching {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return@runCatching null
                ProfileStore.getInstance()
            }.getOrNull()
            val names = runCatching { store?.allProfileNames?.toSet() }.getOrNull()
            return references.mapValues { (reference, host) ->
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
