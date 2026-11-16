package mihon.domain.sync.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.CommittedPreferenceStore
import tachiyomi.core.common.preference.DesktopPreferenceStore
import tachiyomi.core.common.preference.Preference
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.prefs.Preferences

class SourceSessionPreferencesTest {
    private val source = SourceSessionPreferences.SourceKey("space", 1, 73, "extension.test", "signer-a")

    @Test
    fun `missing switches default enabled and explicit false survives reopening`() = fixture { store ->
        val preferences = SourceSessionPreferences(store)
        assertTrue(preferences.global().requested)
        assertTrue(preferences.source(source).requested)
        preferences.setGlobal(false)
        preferences.setSource(source, false)
        val reopened = SourceSessionPreferences(store)
        assertFalse(reopened.global().requested)
        assertFalse(reopened.source(source).requested)
        assertTrue(store.getAll().keys.all { Preference.isAppState(it) && it.length <= 80 })
    }

    @Test
    fun `source switches isolate space generation source package and signing identity`() = fixture { store ->
        val preferences = SourceSessionPreferences(store)
        preferences.setSource(source, false)
        listOf(
            source.copy(spaceId = "other"),
            source.copy(generation = 2),
            source.copy(sourceId = 74),
            source.copy(ownerPackage = "other.extension"),
            source.copy(signer = "signer-b"),
        ).forEach { assertTrue(preferences.source(it).requested) }
        assertFalse(preferences.source(source).requested)
    }

    @Test
    fun `disable and reenable cannot restore an old admission revision even across restart`() = fixture { store ->
        val preferences = SourceSessionPreferences(store)
        val global = preferences.global()
        val perSource = preferences.source(source)
        preferences.setGlobal(false)
        preferences.setSource(source, false)
        val reopened = SourceSessionPreferences(store)
        assertNotEquals(global.revision, reopened.global().revision)
        assertNotEquals(perSource.revision, reopened.source(source).revision)
        reopened.setGlobal(true)
        reopened.setSource(source, true)
        assertTrue(reopened.global().requested)
        assertTrue(reopened.source(source).requested)
        assertNotEquals(global.revision, reopened.global().revision)
        assertNotEquals(perSource.revision, reopened.source(source).revision)
        assertEquals(reopened.global(), SourceSessionPreferences(store).global())
    }

    @Test
    fun `legacy explicit false is preserved and corrupt policy cannot silently enable`() = fixture { store ->
        val key = Preference.appStateKey("sync_source_sessions")
        store.getBoolean(key, true).set(false)
        assertFalse(SourceSessionPreferences(store).global().requested)
        store.getString(key, "").set("v1|1|corrupt")
        assertThrows(SourceSessionPolicyStorageException::class.java) { SourceSessionPreferences(store).global() }
    }

    @Test
    fun `failed durable write cannot grant from the changed in memory value`() = fixture { store ->
        val failing = object : CommittedPreferenceStore by store {
            override fun putCommittedString(key: String, value: String) {
                store.putCommittedString(key, value)
                throw IllegalStateException("synthetic flush failure")
            }
        }
        val preferences = SourceSessionPreferences(failing)
        assertThrows(SourceSessionPolicyStorageException::class.java) { preferences.setGlobal(true) }
        assertThrows(SourceSessionPolicyStorageException::class.java) { preferences.global() }
        assertThrows(SourceSessionPolicyStorageException::class.java) { preferences.source(source) }
        assertThrows(SourceSessionPolicyStorageException::class.java) { SourceSessionPreferences(failing).global() }
    }

    @Test
    fun `native boolean false is read without a destructive primitive preference repair`() = fixture { store ->
        val nativeBoolean = object : CommittedPreferenceStore by store {
            override fun readStringUnrepaired(key: String): String? = throw ClassCastException("native Boolean")
            override fun readBooleanUnrepaired(key: String): Boolean = false
        }
        assertFalse(SourceSessionPreferences(nativeBoolean).global().requested)
        assertTrue(store.getAll().isEmpty())
    }

    @Test
    fun `a reader cannot admit a value while its durable write is still unresolved`() = fixture { store ->
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val pending = object : CommittedPreferenceStore by store {
            override fun putCommittedString(key: String, value: String) {
                store.putCommittedString(key, value)
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw IllegalStateException("synthetic unresolved commit")
            }
        }
        val preferences = SourceSessionPreferences(pending)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit { preferences.setGlobal(true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val reader = executor.submit<SourceSessionPreferences.Flag> {
                started.countDown()
                preferences.global()
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { reader.get(100, TimeUnit.MILLISECONDS) }
            release.countDown()
            assertTrue(
                assertThrows(ExecutionException::class.java) { writer.get(5, TimeUnit.SECONDS) }
                    .cause is SourceSessionPolicyStorageException,
            )
            assertTrue(
                assertThrows(ExecutionException::class.java) { reader.get(5, TimeUnit.SECONDS) }
                    .cause is SourceSessionPolicyStorageException,
            )
            assertThrows(SourceSessionPolicyStorageException::class.java) { SourceSessionPreferences(pending).global() }
        } finally {
            release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `raw read failures expose only a fixed policy repair error`() = fixture { store ->
        listOf(false, true).forEach { nativeBoolean ->
            val broken = object : CommittedPreferenceStore by store {
                override fun readStringUnrepaired(key: String): String? {
                    if (nativeBoolean) throw ClassCastException("synthetic native value")
                    throw IllegalStateException("private-canary")
                }
                override fun readBooleanUnrepaired(key: String): Boolean? =
                    throw IllegalStateException("private-canary")
            }
            val failure = assertThrows(SourceSessionPolicyStorageException::class.java) {
                SourceSessionPreferences(broken).global()
            }
            assertFalse(failure.toString().contains("private-canary"))
            assertEquals(null, failure.cause)
        }
    }

    @Test
    fun `present empty policy is corrupt and cannot be repaired into default enabled`() = fixture { store ->
        val key = Preference.appStateKey("sync_source_sessions")
        store.putCommittedString(key, "")
        assertThrows(SourceSessionPolicyStorageException::class.java) { SourceSessionPreferences(store).global() }
        assertEquals("", store.readStringUnrepaired(key), "The corrupt value must remain available for repair")
    }

    private fun fixture(block: (DesktopPreferenceStore) -> Unit) {
        val node = Preferences.userRoot().node("mihon-test-source-policy-${UUID.randomUUID()}")
        try {
            block(DesktopPreferenceStore(node))
        } finally {
            node.removeNode()
        }
    }
}
