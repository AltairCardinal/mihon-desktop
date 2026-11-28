package eu.kanade.tachiyomi.network

import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class DesktopCookieClearTransactionTest {
    private val reader = "https://reader.example.com/".toHttpUrl()
    private val sibling = "https://auth.example.com/".toHttpUrl()
    private val child = "https://sub.reader.example.com/".toHttpUrl()
    private val other = "https://other.test/".toHttpUrl()
    private val scope = CookieScope("clear-reader", setOf(reader.host))

    @Test
    fun `native public suffix metadata is rejected without blocking ordinary Cookie access`(@TempDir root: Path) {
        val jar = seeded(root.resolve("cookies.json"))
        val baseline = jar.snapshot(scope)
        assertEquals(
            CookieApplyPrepareResult.Rejected(CookieRejection.InvalidCookie),
            jar.prepareClear(
                "invalid-parent",
                "projection-1",
                scope,
                baseline.revision,
                baseline.epoch,
                setOf(CookieApplyDomain("com", true)),
            ),
        )
        assertEquals(CookieApplyStatus.Ready, jar.status.value)
        assertEquals(setOf("parent", "session"), jar.get(reader).map { it.name }.toSet())
    }

    @Test
    fun `explicit clear atomically removes parent and descendants advances epochs and preserves other Cookies`(
        @TempDir root: Path,
    ) {
        val file = root.resolve("cookies.json").toFile()
        val jar = seeded(file.toPath())
        val before = jar.snapshot(scope)
        val siblingBefore = jar.snapshot(CookieScope("sibling", setOf(sibling.host)))
        val prepared = assertInstanceOf(
            CookieApplyPrepareResult.Prepared::class.java,
            jar.prepareClear("clear-1", "projection-1", scope, before.revision, before.epoch),
        )
        assertThrows(IOException::class.java) { jar.get(reader) }
        assertInstanceOf(CookieApplyCommitResult.Committed::class.java, jar.commit(prepared.record))
        val target = assertInstanceOf(CookieApplyInspection.Target::class.java, jar.inspect("clear-1"))
        assertTrue(target.snapshot.cookies.isEmpty())
        assertNotEquals(before.epoch, target.snapshot.epoch)
        assertNotEquals(siblingBefore.epoch, jar.snapshot(siblingBefore.scope).epoch)
        assertTrue(jar.finish(target.record, target.snapshot))
        assertEquals(emptyList<String>(), jar.get(reader).map { it.name })
        assertEquals(emptyList<String>(), jar.get(child).map { it.name })
        assertEquals(listOf("sibling"), jar.get(sibling).map { it.name })
        assertEquals(listOf("other"), jar.get(other).map { it.name })
        assertEquals(
            CookieCommitResult.Rejected(CookieRejection.EpochMismatch),
            jar.reconcile(before, before),
        )
        val reopened = DesktopCookieJar(file)
        assertTrue(reopened.get(reader).isEmpty())
        assertTrue(reopened.get(child).isEmpty())
        assertEquals(listOf("sibling"), reopened.get(sibling).map { it.name })
    }

    @Test
    fun `native failure keeps clear receipt gated and restart projects cleared authority without session resurrection`(
        @TempDir root: Path,
    ) = runBlocking {
        val file = root.resolve("cookies.json").toFile()
        val jar = seeded(file.toPath())
        val before = jar.snapshot(scope)
        val failing = RecordingProjection(CookieProjectionResult.RetryableFailure)
        val result = CookieApplyTransaction(jar, { failing }).clear(
            "clear-pending",
            failing.id,
            scope,
            before.revision,
            before.epoch,
        )
        assertInstanceOf(CookieApplyResult.Pending::class.java, result)
        assertTrue(failing.targets.single().cookies.isEmpty())
        assertThrows(IOException::class.java) { jar.get(sibling) }
        assertEquals(listOf("other"), jar.get(other).map { it.name })
        val reopened = DesktopCookieJar(file)
        assertThrows(IOException::class.java) { reopened.get(reader) }
        val recovered = RecordingProjection(CookieProjectionResult.Applied)
        assertInstanceOf(
            CookieApplyResult.Applied::class.java,
            CookieApplyTransaction(reopened, {
                recovered
            }).recover(),
        )
        assertTrue(recovered.targets.single().cookies.isEmpty())
        assertTrue(reopened.get(reader).isEmpty())
        assertEquals(listOf("sibling"), reopened.get(sibling).map { it.name })
        assertEquals(CookieApplyStatus.Ready, reopened.status.value)
        assertTrue(!file.readText(Charsets.UTF_8).contains("session-secret-canary"))
    }

    @Test
    fun `failed durable clear restores the complete old group and epoch before native compensation`(
        @TempDir root: Path,
    ) = runBlocking {
        val file = root.resolve("cookies.json")
        seeded(file)
        var armed = true
        val jar = DesktopCookieJar(file.toFile(), { source, target ->
            if (armed) {
                armed = false
                throw IOException("controlled clear persistence failure")
            }
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        })
        val before = jar.snapshot(scope)
        val requestStamp = jar.loadForObservation(reader).clearStamp
        val projection = RecordingProjection(CookieProjectionResult.Applied)
        assertEquals(
            CookieApplyResult.StorageFailure,
            CookieApplyTransaction(jar, {
                projection
            }).clear("clear-failed", projection.id, scope, before.revision, before.epoch),
        )
        assertEquals(1, projection.targets.size, "The real workflow must compensate the failed durable clear")
        assertEquals(setOf("parent", "child"), projection.targets.single().cookies.map { it.name }.toSet())
        assertEquals(before.epoch, jar.snapshot(scope).epoch)
        assertEquals(before.cookies, jar.snapshot(scope).cookies)
        assertEquals(CookieApplyStatus.Ready, jar.status.value)
        assertEquals(listOf("parent"), DesktopCookieJar(file.toFile()).get(reader).map { it.name })
        assertEquals(requestStamp, jar.loadForObservation(reader).clearStamp)
        assertNotNull(
            jar.saveForObservation(
                reader,
                listOf(checkNotNull(Cookie.parse(reader, "response=still-valid; Path=/"))),
                requestStamp,
            ),
        )
    }

    @Test
    fun `foreign clear rejects an old response and new loads retain unrelated RAM without writing back cleared Cookies`(
        @TempDir root: Path,
    ) = runBlocking {
        val file = root.resolve("cookies.json")
        val owner = seeded(file)
        owner.receiveSetCookie(other, listOf("other-session=keep-ram; Path=/; SameSite=Strict"))
        val stamp = owner.loadForObservation(reader).clearStamp
        val foreign = DesktopCookieJar(file.toFile())
        val baseline = foreign.snapshot(scope)
        val projection = RecordingProjection(CookieProjectionResult.Applied)
        assertInstanceOf(
            CookieApplyResult.Applied::class.java,
            CookieApplyTransaction(foreign, {
                projection
            }).clear("clear-foreign", projection.id, scope, baseline.revision, baseline.epoch),
        )
        assertNull(
            owner.saveForObservation(
                reader,
                listOf(checkNotNull(Cookie.parse(reader, "late=must-not-return; Path=/; Max-Age=3600"))),
                stamp,
            ),
        )
        assertTrue(owner.loadForObservation(reader).cookies.isEmpty())
        assertEquals(setOf("other", "other-session"), owner.get(other).map { it.name }.toSet())
        owner.receiveSetCookie(other, listOf("fresh=keep-fresh; Path=/; Max-Age=3600; SameSite=Lax"))
        assertTrue(DesktopCookieJar(file.toFile()).get(reader).isEmpty())
        assertTrue(!file.toFile().readText(Charsets.UTF_8).contains("must-not-return"))
    }

    @Test
    fun `clearing one site preserves an unrelated response already in flight`(@TempDir root: Path) = runBlocking {
        val jar = seeded(root.resolve("cookies.json"))
        val stamp = jar.loadForObservation(other).clearStamp
        val baseline = jar.snapshot(scope)
        val projection = RecordingProjection(CookieProjectionResult.Applied)
        assertInstanceOf(
            CookieApplyResult.Applied::class.java,
            CookieApplyTransaction(jar, {
                projection
            }).clear("clear-unrelated", projection.id, scope, baseline.revision, baseline.epoch),
        )
        assertNotNull(
            jar.saveForObservation(
                other,
                listOf(checkNotNull(Cookie.parse(other, "other-late=keep-late; Path=/; Max-Age=3600"))),
                stamp,
            ),
        )
        assertTrue(jar.get(other).any { it.name == "other-late" })
    }

    private fun seeded(file: Path): DesktopCookieJar = DesktopCookieJar(file.toFile()).also { jar ->
        jar.receiveSetCookie(
            reader,
            listOf("parent=parent-value; Domain=example.com; Path=/; Max-Age=3600; SameSite=Lax"),
        )
        jar.receiveSetCookie(reader, listOf("session=session-secret-canary; Path=/; SameSite=Strict"))
        jar.receiveSetCookie(child, listOf("child=child-value; Path=/; Max-Age=3600; SameSite=Lax"))
        jar.receiveSetCookie(sibling, listOf("sibling=keep-sibling; Path=/; Max-Age=3600; SameSite=Lax"))
        jar.receiveSetCookie(other, listOf("other=keep-other; Path=/; Max-Age=3600; SameSite=Lax"))
    }

    private class RecordingProjection(private val result: CookieProjectionResult) : CookieProjectionPort {
        override val id = "projection-1"
        val targets = mutableListOf<CookieSnapshot>()
        override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
            targets += target
            return result
        }
    }
}
