package android.webkit

import eu.kanade.tachiyomi.network.CookieMutationOrigin
import eu.kanade.tachiyomi.network.DesktopCookieHttpObservation
import eu.kanade.tachiyomi.network.DesktopCookieJar
import eu.kanade.tachiyomi.network.RawCookieResult
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI

/**
 * Android compatibility ABI for extension-owned jars. Production owners bind the
 * same DesktopCookieJar used by managed HTTP. A retained instance never switches
 * to a replacement profile; retirement rejects later calls on that old owner.
 * Already admitted finite operations may finish against their original jar.
 */
class CookieManager private constructor(private val jar: DesktopCookieJar? = null) {
    private val cookiesByHost = linkedMapOf<String, LinkedHashMap<String, String>>()

    @Volatile private var retired = false

    fun setCookie(url: String, value: String) {
        if (retired) return
        val owner = jar
        if (owner != null) {
            val target = normalizedUrl(url).toHttpUrlOrNull() ?: return
            when (
                owner.receiveSetCookie(
                    target,
                    listOf(value),
                    CookieMutationOrigin.NativeAbi,
                    attributesKnown = !DesktopCookieHttpObservation.hasActiveHttpScope(),
                )
            ) {
                is RawCookieResult.Applied -> Unit
                RawCookieResult.Invalid -> Unit
                RawCookieResult.NeedsAdapter -> throw UnsupportedOperationException(
                    "Cookie attributes require an adapter",
                )
                RawCookieResult.PersistenceFailure -> error("Cookie persistence failed")
            }
        } else {
            synchronized(this) {
                if (retired) return
                val host = normalizedHost(url)
                val name = value.substringBefore('=').trim()
                if (host.isEmpty() || name.isEmpty()) return
                cookiesByHost.getOrPut(host, ::linkedMapOf)[name] = value.substringBefore(';').trim()
            }
        }
    }

    fun getCookie(url: String): String? {
        if (retired) return null
        val owner = jar
        if (owner != null) {
            val target = normalizedUrl(url).toHttpUrlOrNull() ?: return null
            return owner.get(target).takeIf { it.isNotEmpty() }?.joinToString("; ") { "${it.name}=${it.value}" }
        }
        return synchronized(this) {
            if (retired) {
                null
            } else {
                cookiesByHost[normalizedHost(url)]?.values
                    ?.takeIf(Collection<String>::isNotEmpty)?.joinToString("; ")
            }
        }
    }

    fun removeAllCookie() {
        if (retired) return
        val owner = jar
        if (owner != null) owner.clear() else synchronized(this) { cookiesByHost.clear() }
    }

    @Synchronized
    private fun retire() {
        retired = true
        cookiesByHost.clear()
    }

    private fun normalizedUrl(url: String): String = url.takeIf { "://" in it } ?: "https://$url"
    private fun normalizedHost(url: String): String = runCatching {
        URI(normalizedUrl(url)).host.orEmpty().lowercase()
    }.getOrDefault("")

    companion object {
        private val bindingLock = Any()

        @Volatile private var instance = CookieManager()

        @JvmStatic
        fun getInstance(): CookieManager = instance

        internal fun isBoundTo(jar: DesktopCookieJar): Boolean = instance.let { it.jar === jar && !it.retired }

        /** Only the runtime owner installs/releases a profile; extension callers cannot rebind cached instances. */
        internal fun bind(jar: DesktopCookieJar): AutoCloseable = synchronized(bindingLock) {
            val next = CookieManager(jar)
            instance.retire()
            instance = next
            AutoCloseable {
                synchronized(bindingLock) {
                    next.retire()
                    if (instance === next) instance = CookieManager()
                }
            }
        }
    }
}
