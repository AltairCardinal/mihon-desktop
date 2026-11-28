package fixture.extension

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.preferenceKey
import okhttp3.OkHttpClient
import okhttp3.Request

class SourcePreferenceNamespaceSource : ConfigurableSource {
    override val id: Long = requireNotNull(System.getProperty("mihon.sb06.namespace.id")).toLong()
    override val name = "Namespace fixture"
    override fun setupPreferenceScreen(screen: eu.kanade.tachiyomi.source.PreferenceScreen) = Unit

    fun setupPreferenceScreen(screen: androidx.preference.PreferenceScreen) {
        val category = NamespaceCategory(screen.context).apply { title = "Bound category" }
        screen.addPreference(category)
        category.addPreference(
            NamespaceEdit(screen.context).apply {
                key = "endpoint"
                title = "Canonical endpoint"
                text = "canonical"
                setOnPreferenceChangeListener(NamespaceChangeListener())
            },
        )
        category.addPreference(newAction(screen.context))
    }

    fun getPreferences(): SharedPreferences = Context().getSharedPreferences(preferenceKey(), 0)

    fun newAction(context: Context): Preference = NamespaceAction(context).apply {
        key = "action"
        title = "Bound HTTP action"
        setOnPreferenceClickListener(NamespaceClickListener())
    }
}

class JvmSourcePreferenceNamespaceSource : ConfigurableSource {
    private val original = SourcePreferenceNamespaceSource()
    override val id: Long get() = original.id
    override val name: String get() = original.name
    override fun setupPreferenceScreen(screen: eu.kanade.tachiyomi.source.PreferenceScreen) {
        val context = screen.context as? Context ?: Context()
        val android = androidx.preference.PreferenceScreen(context)
        original.setupPreferenceScreen(android)
        android.preferences.forEach { screen.addPreference(it) }
    }
    fun getPreferences(): SharedPreferences = original.getPreferences()
    fun newAction(context: Context): Preference = original.newAction(context)
}

class NamespaceCategory(context: Context) : PreferenceCategory(context)
class NamespaceEdit(context: Context) : EditTextPreference(context)
class NamespaceAction(context: Context) : Preference(context)

class NamespaceChangeListener : Preference.OnPreferenceChangeListener {
    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        if (System.getProperty("mihon.sb06.namespace.remove") == "true") {
            preference.getSharedPreferences()!!.edit().remove("endpoint").commit()
        } else {
            (preference as EditTextPreference).text = "canonical"
        }
        preference.getSharedPreferences()!!.edit().putString("token", "owned-token").commit()
        preference.summary = "Canonical saved"
        return true
    }
}

class NamespaceClickListener : Preference.OnPreferenceClickListener {
    override fun onPreferenceClick(preference: Preference): Boolean {
        val id = requireNotNull(System.getProperty("mihon.sb06.namespace.id"))
        preference.getSharedPreferences()!!.edit().putString("callback-$id", "original").commit()
        val url = requireNotNull(System.getProperty("mihon.sb06.namespace.url"))
        OkHttpClient().newCall(Request.Builder().url(url).build()).execute().use { check(it.code == 200) }
        preference.summary = "Original callback complete"
        return true
    }
}
