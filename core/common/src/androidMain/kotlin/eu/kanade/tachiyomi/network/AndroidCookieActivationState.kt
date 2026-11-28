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
    val reservedProfiles: List<Reservation> = emptyList(),
) {
    @Serializable
    data class Route(
        val generation: Long,
        val profile: Profile,
        val clearedKeys: Set<CookieKey> = emptySet(),
    )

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

    @Serializable
    data class Reservation(val host: String, val profile: Profile, val writeStarted: Boolean = false)

    data class Restored(
        val recorded: String,
        val state: AndroidCookieActivationState,
        val managers: Map<String, CookieManager?>,
        val namedManagers: Map<Profile, CookieManager?>,
    )

    private fun retainedNamedHosts() =
        pendingRetirements.filter { it.profile != null }.map { it.host } + reservedProfiles.map { it.host }

    fun canReserve(host: String): Boolean {
        val retained = retainedNamedHosts()
        return (activeRoutes.keys + reservedProfiles.map { it.host } + host).size <= MAX_ROUTES &&
            retained.size < MAX_RETAINED_NAMED && retained.count { it == host } < MAX_RETAINED_PER_HOST
    }

    fun encode(): String = Json.encodeToString(this).also { require(it.encodeToByteArray().size <= MAX_BYTES) }

    companion object {
        private const val MAX_BYTES = 32 * 1024
        private const val MAX_ROUTES = 8
        private const val MAX_RETAINED_NAMED = 8
        private const val MAX_RETAINED_PER_HOST = 2
        private val profileName = Regex("mihon-auth-[0-9a-f]{32}")

        suspend fun restore(journal: AndroidCookieJournal): Restored? {
            val raw = journal.read() ?: return null
            val state = decode(raw)
            val references = state.activeRoutes.entries.associate { (host, route) -> route.profile to host } +
                state.pendingRetirements.filter { it.profile != null && !it.cleared }
                    .associate { requireNotNull(it.profile) to it.host } +
                state.reservedProfiles.associate { it.profile to it.host }
            val named = if (references.isEmpty() || !nativeProfileStorageAvailable()) {
                emptyMap()
            } else {
                withContext(Dispatchers.Main.immediate) { restoreNative(references) }
            }
            return Restored(raw, state, state.activeRoutes.mapValues { (_, route) -> named[route.profile] }, named)
        }

        fun decode(raw: String?): AndroidCookieActivationState {
            if (raw == null) return AndroidCookieActivationState(2, emptyMap(), emptyList())
            require(raw.encodeToByteArray().size <= MAX_BYTES)
            val state = Json.decodeFromString<AndroidCookieActivationState>(raw)
            val routedHosts = state.activeRoutes.keys + state.reservedProfiles.map { it.host }
            require(state.version == 2 && routedHosts.size <= MAX_ROUTES)
            state.activeRoutes.forEach { (host, route) ->
                require(validHost(host))
                require(route.generation > 0 && validProfile(route.profile))
                require(route.clearedKeys.size <= 16 && ownedKeys(host, route.clearedKeys))
            }
            val retained = state.retainedNamedHosts()
            require(retained.size <= MAX_RETAINED_NAMED)
            require(retained.groupingBy { it }.eachCount().values.all { it <= MAX_RETAINED_PER_HOST })
            state.reservedProfiles.forEach { require(validHost(it.host) && validProfile(it.profile)) }
            val allProfiles = state.activeRoutes.values.map { it.profile } +
                state.pendingRetirements.mapNotNull { it.profile } + state.reservedProfiles.map { it.profile }
            require(allProfiles.map { it.name }.distinct().size == allProfiles.size)
            val retiredGenerations = state.pendingRetirements.map { it.host to it.generation }
            require(retiredGenerations.distinct().size == retiredGenerations.size)
            state.pendingRetirements.forEach { item ->
                val active = requireNotNull(state.activeRoutes[item.host])
                require(item.generation in 0L until active.generation && item.keys.size in 1..16)
                require((item.profile == null) == (item.generation == 0L))
                require(item.profile == null || validProfile(item.profile))
                require(ownedKeys(item.host, item.keys))
            }
            return state
        }

        fun validHost(host: String): Boolean = SourceSessionMerge.canonicalCookieDomain(host) == host && ':' !in host

        private fun ownedKeys(host: String, keys: Set<CookieKey>): Boolean =
            keys.all { it.canonicalDomain == host && it.partitionKey == null }

        suspend fun referenceForNewProfile(name: String): Profile? = withContext(Dispatchers.Main.immediate) {
            if (!nativeProfileStorageAvailable() || currentProfileStore() == null) return@withContext null
            currentProviderReference(name)
        }

        suspend fun createEmptyProfile(reservation: Reservation): Boolean = withContext(Dispatchers.Main.immediate) {
            if (!nativeProfileStorageAvailable() ||
                currentProviderReference(reservation.profile.name) != reservation.profile
            ) {
                return@withContext false
            }
            runCatching {
                val store = currentProfileStore() ?: return@runCatching false
                if (reservation.profile.name in store.allProfileNames) return@runCatching false
                val profile = store.getOrCreateProfile(reservation.profile.name)
                profile.name == reservation.profile.name && profile.cookieManager !== CookieManager.getInstance() &&
                    profile.cookieManager.getCookie("https://${reservation.host}/").isNullOrEmpty()
            }.getOrDefault(false)
        }

        private fun nativeProfileStorageAvailable() =
            WebViewUtil.storageAccessible && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

        private fun currentProviderReference(name: String): Profile? = runCatching {
            val provider = WebView.getCurrentWebViewPackage() ?: return@runCatching null
            Profile(name, provider.packageName, PackageInfoCompat.getLongVersionCode(provider))
        }.getOrNull()

        private fun currentProfileStore(): ProfileStore? = runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return@runCatching null
            ProfileStore.getInstance()
        }.getOrNull()

        private fun validProfile(profile: Profile): Boolean = profileName.matches(profile.name) &&
            profile.providerPackage.isNotBlank() && profile.providerVersionCode > 0

        private fun restoreNative(references: Map<Profile, String>): Map<Profile, CookieManager?> {
            val provider = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
            val providerVersion = provider?.let(PackageInfoCompat::getLongVersionCode)
            val store = currentProfileStore()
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
