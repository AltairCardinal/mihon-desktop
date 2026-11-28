package mihon.desktop.extension

import kotlinx.coroutines.runBlocking
import mihon.desktop.platform.CredentialBackend
import mihon.desktop.sync.DesktopSyncSecureStore
import mihon.domain.sync.security.SyncSecureStore
import mihon.domain.sync.security.SyncSecureStoreException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class CreativeComicMaterialSettlementTest {
    @Test
    fun `encrypted stage reopens and compacts into an idempotent receipt`(@TempDir root: File) = runBlocking {
        val backend = Backend()
        val store = DesktopSyncSecureStore(root, backend)
        assertTrue(store.compareAndSet(ACTIVE_KEY, null, "synthetic-before"))
        assertTrue(CreativeComicMaterialSettlement(store).stage("op-one", "synthetic-before", "synthetic-after"))
        assertEquals("synthetic-before", store.read(ACTIVE_KEY))
        assertTrue(root.listFiles()!!.all { !it.readText().contains("synthetic-") })
        assertTrue(backend.values.values.all { it.length < 100 })
        val reopenedStore = DesktopSyncSecureStore(root, backend)
        val reopened = CreativeComicMaterialSettlement(reopenedStore)
        assertTrue(reopened.settle("op-one", committed = true))
        assertEquals("synthetic-after", reopenedStore.read(ACTIVE_KEY))
        val receipt = checkNotNull(reopenedStore.read(STAGING_KEY))
        assertFalse(receipt.contains("synthetic-before") || receipt.contains("synthetic-after"))
        assertTrue(CreativeComicMaterialSettlement(DesktopSyncSecureStore(root, backend)).settle("op-one", true))
        assertFalse(reopened.settle("op-one", false))
        assertFalse(reopened.settle("different-op", true))
        assertTrue(reopened.settle("different-op", false))
    }

    @Test
    fun `newer active material preserves the pending preimage and can be repaired explicitly`(@TempDir root: File) =
        runBlocking {
            val store = DesktopSyncSecureStore(root, Backend())
            assertTrue(store.compareAndSet(ACTIVE_KEY, null, "synthetic-before"))
            val settlement = CreativeComicMaterialSettlement(store)
            assertTrue(settlement.stage("op-one", "synthetic-before", "synthetic-after"))
            assertTrue(store.compareAndSet(ACTIVE_KEY, "synthetic-before", "synthetic-newer"))
            assertFalse(settlement.settle("op-one", true))
            assertEquals("synthetic-newer", store.read(ACTIVE_KEY))
            val pending = checkNotNull(store.read(STAGING_KEY))
            assertTrue(pending.contains("synthetic-before") && pending.contains("synthetic-after"))
            assertFalse(settlement.stage("op-two", "synthetic-newer", "synthetic-other"))
            assertEquals(pending, store.read(STAGING_KEY))
            assertTrue(store.compareAndSet(ACTIVE_KEY, "synthetic-newer", "synthetic-before"))
            assertTrue(settlement.settle("op-one", true))
            assertEquals("synthetic-after", store.read(ACTIVE_KEY))
        }

    @Test
    fun `uncommitted compensation preserves the old material and permits a later prepared operation`(
        @TempDir root: File,
    ) =
        runBlocking {
            val store = DesktopSyncSecureStore(root, Backend())
            assertTrue(store.compareAndSet(ACTIVE_KEY, null, "synthetic-before"))
            val settlement = CreativeComicMaterialSettlement(store)
            assertTrue(settlement.stage("op-one", "synthetic-before", "synthetic-after"))
            assertTrue(settlement.settle("op-one", false))
            assertEquals("synthetic-before", store.read(ACTIVE_KEY))
            assertTrue(settlement.settle("op-one", false))
            assertFalse(settlement.settle("op-one", true))
            assertTrue(settlement.stage("op-two", "synthetic-before", "synthetic-later"))
            assertTrue(settlement.settle("op-two", true))
            assertEquals("synthetic-later", store.read(ACTIVE_KEY))
        }

    @Test
    fun `wrong operation cannot settle an active stage and missing stage only permits compensation`(
        @TempDir root: File,
    ) =
        runBlocking {
            val store = DesktopSyncSecureStore(root, Backend())
            val settlement = CreativeComicMaterialSettlement(store)
            assertTrue(settlement.settle("not-staged", false))
            assertFalse(settlement.settle("not-staged", true))
            assertTrue(settlement.stage("op-one", null, "synthetic-after"))
            val pending = store.read(STAGING_KEY)
            assertTrue(settlement.stage("op-one", null, "synthetic-after"))
            assertFalse(settlement.stage("op-one", null, "synthetic-different"))
            assertFalse(settlement.settle("wrong-operation", false))
            assertFalse(settlement.settle("wrong-operation", true))
            assertEquals(pending, store.read(STAGING_KEY))
            assertEquals(null, store.read(ACTIVE_KEY))
        }

    @Test
    fun `a reported failure after active replacement retains recovery material until a verified retry`(
        @TempDir root: File,
    ) =
        runBlocking {
            val backend = Backend()
            val store = DesktopSyncSecureStore(root, backend)
            assertTrue(store.compareAndSet(ACTIVE_KEY, null, "synthetic-before"))
            val faulty = object : SyncSecureStore by store {
                var fail = true
                override suspend fun compareAndSet(key: String, expected: String?, value: String?): Boolean {
                    val changed = store.compareAndSet(key, expected, value)
                    if (key == ACTIVE_KEY && changed && fail) {
                        fail = false
                        throw SyncSecureStoreException()
                    }
                    return changed
                }
            }
            val settlement = CreativeComicMaterialSettlement(faulty)
            assertTrue(settlement.stage("op-one", "synthetic-before", "synthetic-after"))
            assertFalse(settlement.settle("op-one", true))
            assertEquals("synthetic-after", store.read(ACTIVE_KEY))
            assertTrue(checkNotNull(store.read(STAGING_KEY)).contains("synthetic-before"))
            assertTrue(CreativeComicMaterialSettlement(DesktopSyncSecureStore(root, backend)).settle("op-one", true))
            assertFalse(checkNotNull(store.read(STAGING_KEY)).contains("synthetic-before"))
        }

    private class Backend : CredentialBackend {
        val values = ConcurrentHashMap<String, String>()
        override fun save(account: String, secret: CharArray) {
            values[account] = secret.concatToString()
        }
        override fun load(account: String): CharArray? = values[account]?.toCharArray()
        override fun delete(account: String) {
            values.remove(account)
        }
    }

    companion object {
        private const val ACTIVE_KEY = CreativeComicBrowserStorage.RECORD_KEY
        private const val STAGING_KEY = CreativeComicMaterialSettlement.STAGING_KEY
    }
}
