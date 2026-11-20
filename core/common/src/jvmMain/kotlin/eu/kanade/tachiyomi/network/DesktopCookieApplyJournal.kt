package eu.kanade.tachiyomi.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Single-profile non-secret recovery marker; Cookie values never belong in this file. */
class DesktopCookieApplyJournal(
    private val directory: File,
    private val replace: (Path, Path) -> Unit = { source, target ->
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    },
    private val delete: (Path) -> Unit = { Files.deleteIfExists(it) },
) {
    fun read(): CookieApplyRecord? = sanitized { locked { it.read() } }

    fun compareAndSet(expected: CookieApplyRecord?, value: CookieApplyRecord?): Boolean = sanitized {
        locked {
            it.compareAndSet(expected, value)
        }
    }

    /** Shared with the master Jar so checking marker ownership and replacing authority cannot race. */
    internal fun <T> locked(action: (Access) -> T): T {
        val root = sanitized { directory.canonicalFile.toPath() }
        return synchronized(locks.computeIfAbsent(root.toString()) { Any() }) {
            sanitized { Files.createDirectories(root) }
            sanitized { RandomAccessFile(root.resolve(".lock").toFile(), "rw") }.use { file ->
                val lock = sanitized { file.channel.tryLock() ?: throw CookieApplyJournalException() }
                lock.use { action(Access(root)) }
            }
        }
    }

    private fun <T> sanitized(action: () -> T): T = try {
        action()
    } catch (_: Exception) {
        throw CookieApplyJournalException()
    }

    internal inner class Access(private val root: Path) {
        private val target = root.resolve("prepared.json")
        private val binding = MessageDigest.getInstance("SHA-256").digest(root.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        fun read(): CookieApplyRecord? {
            val attributes = try {
                Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return null
            }
            check(attributes.isRegularFile && attributes.size() in 1..MAX_BYTES.toLong())
            val bytes = Files.newInputStream(target).use { it.readNBytes(MAX_BYTES + 1) }
            check(bytes.size in 1..MAX_BYTES)
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val envelope = json.decodeFromString<Envelope>(text)
            check(envelope.version == 1 && envelope.profileBinding == binding)
            return freeze(envelope.record).also(::validate)
        }

        fun compareAndSet(expected: CookieApplyRecord?, value: CookieApplyRecord?): Boolean {
            val frozenExpected = expected?.let(::freeze)
            val frozenValue = value?.let(::freeze)?.also(::validate)
            if (read() != frozenExpected) return false
            if (frozenExpected == frozenValue) return true
            try {
                if (frozenValue == null) {
                    delete(target)
                } else {
                    val bytes = json.encodeToString(Envelope(1, binding, frozenValue)).toByteArray(Charsets.UTF_8)
                    check(bytes.size <= MAX_BYTES)
                    val staged = Files.createTempFile(root, ".prepared-", ".tmp")
                    try {
                        RandomAccessFile(staged.toFile(), "rw").use {
                            it.write(bytes)
                            it.fd.sync()
                        }
                        replace(staged, target)
                    } finally {
                        Files.deleteIfExists(staged)
                    }
                }
            } catch (_: Exception) {
                // A rename/delete may have committed before its caller reported failure.
                if (read() != frozenValue) throw CookieApplyJournalException()
            }
            check(read() == frozenValue)
            return true
        }
    }

    override fun toString(): String = "DesktopCookieApplyJournal(<redacted>)"

    internal fun verified(value: CookieApplyRecord): CookieApplyRecord = freeze(value).also(::validate)

    internal fun preflight(value: CookieApplyRecord): CookieRejection? {
        if (value.domains.size > 256 || value.scope.allowedHosts.size > 64 ||
            value.operationId.length > 256 || value.scope.id.length > 256 || (value.projectionId?.length ?: 0) > 256 ||
            (value.materialParticipantId?.length ?: 0) > 256
        ) {
            return CookieRejection.BudgetExceeded
        }
        return try {
            val frozen = verified(value)
            if (json.encodeToString(Envelope(1, "0".repeat(64), frozen)).toByteArray(Charsets.UTF_8).size >
                MAX_BYTES
            ) {
                CookieRejection.BudgetExceeded
            } else {
                null
            }
        } catch (_: Exception) {
            CookieRejection.InvalidSnapshot
        }
    }

    private fun freeze(value: CookieApplyRecord) = value.copy(
        scope = value.scope.copy(allowedHosts = value.scope.allowedHosts.toSet()),
        domains = value.domains.toSet(),
    )

    private fun validate(value: CookieApplyRecord) {
        val reference = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")
        check(value.operationId.matches(reference) && value.scope.id.matches(reference))
        check(value.projectionId == null || value.projectionId.matches(reference))
        check(value.materialParticipantId == null || value.materialParticipantId.matches(reference))
        check(value.committedRevision == null || value.committedRevision >= 0)
        check(value.scope.allowedHosts.size in 1..64 && value.domains.size in 1..256)
        check(value.scope.allowedHosts.all { SourceSessionMerge.canonicalCookieDomain(it) == it })
        check(
            value.domains.all { domain ->
                SourceSessionMerge.canonicalCookieDomain(domain.canonicalDomain) == domain.canonicalDomain &&
                    value.scope.allowedHosts.any { host ->
                        host == domain.canonicalDomain ||
                            (domain.includeSubdomains && host.endsWith(".${domain.canonicalDomain}"))
                    }
            },
        )
    }

    @Serializable
    private data class Envelope(val version: Int, val profileBinding: String, val record: CookieApplyRecord) {
        override fun toString(): String = "CookieJournalEnvelope(<redacted>)"
    }

    companion object {
        private const val MAX_BYTES = 64 * 1024
        private val locks = ConcurrentHashMap<String, Any>()
        private val json = Json
    }
}

class CookieApplyJournalException : IllegalStateException("Cookie recovery metadata is unavailable or invalid")
