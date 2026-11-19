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
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import mihon.domain.sync.session.SourceSessionAccountIdentity
import mihon.domain.sync.session.SourceSessionAdapterIdentity
import mihon.domain.sync.session.SourceSessionMaterialKind
import mihon.domain.sync.session.SourceSessionMaterialMetadata
import mihon.domain.sync.session.SourceSessionPortability
import mihon.domain.sync.session.SourceSessionPortabilityDeclaration
import mihon.domain.sync.session.SourceSessionPortabilityResult
import mihon.domain.sync.session.SourceSessionScope
import mihon.domain.sync.session.SourceSessionSourceIdentity
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okio.GzipSource
import okio.buffer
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
        var loginProof: LoginProof? = null
        val events = ArrayDeque<AndroidPluginAccountEvent>()
    }

    private val lock = Any()
    private val slots = linkedMapOf<String, Slot>()
    private var installedWatch: AndroidPluginAccountWatch? = null
    private var verifyInstalledSource: ((ConfigurableSource) -> Boolean)? = null
    private var operation = 0L
    private var sequence = 0L

    internal val protectedRequestObserver = Interceptor { chain ->
        val request = chain.request()
        val login = observeOrNull { loginAttempt(request) }
        val attempt = observeOrNull { matchingProtectedRequest(request) }
        val response = chain.proceed(request)
        try {
            observeOrNull {
                if (login != null && response.isSuccessful) recordLoginProof(login, response)
                if (attempt != null) {
                    recordProtectedAuthResult(
                        watch = attempt.watch,
                        capture = attempt.capture,
                        httpSuccess = response.isSuccessful,
                        responseCode = response.code,
                        expectedToken = attempt.token,
                        expectedAccount = attempt.account,
                    )
                }
            }
            response
        } catch (cancelled: CancellationException) {
            response.close()
            throw cancelled
        }
    }

    private inline fun <T> observeOrNull(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    internal fun bindInstalledZaimanhua(
        source: ConfigurableSource?,
        stillTrusted: (ConfigurableSource) -> Boolean,
    ) = synchronized(lock) {
        val old = installedWatch
        if (old != null && source != null && slots[old.identity]?.sourceRef?.get() === source) return@synchronized
        old?.let { slots.remove(it.identity) }
        installedWatch = source?.let { observeOrNull { watch(it, zaimanhuaDeclaration(it, ZAIMANHUA_SIGNER_SHA256)) } }
        verifyInstalledSource = if (installedWatch == null) null else stillTrusted
    }

    private class ProtectedAttempt(
        val watch: AndroidPluginAccountWatch,
        val capture: AndroidPluginAccountCapture,
        val token: String,
        val account: String,
    )

    private class LoginProof(val account: String, val tokenDigest: String)

    private class LoginAttempt(
        val watch: AndroidPluginAccountWatch,
        val capture: AndroidPluginAccountCapture,
        val account: String,
    )

    private fun loginAttempt(request: Request): LoginAttempt? {
        val url = request.url
        if (request.method != "POST" || !url.isHttps || url.host != "account-api.zaimanhua.com" ||
            url.port != 443 || url.encodedPath != "/v1/login/passwd"
        ) {
            return null
        }
        val form = request.body as? FormBody ?: return null
        val index = (0 until form.size).singleOrNull { form.name(it) == "username" } ?: return null
        val account = form.value(index).takeIf { it.isNotBlank() } ?: return null
        val attempt = synchronized(lock) {
            val watch = installedWatch ?: return null
            val slot = slots[watch.identity] ?: return null
            if (slot.currentAccount() != account) return null
            LoginAttempt(watch, begin(watch), account)
        }
        return attempt.takeIf { isInstalledWatchCurrent(it.watch) }
    }

    private fun recordLoginProof(attempt: LoginAttempt, response: Response) {
        // A chapter can be public. Require the signed plugin's account endpoint to have issued
        // the exact token that later appears in both its preference node and the chapter request.
        if (!isInstalledWatchCurrent(attempt.watch)) return
        val result = observeOrNull {
            val peek = response.peekBody(MAX_LOGIN_BODY_BYTES)
            val body = if (response.header("Content-Encoding").equals("gzip", ignoreCase = true)) {
                GzipSource(peek.source()).buffer().use {
                    if (it.request(MAX_LOGIN_BODY_BYTES + 1L)) return
                    it.readUtf8()
                }
            } else {
                peek.string()
            }
            Json.parseToJsonElement(body) as? JsonObject
        } ?: return
        if ((result["errno"] as? JsonPrimitive)?.intOrNull != 0) return
        val user = (result["data"] as? JsonObject)?.get("user") as? JsonObject ?: return
        val token = (user["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: return
        if (!isInstalledWatchCurrent(attempt.watch)) return
        synchronized(lock) {
            val slot = slots[attempt.watch.identity] ?: return
            if (slot.operation == attempt.capture.operation && installedWatch === attempt.watch &&
                slot.currentAccount() == attempt.account
            ) {
                slot.loginProof = LoginProof(attempt.account, sha256Hex(token))
            }
        }
    }

    private fun matchingProtectedRequest(request: Request): ProtectedAttempt? {
        val url = request.url
        if (request.method != "GET" || !url.isHttps || url.host != "v4api.zaimanhua.com" || url.port != 443 ||
            !chapterPath.matches(url.encodedPath)
        ) {
            return null
        }
        val bearer = request.headers("Authorization").singleOrNull()?.takeIf { it.startsWith("Bearer ") }
            ?.removePrefix("Bearer ")?.takeIf { it.isNotBlank() } ?: return null
        val digest = sha256Hex(bearer)
        val attempt = synchronized(lock) {
            val watch = installedWatch ?: return null
            val slot = slots[watch.identity] ?: return null
            val proof = slot.loginProof ?: return null
            if (proof.tokenDigest != digest || slot.currentAccount() != proof.account) return null
            val current = try {
                slot.preferences.getString(watch.declaration.tokenKey, null)
            } catch (_: ClassCastException) {
                return null
            }
            if (current != bearer) return null
            ProtectedAttempt(watch, begin(watch), bearer, proof.account)
        }
        return attempt.takeIf { isInstalledWatchCurrent(it.watch) }
    }

    private fun Slot.currentAccount(): String? = try {
        watch.declaration.accountKey?.let { preferences.getString(it, null) }
    } catch (_: ClassCastException) {
        null
    }

    private fun isInstalledWatchCurrent(watch: AndroidPluginAccountWatch): Boolean {
        val (source, verify) = synchronized(lock) {
            if (installedWatch !== watch) return false
            val source = slots[watch.identity]?.sourceRef?.get() ?: return false
            source to (verifyInstalledSource ?: return false)
        }
        return observeOrNull { verify(source) } == true
    }

    private fun isWatchCurrent(watch: AndroidPluginAccountWatch): Boolean =
        !synchronized(lock) { installedWatch === watch } || isInstalledWatchCurrent(watch)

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

    internal fun currentWatch(source: ConfigurableSource): AndroidPluginAccountWatch? =
        synchronized(lock) { slots.values.singleOrNull { it.sourceRef.get() === source }?.watch }
            ?.takeIf(::isWatchCurrent)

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
        val watch = currentWatch(source) ?: return
        val triggerKeys = watch.declaration.accountTriggerKeys

        fun attach(group: PreferenceGroup) {
            group.forEach { pref: Preference ->
                if (pref is PreferenceGroup) {
                    attach(pref)
                }
                val key = pref.key
                if (key != null && key in triggerKeys) {
                    val original = pref.onPreferenceChangeListener
                    pref.setOnPreferenceChangeListener { preference, newValue ->
                        if (currentWatch(source) !== watch) return@setOnPreferenceChangeListener false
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
        if (currentWatch(source) == null) return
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
                slot.loginProof = null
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
        expectedToken: String? = null,
        expectedAccount: String? = null,
    ): AndroidPluginAccountObservation {
        if (!isWatchCurrent(watch)) return AndroidPluginAccountObservation.Stale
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
        if (expectedToken != null && token != expectedToken) return AndroidPluginAccountObservation.Stale
        val accountValue = declaration.accountKey?.let { prefs.getString(it, "").orEmpty() }.orEmpty()
        if (expectedAccount != null && accountValue != expectedAccount) {
            return AndroidPluginAccountObservation.Stale
        }
        if (!isWatchCurrent(watch)) return AndroidPluginAccountObservation.Stale

        return synchronized(lock) {
            val slot = slots[watch.identity] ?: return@synchronized AndroidPluginAccountObservation.Stale
            if (capture.identity != watch.identity || capture.operation != slot.operation) {
                return@synchronized AndroidPluginAccountObservation.Stale
            }
            if (slot.sourceRef.get() == null) {
                return@synchronized AndroidPluginAccountObservation.Stale
            }
            if (!httpSuccess || responseCode !in 200..299 || token.isBlank()) {
                val denied = responseCode == 401 || responseCode == 403
                if (token.isBlank() || denied) {
                    slot.authenticatedEpoch = null
                    slot.authenticatedAccount = SourceSessionAccountIdentity.Unknown
                    slot.authenticatedTokenDigest = null
                }
                if (denied) {
                    slot.loginProof = null
                    slot.operation = ++operation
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
        if (!isWatchCurrent(watch)) return AndroidPluginAccountObservation.Stale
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

        val (token, accountValue) = observeOrNull {
            prefs.getString(declaration.tokenKey, "").orEmpty() to
                declaration.accountKey?.let { prefs.getString(it, "").orEmpty() }.orEmpty()
        } ?: return AndroidPluginAccountObservation.NeedsAdapter
        if (!isWatchCurrent(watch)) return AndroidPluginAccountObservation.Stale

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
    internal const val ZAIMANHUA_SOURCE_ID = 524579092615598717L
    internal const val ZAIMANHUA_VERSION_CODE = 106002L
    private const val MAX_LOGIN_BODY_BYTES = 8_192L
    private val chapterPath = Regex("/app/v1/comic/chapter/[^/]+")
}
