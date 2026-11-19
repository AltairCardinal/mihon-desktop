package eu.kanade.tachiyomi.data.sync

import android.content.SharedPreferences
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.forEach
import eu.kanade.tachiyomi.network.AndroidCookieChanges
import eu.kanade.tachiyomi.network.AndroidCookieObservation
import eu.kanade.tachiyomi.network.AndroidCookieObservationKind
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.sourcePreferences
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPortability
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionPortabilityResult
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.UUID

data class AndroidPluginAccountDeclaration(
    val scope: SourceSessionScope,
    val sourceId: Long,
    val ownerPackage: String,
    val preferenceName: String,
    val accountTriggerKeys: Set<String>,
    val tokenKey: String,
    val accountKey: String?,
    val tokenOrigin: String,
) {
    override fun toString() = "AndroidPluginAccountDeclaration(<redacted>)"
}

class AndroidPluginAccountWatch internal constructor(
    val declaration: AndroidPluginAccountDeclaration,
    internal val identity: String = UUID.randomUUID().toString(),
) {
    override fun toString() = "AndroidPluginAccountWatch(<redacted>)"
}

class AndroidPluginAccountCapture internal constructor(
    internal val identity: String,
    internal val operation: Long,
) {
    override fun toString() = "AndroidPluginAccountCapture(operation=$operation)"
}

enum class AndroidPluginAccountEventKind {
    AccountPreferenceChanged,
    AuthenticationVerified,
    AuthenticationFailed,
}

data class AndroidPluginAccountEvent(
    val sequence: Long,
    val operation: Long,
    val kind: AndroidPluginAccountEventKind,
)

sealed interface AndroidPluginAccountObservation {
    data class Authenticated(
        val loginEpoch: String,
        val account: SourceSessionAccountIdentity,
        val token: String,
        val portability: SourceSessionPortabilityResult.Portable,
        val materials: List<SourceSessionMaterialMetadata>,
    ) : AndroidPluginAccountObservation {
        override fun toString() = "Authenticated(hasAccount=${account is SourceSessionAccountIdentity.Known})"
    }

    data object Unauthenticated : AndroidPluginAccountObservation
    data object Stale : AndroidPluginAccountObservation
    data object NeedsAdapter : AndroidPluginAccountObservation
}

/**
 * Tracks declared plugin account edits and verified token authentication results on Android.
 * Never scans arbitrary SharedPreferences keys or reads password values.
 */
object AndroidPluginAccountSessions {
    private const val MAX_WATCHES = 64
    private const val MAX_EVENTS = 64

    private class Slot(
        val watch: AndroidPluginAccountWatch,
        val sourceRef: WeakReference<ConfigurableSource>,
        val preferences: SharedPreferences,
        var operation: Long,
    ) {
        var authenticatedEpoch: String? = null
        var authenticatedAccount: SourceSessionAccountIdentity = SourceSessionAccountIdentity.Unknown
        var authenticatedTokenDigest: String? = null
        val events = ArrayDeque<AndroidPluginAccountEvent>()
    }

    private val lock = Any()
    private val slots = linkedMapOf<String, Slot>()
    private var operation = 0L
    private var sequence = 0L

    fun zaimanhuaDeclaration(
        source: ConfigurableSource,
        signerSha256: String,
        localEpoch: String = UUID.randomUUID().toString(),
    ): AndroidPluginAccountDeclaration {
        val identity = SourceSessionSourceIdentity(
            sourceId = source.id,
            ownerPackage = ZAIMANHUA_PACKAGE,
            signerSha256 = signerSha256,
        )
        val origins = setOf(
            "https://v4api.zaimanhua.com:443",
            "https://account-api.zaimanhua.com:443",
        )
        val scope = SourceSessionScope(
            source = identity,
            adapter = SourceSessionAdapterIdentity("android-plugin-zaimanhua", 1),
            origins = origins,
            sharingSources = setOf(identity),
            sharingComplete = true,
            account = SourceSessionAccountIdentity.Unknown,
            localEpoch = localEpoch,
        )
        return AndroidPluginAccountDeclaration(
            scope = scope,
            sourceId = source.id,
            ownerPackage = ZAIMANHUA_PACKAGE,
            preferenceName = "source_${source.id}",
            accountTriggerKeys = setOf("USERNAME", "PASSWORD"),
            tokenKey = "TOKEN",
            accountKey = "USERNAME",
            tokenOrigin = "https://v4api.zaimanhua.com:443",
        )
    }

