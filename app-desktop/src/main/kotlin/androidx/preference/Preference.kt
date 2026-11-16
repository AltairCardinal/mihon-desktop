package androidx.preference

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.tachiyomi.source.preference.JvmPreferenceStorageUnavailableException

/**
 * Desktop stub for androidx.preference.Preference.
 * Mirrors the Android Preference API used by Tachiyomi extensions to expose settings.
 */
open class Preference(val context: Context) {
    private var desktopStore: SharedPreferences? = null
    private var desktopClickResult = false

    @Volatile
    private var desktopWriteIdentity: Any = Any()

    var key: String? = null
    var title: CharSequence? = null
    var summary: CharSequence? = null
    var isEnabled: Boolean = true
    var isVisible: Boolean = true
    var isPersistent: Boolean = true

    @JvmField
    var defaultValue: Any? = null

    @JvmField
    var onPreferenceChangeListener: OnPreferenceChangeListener? = null

    @JvmField
    var onPreferenceClickListener: OnPreferenceClickListener? = null

    fun setOnPreferenceChangeListener(listener: OnPreferenceChangeListener?) {
        onPreferenceChangeListener = listener
    }

    fun setOnPreferenceClickListener(listener: OnPreferenceClickListener?) {
        onPreferenceClickListener = listener
    }

    fun setDefaultValue(value: Any?) {
        defaultValue = value
    }

    open fun callChangeListener(newValue: Any?): Boolean =
        onPreferenceChangeListener?.onPreferenceChange(this, newValue) ?: true

    fun getSharedPreferences(): SharedPreferences? = desktopStore

    open fun bindDesktopSharedPreferences(store: SharedPreferences) {
        desktopStore = store
    }

    open fun performClick() {
        if (!isEnabled) return
        desktopClickResult = onPreferenceClickListener?.onPreferenceClick(this) ?: false
    }

    open fun desktopPerformClick(): Boolean {
        if (this is DialogPreference && !isValuePreference()) {
            throw UnsupportedOperationException("Android dialog is unavailable")
        }
        desktopClickResult = false
        performClick()
        return desktopClickResult
    }

    open fun desktopReadValue(): Any? {
        requireDesktopStore()
        if (isPersistent && !key.isNullOrEmpty() && isValuePreference() &&
            !checkNotNull(desktopStore).contains(checkNotNull(key))
        ) {
            return null
        }
        return when (this) {
            is TwoStatePreference -> isChecked
            is EditTextPreference -> text
            is MultiSelectListPreference -> values.toSet()
            is ListPreference -> value
            else -> null
        }
    }

    open fun desktopWriteValue(value: Any?) {
        requireDesktopStore()
        when (this) {
            is TwoStatePreference -> {
                require(value is Boolean) { "Unsupported preference value" }
                isChecked = value
            }
            is EditTextPreference -> {
                require(value == null || value is String) { "Unsupported preference value" }
                text = value as String?
            }
            is MultiSelectListPreference -> {
                require(value is Set<*> && value.all { it is String }) { "Unsupported preference value" }
                values = value.map { it as String }.toSet()
            }
            is ListPreference -> {
                require(value == null || value is String) { "Unsupported preference value" }
                this.value = value as String?
            }
            else -> error("Preference has no persistent value")
        }
    }

    protected fun desktopBoolean(fallback: Boolean): Boolean =
        persistentStore()?.let { it.getBoolean(checkNotNull(key), fallback) } ?: fallback

    protected fun desktopString(fallback: String?): String? =
        persistentStore()?.let { it.getString(checkNotNull(key), fallback) } ?: fallback

    protected fun desktopStrings(fallback: Set<String>): Set<String> =
        persistentStore()?.getStringSet(checkNotNull(key), fallback)?.toSet() ?: fallback.toSet()

    protected fun persistDesktopValue(value: Any?) {
        desktopWriteIdentity = Any()
        val store = persistentStore() ?: return
        val name = checkNotNull(key)
        val editor = store.edit()
        when (value) {
            null -> editor.remove(name)
            is Boolean -> editor.putBoolean(name, value)
            is String -> editor.putString(name, value)
            is Set<*> -> {
                require(value.all { it is String }) { "Unsupported preference value" }
                editor.putStringSet(name, value.map { it as String }.toSet())
            }
            else -> error("Unsupported preference value")
        }
        editor.apply()
    }

    private fun persistentStore(): SharedPreferences? = desktopStore.takeIf { isPersistent && !key.isNullOrEmpty() }

    fun desktopValueWriteIdentity(): Any = desktopWriteIdentity

    private fun isValuePreference(): Boolean = this is TwoStatePreference || this is EditTextPreference ||
        this is ListPreference || this is MultiSelectListPreference

    private fun requireDesktopStore() {
        if (!isValuePreference()) return
        // Android shouldPersist requires a key. A keyless switch may be an action whose
        // original listener deliberately returns false; it needs no persistent backend.
        if (isPersistent && !key.isNullOrEmpty() && desktopStore == null) {
            throw JvmPreferenceStorageUnavailableException()
        }
    }

    fun interface OnPreferenceChangeListener {
        fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean
    }

    fun interface OnPreferenceClickListener {
        fun onPreferenceClick(preference: Preference): Boolean
    }
}
