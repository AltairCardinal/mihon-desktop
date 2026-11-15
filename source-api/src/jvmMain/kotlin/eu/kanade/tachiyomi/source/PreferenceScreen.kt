package eu.kanade.tachiyomi.source

import eu.kanade.tachiyomi.source.preference.ActionPreference
import eu.kanade.tachiyomi.source.preference.CheckBoxPreference
import eu.kanade.tachiyomi.source.preference.EditTextPreference
import eu.kanade.tachiyomi.source.preference.JvmPreferenceBinding
import eu.kanade.tachiyomi.source.preference.JvmPreferenceItem
import eu.kanade.tachiyomi.source.preference.ListPreference
import eu.kanade.tachiyomi.source.preference.MultiSelectListPreference
import eu.kanade.tachiyomi.source.preference.PreferenceCategoryItem
import eu.kanade.tachiyomi.source.preference.SwitchPreference
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Desktop implementation of PreferenceScreen.
 *
 * Acts as a descriptor collector. Accepts both:
 * - [JvmPreferenceItem] subclasses (desktop-native extensions)
 * - `androidx.preference.Preference` instances (Android-compat extensions compiled for JVM),
 *   converted via reflection so that Mihon does not need a compile-time dependency on
 *   the android-compat library.
 *
 * The [context] property is initially null. It can be set by calling [setContext] before
 * invoking [ConfigurableSource.setupPreferenceScreen]; this allows extensions that create
 * preference objects via `SwitchPreferenceCompat(context)` to work without NPE.
 */
