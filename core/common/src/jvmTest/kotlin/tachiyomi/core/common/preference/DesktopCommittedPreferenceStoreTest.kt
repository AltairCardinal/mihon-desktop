package tachiyomi.core.common.preference

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.prefs.Preferences

class DesktopCommittedPreferenceStoreTest {
    @Test
    fun `committed string is visible after reopening and raw reads preserve false`() {
        val node = Preferences.userRoot().node("mihon-committed-test-${UUID.randomUUID()}")
        try {
            val store = DesktopPreferenceStore(node)
            assertNull(store.readStringUnrepaired("missing"))
            store.putCommittedString("barrier", "v1|0|revision")
            assertEquals("v1|0|revision", DesktopPreferenceStore(node).readStringUnrepaired("barrier"))
            store.getBoolean("legacy", true).set(false)
            assertEquals(false, store.readBooleanUnrepaired("legacy"))
            assertEquals("false", store.readStringUnrepaired("legacy"))
        } finally {
            node.removeNode()
        }
    }
}
