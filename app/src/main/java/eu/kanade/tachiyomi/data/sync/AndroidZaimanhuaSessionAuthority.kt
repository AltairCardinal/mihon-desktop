package eu.kanade.tachiyomi.data.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.forEach
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.network.LocalCookieChanges
import eu.kanade.tachiyomi.network.SourceSessionRequestGate
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.sync.Mutex
import mihon.data.sync.session.ZaimanhuaPreferenceState
import mihon.data.sync.session.ZaimanhuaTokenRegistration
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionSourceTrust
import mihon.domain.sync.session.ZaimanhuaAccessTokenContract
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.DataInputStream
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.security.MessageDigest
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Serializes the fixed source's original token writers with a host-owned session replacement. */
internal object AndroidZaimanhuaSessionAuthority {
    val localChanges = LocalCookieChanges()
    val requestGate = SourceSessionRequestGate {
        synchronized(lock) { slots.values.any { it.pending() } }
    }
    private val transactionMutex = Mutex()

    const val PACKAGE = "eu.kanade.tachiyomi.extension.zh.zaimanhua"
    const val SIGNER = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
    const val SOURCE_ID = 524579092615598717L

    private val lock = Any()
    private val slots = WeakHashMap<Source, Registration>()

    class Registration(
        source: Source,
        private val preferences: SharedPreferences,
        private val trust: (Source) -> SourceSessionSourceTrust,
    ) : ZaimanhuaTokenRegistration {
        private val source = WeakReference(source)
        override val gate get() = requestGate
        override val operationMutex get() = transactionMutex
        fun pending() = preferences.getBoolean("__mihon_zmh_pending", false)
        override fun account(): SourceSessionAccountIdentity = preferences.getString("__mihon_zmh_account", null)
            ?.takeIf { it.matches(Regex("zmh-uid-[0-9a-f]{64}")) }
            ?.let(SourceSessionAccountIdentity::Known) ?: SourceSessionAccountIdentity.Unknown
        override fun trust(): SourceSessionSourceTrust? = source.get()?.let {
            try {
                trust(it).takeIf { current ->
                    current.trusted && current.identity.sourceId == SOURCE_ID &&
                        current.identity.ownerPackage == PACKAGE && current.identity.signerSha256 == SIGNER
                }
            } catch (
                _: Exception,
            ) {
                null
            }
        }

        override fun read(): ZaimanhuaPreferenceState = synchronized(lock) {
            if (!pending()) observeLocalWrite()
            rawState()
        }

        private fun rawState() = ZaimanhuaPreferenceState(
            preferences.getString("TOKEN", null),
            preferences.getString("USERNAME", null),
            preferences.getLong("__mihon_zmh_generation", 0),
            pending(),
        )

        override fun replace(
            expected: ZaimanhuaPreferenceState,
            target: ZaimanhuaPreferenceState,
        ): Boolean = synchronized(
            lock,
        ) {
            if (rawState() != expected || !isCurrent()) return@synchronized false
            check(target.generation >= expected.generation)
            val edit = preferences.edit().putBoolean("__mihon_zmh_pending", target.pending)
                .putLong("__mihon_zmh_generation", target.generation)
                .putString("TOKEN", target.token).putString("USERNAME", target.username)
                .putString("__mihon_zmh_fingerprint", fingerprint(target.token, target.username))
            if (!target.pending) edit.putString("__mihon_zmh_account", accountProjection(target.token))
            val written = edit.commit()
            written && rawState() == target
        }

        /** Only TOKEN and the non-secret username participate; the password is never read. */
        fun observeLocalWrite(
            force: Boolean = false,
            authorization: LocalCookieChanges.Authorization? = null,
        ): Long = synchronized(lock) {
            val token = preferences.getString("TOKEN", null)
            val username = preferences.getString("USERNAME", null)
            check(!pending()) { "Source session repair is required" }
            val fingerprint = fingerprint(token, username)
            val account = accountProjection(token)
            val generation = preferences.getLong("__mihon_zmh_generation", 0)
            check(generation >= 0 && generation < Long.MAX_VALUE) { "Source session generation is unavailable" }
            if (!force &&
                preferences.getString("__mihon_zmh_fingerprint", null) == fingerprint &&
                preferences.getString("__mihon_zmh_account", null) == account
            ) {
                return@synchronized generation
            }
            check(
                preferences.edit().putLong("__mihon_zmh_generation", generation + 1)
                    .putString("__mihon_zmh_fingerprint", fingerprint)
                    .putString("__mihon_zmh_account", account).commit(),
            ) { "Source session generation could not be persisted" }
            authorization?.let {
                localChanges.recordScopes(setOf(ZaimanhuaAccessTokenContract.canonicalScopeKey()), it)
            }
            generation + 1
        }

        fun isCurrent(): Boolean {
            val instance = source.get() ?: return false
            return try {
                val current = trust(instance)
                current.trusted && current.identity.sourceId == SOURCE_ID &&
                    current.identity.ownerPackage == PACKAGE && current.identity.signerSha256 == SIGNER
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun accountProjection(token: String?): String =
        token?.let(ZaimanhuaAccessTokenContract::decode)?.account?.id ?: "unknown"

    private fun fingerprint(token: String?, username: String?): String = MessageDigest.getInstance("SHA-256").digest(
        listOf(token, username).joinToString("") { if (it == null) "-1:" else "${it.length}:$it" }
            .toByteArray(Charsets.UTF_8),
    ).joinToString("") { "%02x".format(it) }

    fun registration(source: Source): Registration? = synchronized(lock) { slots[source] }?.takeIf { it.isCurrent() }

    fun enterSettings(source: Source, key: String): AutoCloseable? {
        if (key != "USERNAME" && key != "PASSWORD") return null
        val registration = synchronized(lock) { slots[source] } ?: return null
        val authorization = localChanges.captureScopeAuthorization()
        return try {
            val lease = requestGate.enter(registration::isCurrent)
            val released = AtomicBoolean()
            AutoCloseable {
                if (released.compareAndSet(false, true)) {
                    try {
                        registration.observeLocalWrite(force = true, authorization = authorization)
                    } finally {
                        lease.close()
                    }
                }
            }
        } catch (_: java.io.IOException) {
            throw java.io.IOException("Source session is unavailable")
        }
    }

    /** Hold admission until AndroidX persists the value after its listener returns on this main-loop turn. */
    fun attachPreferenceListeners(source: Source, screen: PreferenceScreen) {
        if (registration(source) == null) return
        val handler = Handler(Looper.getMainLooper())
        fun attach(group: PreferenceGroup) {
            group.forEach { preference ->
                if (preference is PreferenceGroup) attach(preference)
                val key = preference.key
                if (key == "USERNAME" || key == "PASSWORD") {
                    val original = preference.onPreferenceChangeListener
                    preference.setOnPreferenceChangeListener { item, value ->
                        val lease = try {
                            enterSettings(source, key)
                        } catch (_: Exception) {
                            return@setOnPreferenceChangeListener false
                        }
                            ?: return@setOnPreferenceChangeListener false
                        var deferred = false
                        try {
                            val accepted = original?.onPreferenceChange(item, value) ?: true
                            if (accepted) deferred = handler.post { runCatching { lease.close() } }
                            accepted && deferred
                        } catch (_: Exception) {
                            false
                        } finally {
                            if (!deferred) runCatching { lease.close() }
                        }
                    }
                }
            }
        }
        attach(screen)
    }

    private fun pendingBeforeLoad(context: Context) = context.getSharedPreferences(
        "source_$SOURCE_ID",
        Context.MODE_PRIVATE,
    ).getBoolean("__mihon_zmh_pending", false)

    fun assertLoadAllowed(context: Context, packageName: String, version: Long, signer: String?, archive: File) {
        if (packageName != PACKAGE) return
        val pending = pendingBeforeLoad(context)
        if (!pending) return
        check(
            ZaimanhuaAccessTokenContract.allowsSourceLoad(
                packageName,
                version,
                signer,
                pending,
                signer == SIGNER && pinnedArchive(version, archive) != null,
            ),
        ) { "Source session recovery is required before loading this extension" }
    }

    fun ensureBoundWhenPending(context: Context, packageName: String, sources: List<Source>) {
        if (packageName == PACKAGE && pendingBeforeLoad(context)) {
            check(synchronized(lock) { sources.any { slots[it] != null } }) {
                "Source session recovery admission is unavailable"
            }
        }
    }

    private enum class Archive(
        val code: Long,
        val size: Int,
        val digest: String,
        val client: String,
        val prefs: String,
    ) {
        V162(106002L, 63311, "dacd9547f06cc2f93669c8a3615ab918f422ed5b1329dbbecad480dde4e0a9b3", "b1", "v2"),
        V163(106003L, 63771, "81f4102d687b441157b998a1ad8264988fcabfe76c5b004b5c19ba5a6fe2002f", "d1", "y2"),
    }

    private fun pinnedArchive(version: Long, archive: File): Archive? {
        val pin = Archive.entries.singleOrNull { it.code == version && archive.length() == it.size.toLong() }
            ?: return null
        return try {
            val bytes = ByteArray(pin.size)
            DataInputStream(archive.inputStream()).use { input ->
                input.readFully(bytes)
                if (input.read() != -1) return null
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            pin.takeIf { digest == it.digest }
        } catch (_: java.io.IOException) {
            null
        }
    }

    /** Bind only the pinned Android DEX before the source is published or its lazy client is evaluated. */
    fun bindIfPinned(
        packageName: String,
        version: Long,
        signer: String?,
        archive: File,
        loader: ClassLoader,
        sources: List<Source>,
    ) {
        if (packageName != PACKAGE || signer != SIGNER) return
        val archivePin = pinnedArchive(version, archive) ?: return
        val source = sources.singleOrNull() ?: return
        if (source.id != SOURCE_ID || source.javaClass.name != "keiyoushi.source.Generated" ||
            source.javaClass.classLoader !== loader
        ) {
            return
        }
        try {
            val owner = source.javaClass.getMethod("getClient").declaringClass
            if (owner.name != archivePin.client || owner.classLoader !== loader) return
            val field = owner.getDeclaredField("a").apply { isAccessible = true }
            if (field.type != Lazy::class.java || !Modifier.isFinal(field.modifiers) ||
                Modifier.isStatic(field.modifiers)
            ) {
                return
            }
            val original = field.get(source) as? Lazy<*> ?: return
            if (original.isInitialized()) return
            val preferencesOwner = source.javaClass.superclass
            if (preferencesOwner.name != archivePin.prefs ||
                preferencesOwner.classLoader !== loader
            ) {
                return
            }
            val preferencesField = preferencesOwner.getDeclaredField("g").apply { isAccessible = true }
            if (preferencesField.type != SharedPreferences::class.java ||
                !Modifier.isFinal(preferencesField.modifiers) || Modifier.isStatic(preferencesField.modifiers)
            ) {
                return
            }
            val preferences = preferencesField.get(source) as? SharedPreferences ?: return
            val registration = Registration(source, preferences) { candidate ->
                Injekt.get<ExtensionManager>().sourceSessionTrust(candidate)
            }
            val admission = Interceptor { chain ->
                val authorization = localChanges.captureScopeAuthorization()
                requestGate.observingInterceptor(registration::isCurrent) {
                    registration.observeLocalWrite(authorization = authorization)
                }.intercept(chain)
            }
            val guarded = lazy {
                (original.value as OkHttpClient).newBuilder()
                    .apply { interceptors().add(0, admission) }
                    .build()
            }
            field.set(source, guarded)
            if (field.get(source) === guarded) synchronized(lock) { slots[source] = registration }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (_: ReflectiveOperationException) {
            // Unknown SDK layouts keep local plugin behavior and acquire no token synchronization authority.
        }
    }
}