actual class PreferenceScreen {

    private val _preferences = mutableListOf<JvmPreferenceItem>()

    val preferences: List<JvmPreferenceItem> get() = _preferences.toList()

    /** Optional host binding for original Android objects; JVM-only descriptors do not need a store. */
    var preferenceBinder: ((Any) -> Unit)? = null

    /** Null on desktop unless set via [setContext]. */
    var context: Any? = null
        private set

    /** Injects a context object (typically an android.content.Context instance from the extension's
     *  classloader) so that extensions using `SwitchPreferenceCompat(context)` do not NPE. */
    fun setContext(ctx: Any?) {
        context = ctx
    }

    fun addPreference(preference: JvmPreferenceItem) {
        _preferences.add(preference)
    }

    /**
     * Accepts [androidx.preference.Preference] objects (from android-compat JARs)
     * and converts them to [JvmPreferenceItem] via reflection.
     * Falls back silently if conversion is not possible.
     *
     * PreferenceCategory objects are flattened: the category header is added first,
     * followed by all sub-preferences extracted from the category.
     */
    fun addPreference(preference: Any) {
        when (preference) {
            is JvmPreferenceItem -> _preferences.add(preference)
            else -> {
                preferenceBinder?.invoke(preference)
                reflectConvertAll(preference).forEach { _preferences.add(it) }
            }
        }
    }

    /**
     * Converts a preference object (possibly a category) to one or more [JvmPreferenceItem]s.
     */
    @Suppress("SwallowedException")
    private fun reflectConvertAll(pref: Any): List<JvmPreferenceItem> = try {
        val items = mutableListOf<JvmPreferenceItem>()
        val cls = pref::class.java
        val simpleName = cls.preferenceKind()

        if (simpleName == "PreferenceCategory") {
            val key = cls.method("getKey")?.invoke(pref) as? String ?: ""
            val title = cls.method("getTitle")?.invoke(pref)?.toString() ?: ""
            items.add(PreferenceCategoryItem(key = key, title = title))
            val count = cls.method("getPreferenceCount")?.invokeOriginal(pref) as? Int ?: 0
            val child = cls.method("getPreference", Int::class.javaPrimitiveType!!)
            repeat(count) { index ->
                child?.invokeOriginal(pref, index)?.let { items.addAll(reflectConvertAll(it)) }
            }
        } else {
            reflectConvertSingle(pref, cls)?.let { items.add(it) }
        }
        items
    } catch (_: Exception) {
        emptyList()
    }

    @Suppress("SwallowedException")
    private fun reflectConvertSingle(pref: Any, cls: Class<*>): JvmPreferenceItem? = try {
        val key = cls.method("getKey")?.invoke(pref) as? String ?: ""
        val title = cls.method("getTitle")?.invoke(pref)?.toString() ?: ""
        val summary = cls.method("getSummary")?.invoke(pref)?.toString()
        val isEnabled = cls.method("isEnabled")?.invoke(pref) as? Boolean ?: true
        val isVisible = cls.method("isVisible")?.invoke(pref) as? Boolean ?: true
        val boundPersistent = cls.method("isPersistent")?.invoke(pref) != false &&
            cls.method("getSharedPreferences")?.invoke(pref) != null
        val explicitDefault = cls.field("defaultValue")?.get(pref)

        val item: JvmPreferenceItem? = when (cls.preferenceKind()) {
            "SwitchPreferenceCompat", "SwitchPreference", "TwoStatePreference" -> {
                val checked = cls.method("isChecked")?.invoke(pref) as? Boolean ?: false
                val defaultValue = explicitDefault as? Boolean ?: if (boundPersistent) false else checked
                SwitchPreference(key = key, title = title, defaultValue = defaultValue)
            }
            "CheckBoxPreference" -> {
                val checked = cls.method("isChecked")?.invoke(pref) as? Boolean ?: false
                CheckBoxPreference(
                    key = key,
                    title = title,
                    defaultValue = explicitDefault as? Boolean ?: if (boundPersistent) false else checked,
                )
            }
            "EditTextPreference" -> {
                val text = cls.method("getText")?.invoke(pref) as? String
                val defaultValue = if (boundPersistent) {
                    explicitDefault as? String ?: ""
                } else {
                    text
                        ?: explicitDefault as? String
                        ?: ""
                }
                val dialogTitle = cls.method("getDialogTitle")?.invoke(pref)?.toString()
                EditTextPreference(
                    key = key,
                    title = title,
                    defaultValue = defaultValue,
                ).also { it.dialogTitle = dialogTitle }
            }
            "ListPreference" -> {
                val entries = (cls.method("getEntries")?.invoke(pref) as? Array<*>)
                    ?.map { it.toString() } ?: emptyList()
                val values = (cls.method("getEntryValues")?.invoke(pref) as? Array<*>)
                    ?.map { it.toString() } ?: emptyList()
                val value = cls.method("getValue")?.invoke(pref) as? String
                val defaultValue = if (boundPersistent) {
                    explicitDefault?.toString()
                } else {
                    value
                        ?: explicitDefault?.toString()
                }
                ListPreference(
                    key = key,
                    title = title,
                    entries = entries,
                    entryValues = values,
                    defaultValue = defaultValue,
                )
            }
            "MultiSelectListPreference" -> {
                val entries = (cls.method("getEntries")?.invoke(pref) as? Array<*>)
                    ?.map { it.toString() } ?: emptyList()
                val values = (cls.method("getEntryValues")?.invoke(pref) as? Array<*>)
                    ?.map { it.toString() } ?: emptyList()

                @Suppress("UNCHECKED_CAST")
                val selected = cls.method("getValues")?.invoke(pref) as? Set<String> ?: emptySet()

                @Suppress("UNCHECKED_CAST")
                val defaultValue = explicitDefault as? Set<String> ?: if (boundPersistent) emptySet() else selected
                MultiSelectListPreference(
                    key = key,
                    title = title,
                    entries = entries,
                    entryValues = values,
                    defaultValue = defaultValue,
                )
            }
            "Preference" -> ActionPreference(key, title)
            else -> null
        }
        item?.also {
            it.summary = summary
            it.isEnabled = isEnabled
            it.isVisible = isVisible
            it.binding = OriginalPreferenceBinding(pref, cls, it)
        }
    } catch (_: Exception) {
        null
    }

    private fun Class<*>.method(name: String, vararg parameters: Class<*>): Method? =
        generateSequence(this) { it.superclass }.filter { Modifier.isPublic(it.modifiers) }.mapNotNull {
            try {
                it.getMethod(name, *parameters).takeIf { method -> Modifier.isPublic(method.declaringClass.modifiers) }
            } catch (_: NoSuchMethodException) {
                null
            }
        }.firstOrNull()

    private fun Class<*>.preferenceKind(): String? = generateSequence(this) { it.superclass }
        .map { it.simpleName }
        .firstOrNull {
            it in setOf(
                "PreferenceCategory", "PreferenceScreen", "SwitchPreferenceCompat", "SwitchPreference",
                "TwoStatePreference", "CheckBoxPreference", "EditTextPreference", "ListPreference",
                "MultiSelectListPreference", "Preference",
            )
        }?.let { if (it == "PreferenceScreen") "PreferenceCategory" else it }

    private inner class OriginalPreferenceBinding(
        private val original: Any,
        private val type: Class<*>,
        private val item: JvmPreferenceItem,
    ) : JvmPreferenceBinding {
        private var callbackWroteValue = false
        override fun read(): Any? = required("desktopReadValue").invokeOriginal(original)
        override fun write(value: Any?) {
            if (!callbackWroteValue) required("desktopWriteValue", Any::class.java).invokeOriginal(original, value)
        }
        override fun change(value: Any?): Boolean {
            val before = required("desktopValueWriteIdentity").invokeOriginal(original)
            callbackWroteValue = false
            return try {
                required("callChangeListener", Any::class.java).invokeOriginal(original, value) as Boolean
            } finally {
                callbackWroteValue = required("desktopValueWriteIdentity").invokeOriginal(original) !== before
            }
        }
        override fun click(): Boolean = required("desktopPerformClick").invokeOriginal(original) as Boolean
        override fun refresh() {
            item.summary = type.method("getSummary")?.invokeOriginal(original)?.toString()
            item.isEnabled = type.method("isEnabled")?.invokeOriginal(original) as? Boolean ?: true
            item.isVisible = type.method("isVisible")?.invokeOriginal(original) as? Boolean ?: true
            if (item is EditTextPreference) {
                item.dialogTitle = type.method("getDialogTitle")?.invokeOriginal(original)?.toString()
            }
        }
        private fun required(name: String, vararg parameters: Class<*>): Method =
            type.method(name, *parameters) ?: throw UnsupportedOperationException("Preference adapter is unavailable")
    }

    private fun Method.invokeOriginal(receiver: Any, vararg args: Any?): Any? = try {
        invoke(receiver, *args)
    } catch (failure: InvocationTargetException) {
        throw failure.targetException
    }

    private fun Class<*>.field(name: String) = try {
        getField(name)
    } catch (_: NoSuchFieldException) {
        null
    }
}
