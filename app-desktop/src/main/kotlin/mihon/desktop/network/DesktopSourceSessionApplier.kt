package mihon.desktop.network

import com.sun.jna.Platform
import eu.kanade.tachiyomi.network.CookieApplyDomain
import eu.kanade.tachiyomi.network.CookieApplyResult
import eu.kanade.tachiyomi.network.CookieApplyTransaction
import eu.kanade.tachiyomi.network.CookieProjectionPort
import eu.kanade.tachiyomi.network.CookieRejection
import eu.kanade.tachiyomi.network.CookieScope
import eu.kanade.tachiyomi.network.CookieSnapshot
import eu.kanade.tachiyomi.network.DesktopCookieJar
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** One workflow owner per managed profile. Registering an already opened projection never starts an engine. */
class DesktopSourceSessionApplier(
    private val cookieJar: DesktopCookieJar,
    configDirectory: File,
) : AutoCloseable {
    private val expectedProjectionId = if (Platform.isMac()) {
        webkitCookieProjectionId(configDirectory)
    } else {
        windowsCookieProjectionId(File(configDirectory, "source-browser/webview2"))
    }
    private val projection = AtomicReference<CookieProjectionPort?>()
    private val bindingLock = Any()

    @Volatile private var active = true
    private val transaction = CookieApplyTransaction(
        store = cookieJar,
        projectionResolver = { id -> projection.get()?.takeIf { it.id == id } },
        isOwnerActive = { active },
    )

    fun bindProjection(port: DesktopCookieProjectionPort): AutoCloseable = synchronized(bindingLock) {
        check(active) { "Cookie profile owner is closed" }
        require(port.id == expectedProjectionId) { "Cookie projection belongs to a different profile" }
        // A new lease has a distinct identity even when the caller reuses the same port object.
        lateinit var binding: CookieProjectionPort
        val leased = port.withLease { active && projection.get() === binding }
        binding = object : CookieProjectionPort by leased {
            override val id = port.id
        }
        check(projection.compareAndSet(null, binding)) { "A Cookie projection is already registered" }
        AutoCloseable { projection.compareAndSet(binding, null) }
    }

    suspend fun apply(
        base: CookieSnapshot,
        web: CookieSnapshot,
        tryClaim: () -> Boolean = {
            true
        },
    ): CookieApplyResult {
        if (!active) return CookieApplyResult.OwnerClosed
        val port = projection.get() ?: return CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
        return transaction.apply(UUID.randomUUID().toString(), port.id, base, web, tryClaim)
    }

    suspend fun retry(operationId: String? = null): CookieApplyResult = transaction.retry(operationId)

    suspend fun clear(
        scope: CookieScope,
        expectedRevision: Long,
        expectedEpoch: String,
        nativeDomains: Set<CookieApplyDomain> = emptySet(),
        tryClaim: () -> Boolean = { true },
        operationId: String = UUID.randomUUID().toString(),
    ): CookieApplyResult {
        if (!active) return CookieApplyResult.OwnerClosed
        val port = projection.get() ?: return CookieApplyResult.Rejected(CookieRejection.NeedsAdapter)
        return transaction.clear(operationId, port.id, scope, expectedRevision, expectedEpoch, nativeDomains, tryClaim)
    }
    suspend fun recover(): CookieApplyResult = transaction.recover()

    override fun close() {
        synchronized(bindingLock) {
            active = false
            projection.set(null)
        }
    }
}

internal fun windowsCookieProjectionId(profileDirectory: File): String =
    "webview2:" + projectionPathHash(profileDirectory)

internal fun webkitCookieProjectionId(configDirectory: File): String = "webkit:" + projectionPathHash(
    File(configDirectory, "source-browser/webkit"),
)

private fun projectionPathHash(directory: File): String = HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(directory.canonicalPath.toByteArray(Charsets.UTF_8)),
)
