package eu.kanade.tachiyomi.network

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class DesktopCookieClearMaterialTransactionTest {
    private val url = "https://reader.example.com/".toHttpUrl()
    private val scope = CookieScope("material-clear", setOf(url.host))
    private val participantId = "test.clear-material.v1"

    @Test
    fun `clear stages after durable marker and settles material after native tombstone`(
        @TempDir root: Path,
    ) = runBlocking {
        val jar = seeded(root)
        val baseline = jar.snapshot(scope)
        val stamp = jar.loadForObservation(url).clearStamp
        val order = mutableListOf<String>()
        val projection = projection { target ->
            assertTrue(target.cookies.isEmpty())
            assertTrue(target.epoch != baseline.epoch)
            order += "native"
        }
        val participant = CookieApplyMaterialParticipant { operation, committed ->
            assertEquals("clear-material", operation)
            assertTrue(committed)
            assertThrows(IOException::class.java) { jar.get(url) }
            order += "material"
            true
        }
        val result = transaction(jar, projection, participant).clearWithMaterial(
            "clear-material",
            projection.id,
            scope,
            baseline.revision,
            baseline.epoch,
            materialParticipantId = participantId,
            stage = {
                val target = assertInstanceOf(CookieApplyInspection.Target::class.java, jar.inspect())
                assertFalse(target.committed)
                assertEquals(participantId, target.record.materialParticipantId)
                assertThrows(IOException::class.java) { jar.get(url) }
                order += "stage"
                true
            },
            tryClaim = {
                order += "claim"
                true
            },
        )
        assertInstanceOf(CookieApplyResult.Applied::class.java, result)
        assertEquals(listOf("claim", "stage", "native", "material"), order)
        assertEquals(CookieApplyStatus.Ready, jar.status.value)
        assertTrue(jar.get(url).isEmpty())
        assertNull(jar.saveForObservation(url, emptyList(), stamp))
    }

    @Test
    fun `failed participant keeps clear gated across restart until the same material group settles`(
        @TempDir root: Path,
    ) = runBlocking {
        val jar = seeded(root)
        val baseline = jar.snapshot(scope)
        val projection = projection { assertTrue(it.cookies.isEmpty()) }
        val failing = CookieApplyMaterialParticipant { _, _ -> false }
        assertInstanceOf(
            CookieApplyResult.Pending::class.java,
            transaction(jar, projection, failing).clearWithMaterial(
                "clear-restart",
                projection.id,
                scope,
                baseline.revision,
                baseline.epoch,
                materialParticipantId = participantId,
                stage = { true },
            ),
        )
        val reopened = DesktopCookieJar(root.resolve("cookies.json").toFile())
        assertThrows(IOException::class.java) { reopened.get(url) }
        var settled = false
        val recovered = CookieApplyMaterialParticipant { operation, committed ->
            assertEquals("clear-restart", operation)
            assertTrue(committed)
            settled = true
            true
        }
        assertInstanceOf(CookieApplyResult.Applied::class.java, transaction(reopened, projection, recovered).recover())
        assertTrue(settled)
        assertTrue(reopened.get(url).isEmpty())
        assertEquals(CookieApplyStatus.Ready, reopened.status.value)
    }

    @Test
    fun `failed staging compensates complete old authority and material without clearing`(
        @TempDir root: Path,
    ) = runBlocking {
        val jar = seeded(root)
        val baseline = jar.snapshot(scope)
        var compensated = false
        val projection = projection { assertEquals(baseline.cookies, it.cookies) }
        val participant = CookieApplyMaterialParticipant { _, committed ->
            assertFalse(committed)
            compensated = true
            true
        }
        assertEquals(
            CookieApplyResult.StorageFailure,
            transaction(jar, projection, participant).clearWithMaterial(
                "clear-stage-failed",
                projection.id,
                scope,
                baseline.revision,
                baseline.epoch,
                materialParticipantId = participantId,
                stage = { false },
            ),
        )
        assertTrue(compensated)
        assertAuthority(baseline, jar.snapshot(scope))
        assertEquals(CookieApplyStatus.Ready, jar.status.value)
    }

    @Test
    fun `failed master clear compensates old Cookie and material together`(@TempDir root: Path) = runBlocking {
        val initial = seeded(root)
        initial.receiveSetCookie(url, listOf("persisted=synthetic; Path=/; Max-Age=3600; SameSite=Strict"))
        var failNext = true
        val jar = DesktopCookieJar(root.resolve("cookies.json").toFile(), { source, target ->
            if (failNext) {
                failNext = false
                throw IOException("Controlled material clear failure")
            }
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        })
        val baseline = jar.snapshot(scope)
        val order = mutableListOf<String>()
        val projection = projection {
            assertEquals(baseline.cookies, it.cookies)
            order += "native-old"
        }
        val participant = CookieApplyMaterialParticipant { _, committed ->
            assertFalse(committed)
            order += "material-old"
            true
        }
        assertEquals(
            CookieApplyResult.StorageFailure,
            transaction(jar, projection, participant).clearWithMaterial(
                "clear-master-failed",
                projection.id,
                scope,
                baseline.revision,
                baseline.epoch,
                materialParticipantId = participantId,
                stage = {
                    order += "stage"
                    true
                },
            ),
        )
        assertEquals(listOf("stage", "native-old", "material-old"), order)
        assertAuthority(baseline, jar.snapshot(scope))
        assertEquals(CookieApplyStatus.Ready, jar.status.value)
        assertEquals(baseline.cookies, DesktopCookieJar(root.resolve("cookies.json").toFile()).snapshot(scope).cookies)
    }

    @Test
    fun `rejected revision and unclaimed clear cannot stage or settle material`(@TempDir root: Path) = runBlocking {
        val jar = seeded(root)
        val baseline = jar.snapshot(scope)
        val projection = projection { error("No projection is admitted") }
        val participant = CookieApplyMaterialParticipant { _, _ -> error("No material settlement is admitted") }
        val coordinator = transaction(jar, projection, participant)
        assertEquals(
            CookieApplyResult.Rejected(CookieRejection.RevisionMismatch),
            coordinator.clearWithMaterial(
                "clear-stale",
                projection.id,
                scope,
                baseline.revision + 1,
                baseline.epoch,
                materialParticipantId = participantId,
                stage = { error("No staging is admitted") },
            ),
        )
        assertEquals(
            CookieApplyResult.Cancelled,
            coordinator.clearWithMaterial(
                "clear-cancelled",
                projection.id,
                scope,
                baseline.revision,
                baseline.epoch,
                materialParticipantId = participantId,
                stage = { error("No staging is admitted") },
                tryClaim = { false },
            ),
        )
        assertAuthority(baseline, jar.snapshot(scope))
        assertEquals(CookieApplyStatus.Ready, jar.status.value)
    }

    private fun seeded(root: Path): DesktopCookieJar = DesktopCookieJar(root.resolve("cookies.json").toFile()).also {
        it.receiveSetCookie(url, listOf("session=synthetic; Path=/; SameSite=Strict"))
    }

    private fun assertAuthority(expected: CookieSnapshot, actual: CookieSnapshot) {
        assertEquals(expected.cookies, actual.cookies)
        assertEquals(expected.revision, actual.revision)
        assertEquals(expected.epoch, actual.epoch)
    }

    private fun projection(check: (CookieSnapshot) -> Unit): CookieProjectionPort = object : CookieProjectionPort {
        override val id = "clear-projection"
        override suspend fun replaceScope(operationId: String, target: CookieSnapshot): CookieProjectionResult {
            check(target)
            return CookieProjectionResult.Applied
        }
    }

    private fun transaction(
        jar: DesktopCookieJar,
        projection: CookieProjectionPort,
        participant: CookieApplyMaterialParticipant,
    ) = CookieApplyTransaction(
        jar,
        { projection },
        materialParticipantResolver = { if (it == participantId) participant else null },
    )
}
