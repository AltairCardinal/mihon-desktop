package mihon.desktop.ui.extension

import androidx.preference.EditTextPreference as AndroidEditTextPreference
import eu.kanade.tachiyomi.source.PreferenceScreen
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourcePreferenceScreenSetup
import eu.kanade.tachiyomi.source.preferenceKey
import eu.kanade.tachiyomi.source.setupSourcePreferenceScreen
import eu.kanade.tachiyomi.source.preference.EditTextPreference as JvmEditTextPreference
import mihon.desktop.compat.AndroidCompat
import java.lang.reflect.InvocationTargetException

internal object DesktopAndroidPreferenceAdapter {
    fun setupPreferenceScreen(
        source: Source?,
        descriptorScreen: PreferenceScreen,
    ): SourcePreferenceScreenSetup = setupSourcePreferenceScreen(source, descriptorScreen) { configurable, screen ->
        val context = screen.context as? android.content.Context ?: AndroidCompat.context
        val store by lazy {
            context.getSharedPreferences(
                configurable.preferenceKey(),
                android.content.Context.MODE_PRIVATE,
            )
        }
        val originals = mutableListOf<androidx.preference.Preference>()
        screen.preferenceBinder = { original ->
            if (original is androidx.preference.Preference) {
                original.bindDesktopSharedPreferences(store)
                originals.add(original)
            }
        }
        val legacyMethod = try {
            configurable.javaClass.getMethod(
                "setupPreferenceScreen",
                androidx.preference.PreferenceScreen::class.java,
            )
        } catch (_: NoSuchMethodException) {
            null
        }
        if (legacyMethod == null) {
            configurable.setupPreferenceScreen(screen)
        } else {
            val androidScreen = androidx.preference.PreferenceScreen(context)
            androidScreen.bindDesktopSharedPreferences(store)
            try {
                legacyMethod.invoke(configurable, androidScreen)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
            androidScreen.preferences.forEach { androidPreference ->
                screen.addPreference(androidPreference)
            }
        }
        originals.forEach { attachEditMetadata(it, screen.preferences) }
    }

    private fun attachEditMetadata(
        original: androidx.preference.Preference,
        items: List<eu.kanade.tachiyomi.source.preference.JvmPreferenceItem>,
    ) {
        if (original is AndroidEditTextPreference) {
            items.filterIsInstance<JvmEditTextPreference>().singleOrNull { it.key == original.key }?.let {
                it.validator = original.desktopValidator()
                it.isSensitive = original.desktopIsSensitive()
            }
        }
        if (original is androidx.preference.PreferenceCategory) {
            original.preferences.forEach { attachEditMetadata(it, items) }
        }
    }
}
