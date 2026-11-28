package tachiyomi.core.common.preference

import android.content.Context
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidCommittedPreferenceStoreTest {
    @Test
    fun `committed barrier uses commit and raw mismatch does not delete native false`() {
        val app = RuntimeEnvironment.getApplication()
        val backing = app.getSharedPreferences("committed-${System.nanoTime()}", Context.MODE_PRIVATE)
        val preferences = RecordingPreferences(backing)
        val store = AndroidPreferenceStore(app, preferences)
        store.putCommittedString("barrier", "v1|0|revision")
        assertEquals(1, preferences.commits)
        assertEquals(0, preferences.applies)
        assertEquals("v1|0|revision", AndroidPreferenceStore(app, backing).readStringUnrepaired("barrier"))
        backing.edit().putBoolean("legacy", false).commit()
        assertThrows(ClassCastException::class.java) { store.readStringUnrepaired("legacy") }
        assertFalse(store.readBooleanUnrepaired("legacy")!!)
        assertEquals(false, backing.getBoolean("legacy", true))
    }

    @Test
    fun `commit failure is reported instead of acknowledging the barrier`() {
        val app = RuntimeEnvironment.getApplication()
        val backing = app.getSharedPreferences("failed-commit-${System.nanoTime()}", Context.MODE_PRIVATE)
        val preferences = RecordingPreferences(backing, failCommit = true)
        val store = AndroidPreferenceStore(app, preferences)
        assertThrows(IllegalStateException::class.java) { store.putCommittedString("barrier", "v1|0|revision") }
        assertEquals(1, preferences.commits)
    }

    private class RecordingPreferences(
        private val delegate: SharedPreferences,
        private val failCommit: Boolean = false,
    ) : SharedPreferences by delegate {
        var commits = 0
        var applies = 0

        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String, value: String?): SharedPreferences.Editor {
                    editor.putString(key, value)
                    return this
                }

                override fun commit(): Boolean {
                    commits++
                    return !failCommit && editor.commit()
                }

                override fun apply() {
                    applies++
                    editor.apply()
                }
            }
        }
    }
}