    fun watch(
        source: ConfigurableSource,
        declaration: AndroidPluginAccountDeclaration,
    ): AndroidPluginAccountWatch? = synchronized(lock) {
        if (declaration.scope.problem() != null) return@synchronized null
        if (declaration.sourceId != source.id) return@synchronized null
        if (declaration.preferenceName != "source_${source.id}") return@synchronized null
        if (declaration.tokenKey.isBlank() || declaration.accountTriggerKeys.isEmpty()) return@synchronized null
        if (declaration.tokenOrigin !in declaration.scope.origins) return@synchronized null
        if (declaration.accountTriggerKeys.any { it.isBlank() || it.length > 256 }) return@synchronized null
        if (declaration.tokenKey.length > 256) return@synchronized null
        if (declaration.accountKey != null &&
            (declaration.accountKey.isBlank() || declaration.accountKey.length > 256)
        ) {
            return@synchronized null
        }

        val frozen = declaration.copy(
            accountTriggerKeys = declaration.accountTriggerKeys.toSet(),
        )
        slots.values.firstOrNull {
            it.watch.declaration.sourceId == source.id && it.sourceRef.get() === source
        }?.let { existing ->
            return@synchronized existing.watch.takeIf { it.declaration == frozen }
        }
        if (slots.size >= MAX_WATCHES) return@synchronized null

        val watch = AndroidPluginAccountWatch(frozen)
        slots[watch.identity] = Slot(
            watch = watch,
            sourceRef = WeakReference(source),
            preferences = source.sourcePreferences(),
            operation = ++operation,
        )
        watch
    }

    fun close(watch: AndroidPluginAccountWatch) {
        synchronized(lock) {
            slots.remove(watch.identity)
        }
    }

    fun begin(watch: AndroidPluginAccountWatch): AndroidPluginAccountCapture = synchronized(lock) {
        AndroidPluginAccountCapture(
            identity = watch.identity,
            operation = slots[watch.identity]?.operation ?: -1L,
        )
    }

    fun events(watch: AndroidPluginAccountWatch): List<AndroidPluginAccountEvent> = synchronized(lock) {
        slots[watch.identity]?.events?.toList().orEmpty()
    }

    /**
     * Wraps only declared account-trigger preference listeners on the real SourcePreferencesFragment screen.
     * Password values are never read or passed to this observer.
     */
    internal fun attachPreferenceListeners(source: ConfigurableSource, screen: PreferenceScreen) {
        val triggerKeys = synchronized(lock) {
            slots.values
                .filter { it.watch.declaration.sourceId == source.id && it.sourceRef.get() === source }
                .flatMapTo(linkedSetOf()) { it.watch.declaration.accountTriggerKeys }
        }
        if (triggerKeys.isEmpty()) return

        fun attach(group: PreferenceGroup) {
            group.forEach { pref: Preference ->
                if (pref is PreferenceGroup) {
                    attach(pref)
                }
                val key = pref.key
                if (key != null && key in triggerKeys) {
                    val original = pref.onPreferenceChangeListener
                    pref.setOnPreferenceChangeListener { preference, newValue ->
                        val accepted = original?.onPreferenceChange(preference, newValue) ?: true
                        if (accepted) {
                            onAccountPreferenceAccepted(source, key)
                        }
                        accepted
                    }
                }
            }
        }
        attach(screen)
    }

