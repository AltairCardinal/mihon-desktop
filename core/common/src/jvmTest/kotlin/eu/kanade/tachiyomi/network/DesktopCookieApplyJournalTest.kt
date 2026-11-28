package eu.kanade.tachiyomi.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

class DesktopCookieApplyJournalTest {
    @Test
    fun `material participant identity is persisted and invalid references preserve the prior marker`(
        @TempDir root: Path,
    ) {
        val journal = DesktopCookieApplyJournal(root.toFile())
        val before = record("material-op").copy(materialParticipantId = "material-owner")
        assertTrue(journal.compareAndSet(null, before))
        assertEquals(before, DesktopCookieApplyJournal(root.toFile()).read())
        for (id in listOf("", "space reference", "x".repeat(257))) {
            assertThrows(CookieApplyJournalException::class.java) {
                journal.compareAndSet(before, before.copy(materialParticipantId = id))
            }
            assertEquals(before, journal.read())
        }
    }

    @Test
    fun `prepared recovery metadata survives reopening the actual profile directory`(@TempDir root: Path) {
        val record = CookieApplyRecord(
            "operation-1",
            CookieScope("scope-1", setOf("reader.example.com")),
            setOf(CookieApplyDomain("example.com", true)),
            CookieApplyPhase.Prepared,
            "projection-1",
        )
        assertTrue(DesktopCookieApplyJournal(root.toFile()).compareAndSet(null, record))
        assertEquals(record, DesktopCookieApplyJournal(root.toFile()).read())
    }

    @Test
    fun `write and delete reported failures are resolved from the actual durable marker`(@TempDir root: Path) {
        val before = record("op-before")
        val after = record("op-after")
        val normal = DesktopCookieApplyJournal(root.toFile())
        assertTrue(normal.compareAndSet(null, before))
        val failedBefore =
            DesktopCookieApplyJournal(root.toFile(), replace = { _, _ -> throw IOException("secret failure") })
        val error = assertThrows(CookieApplyJournalException::class.java) { failedBefore.compareAndSet(before, after) }
        assertFalse(error.toString().contains("secret"))
        assertNull(error.cause)
        assertEquals(before, normal.read())
        val late = DesktopCookieApplyJournal(root.toFile(), replace = { source, target ->
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            throw IOException("reported after rename")
        })
        assertTrue(late.compareAndSet(before, after))
        assertEquals(after, normal.read())
        val lateDelete = DesktopCookieApplyJournal(root.toFile(), delete = { target ->
            Files.delete(target)
            throw IOException("reported after deletion")
        })
        assertTrue(lateDelete.compareAndSet(after, null))
        assertNull(normal.read())
    }

    @Test
    fun `damaged copied or oversized metadata fails closed without overwriting the prior marker`(@TempDir root: Path) {
        val first = root.resolve("first").toFile()
        val second = root.resolve("second").toFile().also { it.mkdirs() }
        val journal = DesktopCookieApplyJournal(first)
        val record = record("op-1")
        assertTrue(journal.compareAndSet(null, record))
        val marker = first.resolve("prepared.json")
        val bytes = marker.readBytes()
        second.resolve("prepared.json").writeBytes(bytes)
        assertThrows(CookieApplyJournalException::class.java) { DesktopCookieApplyJournal(second).read() }
        marker.writeText("malformed", Charsets.UTF_8)
        assertThrows(CookieApplyJournalException::class.java) { journal.compareAndSet(null, record) }
        assertEquals("malformed", marker.readText(Charsets.UTF_8))
        marker.writeBytes(bytes)
        assertThrows(CookieApplyJournalException::class.java) {
            journal.compareAndSet(record, record.copy(projectionId = "x".repeat(70_000)))
        }
        assertEquals(record, journal.read())
        assertTrue(first.listFiles().orEmpty().none { it.extension == "tmp" })
    }

    private fun record(id: String) = CookieApplyRecord(
        id,
        CookieScope("scope-1", setOf("reader.example.com")),
        setOf(CookieApplyDomain("example.com", true)),
        CookieApplyPhase.Prepared,
        "projection-1",
    )
}