    internal fun onAccountPreferenceAccepted(source: ConfigurableSource, key: String) {
        val hosts = synchronized(lock) {
            slots.values
                .filter {
                    it.watch.declaration.sourceId == source.id &&
                        it.sourceRef.get() === source &&
                        key in it.watch.declaration.accountTriggerKeys
                }
                .flatMapTo(linkedSetOf()) { slot ->
                    slot.watch.declaration.scope.origins.mapNotNull { it.toHttpUrlOrNull()?.host }
                }
        }
        val cookieOp = if (hosts.isNotEmpty()) {
            AndroidCookieChanges.recordHostAccountChange(hosts)
        } else {
            0L
        }
        synchronized(lock) {
            val matching = slots.values.filter {
                it.watch.declaration.sourceId == source.id &&
                    it.sourceRef.get() === source &&
                    key in it.watch.declaration.accountTriggerKeys
            }
            if (matching.isEmpty()) return@synchronized
            val nextOp = maxOf(++operation, cookieOp)
            operation = nextOp
            matching.forEach { slot ->
                slot.operation = nextOp
                slot.authenticatedEpoch = null
                slot.authenticatedAccount = SourceSessionAccountIdentity.Unknown
                slot.authenticatedTokenDigest = null
                recordEvent(slot, nextOp, AndroidPluginAccountEventKind.AccountPreferenceChanged)
            }
        }
    }

    /**
     * Records a real protected request result for the declared plugin source.
     * Cookie observation returning Unknown is never used to infer plugin account identity.
     */
    fun recordProtectedAuthResult(
        watch: AndroidPluginAccountWatch,
        capture: AndroidPluginAccountCapture,
        httpSuccess: Boolean,
        responseCode: Int,
        cookieObservation: AndroidCookieObservation? = null,
    ): AndroidPluginAccountObservation {
        // Explicit contract: Unknown cookie observation never supplies plugin account identity.
        if (cookieObservation is AndroidCookieObservation.Observed &&
            cookieObservation.kind == AndroidCookieObservationKind.Absent &&
            cookieObservation.account == "Unknown"
        ) {
            // No-op: never infer plugin account from cookie absence/Unknown.
        }

        val (prefs, declaration) = synchronized(lock) {
            val slot = slots[watch.identity] ?: return AndroidPluginAccountObservation.Stale
            if (capture.identity != watch.identity || capture.operation != slot.operation) {
                return AndroidPluginAccountObservation.Stale
            }
            if (slot.sourceRef.get() == null) {
                return AndroidPluginAccountObservation.Stale
            }
            slot.preferences to slot.watch.declaration
        }

        // Read ONLY declared token and optional non-secret account key; never read PASSWORD or prefs.all.
        val token = prefs.getString(declaration.tokenKey, "").orEmpty()
        val accountValue = declaration.accountKey?.let { prefs.getString(it, "").orEmpty() }.orEmpty()

        return synchronized(lock) {
            val slot = slots[watch.identity] ?: return@synchronized AndroidPluginAccountObservation.Stale
            if (capture.identity != watch.identity || capture.operation != slot.operation) {
                return@synchronized AndroidPluginAccountObservation.Stale
            }
            if (slot.sourceRef.get() == null) {
                return@synchronized AndroidPluginAccountObservation.Stale
            }
            if (!httpSuccess || responseCode !in 200..299 || token.isBlank()) {
                if (token.isBlank()) {
                    slot.authenticatedEpoch = null
                    slot.authenticatedAccount = SourceSessionAccountIdentity.Unknown
                    slot.authenticatedTokenDigest = null
                }
                recordEvent(slot, slot.operation, AndroidPluginAccountEventKind.AuthenticationFailed)
                return@synchronized AndroidPluginAccountObservation.Unauthenticated
            }

            val account = if (accountValue.isNotBlank()) {
                SourceSessionAccountIdentity.Known(accountValue)
            } else {
                SourceSessionAccountIdentity.Unknown
            }
            val metadata = listOf(
                SourceSessionMaterialMetadata(
                    id = "${declaration.ownerPackage}:${declaration.tokenKey}",
                    kind = SourceSessionMaterialKind.ACCESS_TOKEN,
                    origin = declaration.tokenOrigin,
                    key = declaration.tokenKey,
                    attributesComplete = true,
                    firstParty = true,
                    declared = true,
                    accountValidated = account is SourceSessionAccountIdentity.Known,
                    expiryValidated = true,
                ),
            )
            val portability = SourceSessionPortability.evaluate(
                scope = declaration.scope,
                materials = metadata,
                declaration = SourceSessionPortabilityDeclaration(
                    declaredStorage = mapOf(declaration.tokenOrigin to setOf(declaration.tokenKey)),
                ),
            )
            if (portability !is SourceSessionPortabilityResult.Portable) {
                return@synchronized AndroidPluginAccountObservation.NeedsAdapter
            }

            val digest = sha256Hex(token)
            val epoch = if (slot.authenticatedEpoch != null &&
                slot.authenticatedTokenDigest == digest &&
                slot.authenticatedAccount == account
            ) {
                slot.authenticatedEpoch!!
            } else {
                UUID.randomUUID().toString().also { fresh ->
                    slot.authenticatedEpoch = fresh
                    slot.authenticatedAccount = account
                    slot.authenticatedTokenDigest = digest
                    recordEvent(slot, slot.operation, AndroidPluginAccountEventKind.AuthenticationVerified)
                }
            }
            AndroidPluginAccountObservation.Authenticated(
                loginEpoch = epoch,
                account = account,
                token = token,
                portability = portability,
                materials = metadata,
            )
        }
    }

    /**
     * Collects the currently verified plugin session material for an in-flight capture attempt.
     * Cannot mint a new login epoch without a verified authentication result.
     */
    fun collect(
        watch: AndroidPluginAccountWatch,
        capture: AndroidPluginAccountCapture,
    ): AndroidPluginAccountObservation {
        val (prefs, declaration) = synchronized(lock) {
            val slot = slots[watch.identity] ?: return AndroidPluginAccountObservation.Stale
            if (capture.identity != watch.identity || capture.operation != slot.operation) {
                return AndroidPluginAccountObservation.Stale
            }
            if (slot.sourceRef.get() == null) {
                return AndroidPluginAccountObservation.Stale
            }
            slot.preferences to slot.watch.declaration
        }

        val token = prefs.getString(declaration.tokenKey, "").orEmpty()
        val accountValue = declaration.accountKey?.let { prefs.getString(it, "").orEmpty() }.orEmpty()

        return synchronized(lock) {
            val slot = slots[watch.identity] ?: return@synchronized AndroidPluginAccountObservation.Stale
            if (capture.identity != watch.identity || capture.operation != slot.operation) {
                return@synchronized AndroidPluginAccountObservation.Stale
            }
            if (slot.sourceRef.get() == null) {
                return@synchronized AndroidPluginAccountObservation.Stale
            }
            val epoch = slot.authenticatedEpoch ?: return@synchronized AndroidPluginAccountObservation.Unauthenticated
            if (token.isBlank() || sha256Hex(token) != slot.authenticatedTokenDigest) {
                return@synchronized AndroidPluginAccountObservation.Unauthenticated
            }
            val account = if (accountValue.isNotBlank()) {
                SourceSessionAccountIdentity.Known(accountValue)
            } else {
                SourceSessionAccountIdentity.Unknown
            }
            if (account != slot.authenticatedAccount) {
                return@synchronized AndroidPluginAccountObservation.Unauthenticated
            }
            val metadata = listOf(
                SourceSessionMaterialMetadata(
                    id = "${declaration.ownerPackage}:${declaration.tokenKey}",
                    kind = SourceSessionMaterialKind.ACCESS_TOKEN,
                    origin = declaration.tokenOrigin,
                    key = declaration.tokenKey,
                    attributesComplete = true,
                    firstParty = true,
                    declared = true,
                    accountValidated = account is SourceSessionAccountIdentity.Known,
                    expiryValidated = true,
                ),
            )
            val portability = SourceSessionPortability.evaluate(
                scope = declaration.scope,
                materials = metadata,
                declaration = SourceSessionPortabilityDeclaration(
                    declaredStorage = mapOf(declaration.tokenOrigin to setOf(declaration.tokenKey)),
                ),
            ) as? SourceSessionPortabilityResult.Portable
                ?: return@synchronized AndroidPluginAccountObservation.NeedsAdapter

            AndroidPluginAccountObservation.Authenticated(
                loginEpoch = epoch,
                account = account,
                token = token,
                portability = portability,
                materials = metadata,
            )
        }
    }

    private fun recordEvent(slot: Slot, op: Long, kind: AndroidPluginAccountEventKind) {
        slot.events.addLast(AndroidPluginAccountEvent(++sequence, op, kind))
        if (slot.events.size > MAX_EVENTS) {
            slot.events.removeFirst()
        }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    const val ZAIMANHUA_PACKAGE = "eu.kanade.tachiyomi.extension.zh.zaimanhua"
    const val ZAIMANHUA_SIGNER_SHA256 = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da2"
}
