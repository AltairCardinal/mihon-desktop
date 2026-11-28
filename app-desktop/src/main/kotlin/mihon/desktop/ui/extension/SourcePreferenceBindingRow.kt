package mihon.desktop.ui.extension

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.source.preference.ActionPreference
import eu.kanade.tachiyomi.source.preference.CheckBoxPreference
import eu.kanade.tachiyomi.source.preference.EditTextPreference
import eu.kanade.tachiyomi.source.preference.JvmPreferenceItem
import eu.kanade.tachiyomi.source.preference.ListPreference
import eu.kanade.tachiyomi.source.preference.MultiSelectListPreference
import eu.kanade.tachiyomi.source.preference.SwitchPreference
import kotlinx.coroutines.launch
import tachiyomi.i18n.MR
import tachiyomi.i18n.session.SourceSessionMR

@Composable
internal fun SourcePreferenceBindingRow(item: JvmPreferenceItem, runtime: SourcePreferenceBindingRuntime) {
    val scope = rememberCoroutineScope()
    val refreshVersion by runtime.refreshVersion.collectAsState()
    val pageBusy by runtime.busy.collectAsState()
    var value by remember(item) { mutableStateOf<Any?>(null) }
    var ready by remember(item) { mutableStateOf(false) }
    var busy by remember(item) { mutableStateOf(false) }
    var version by remember(item) { mutableStateOf(0) }
    var feedback by remember(item) { mutableStateOf<PreferenceActionFeedback?>(null) }
    var loadFeedback by remember(item) { mutableStateOf<PreferenceActionFeedback?>(null) }
    var validationError by remember(item) { mutableStateOf<String?>(null) }
    var dialog by remember(item) { mutableStateOf(false) }
    var draft by remember(item) { mutableStateOf("") }
    var selection by remember(item) { mutableStateOf(emptySet<String>()) }
    // Raw null means no stored key. Only descriptor defaults explicitly supplied by the source
    // may affect display; the runtime keeps null to detect callback removals accurately.
    val displayedValue = value ?: when (item) {
        is SwitchPreference -> item.defaultValue
        is CheckBoxPreference -> item.defaultValue
        is EditTextPreference -> item.defaultValue
        is ListPreference -> item.defaultValue
        is MultiSelectListPreference -> item.defaultValue
        else -> null
    }

    LaunchedEffect(item, runtime, refreshVersion) {
        ready = false
        val result = runtime.load(item)
        value = result.value
        loadFeedback = result.feedback
        ready = result.feedback == null
        version++
    }

    fun submit(candidate: Any?, closeDialog: Boolean = false) {
        if (busy || pageBusy || !ready) return
        busy = true
        feedback = null
        validationError = null
        scope.launch {
            try {
                val result = runtime.execute(item, candidate)
                feedback = result.feedback
                validationError = result.validationError.takeUnless { item.isSensitive }
                if (result.feedback == null ||
                    result.feedback == PreferenceActionFeedback.Rejected
                ) {
                    value = result.value
                }
                if (result.feedback == null && closeDialog) dialog = false
                version++
            } finally {
                busy = false
            }
        }
    }

    val visible = remember(version) { item.isVisible }
    val enabled = remember(version, ready, busy, pageBusy) { item.isEnabled && ready && !busy && !pageBusy }
    val summary = remember(version, value) {
        if (item.isSensitive) {
            "••••••••".takeIf { (displayedValue as? String)?.isNotEmpty() == true }
        } else {
            item.summary ?: when (item) {
                is EditTextPreference -> displayedValue as? String
                is ListPreference -> item.entries.getOrNull(item.entryValues.indexOf(displayedValue))
                else -> null
            }
        }
    }
    if (!visible) return

    val feedbackText = when (loadFeedback ?: feedback) {
        PreferenceActionFeedback.Failed -> SourceSessionMR.strings.desktop_source_preferences_action_failed.localized()
        PreferenceActionFeedback.Unavailable -> SourceSessionMR.strings.desktop_source_preferences_action_unavailable.localized()
        PreferenceActionFeedback.Rejected -> SourceSessionMR.strings.desktop_source_preferences_value_rejected.localized()
        PreferenceActionFeedback.Busy -> SourceSessionMR.strings.desktop_source_preferences_action_busy.localized()
        null -> null
    }
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(enabled = enabled) {
                when (item) {
                    is ActionPreference -> submit(null)
                    is SwitchPreference, is CheckBoxPreference -> submit(displayedValue != true)
                    else -> {
                        draft = displayedValue as? String ?: ""
                        @Suppress("UNCHECKED_CAST")
                        selection = (displayedValue as? Set<String>)?.toSet() ?: emptySet()
                        validationError = null
                        dialog = true
                    }
                }
            }.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.bodyLarge)
                summary?.takeIf { it.isNotEmpty() }?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            when (item) {
                is SwitchPreference -> Switch(displayedValue == true, { submit(it) }, enabled = enabled)
                is CheckBoxPreference -> Checkbox(displayedValue == true, { submit(it) }, enabled = enabled)
                else -> Unit
            }
        }
        feedbackText?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
    }

    if (dialog) {
        AlertDialog(
            onDismissRequest = { if (!busy && !pageBusy) dialog = false },
            title = { Text((item as? EditTextPreference)?.dialogTitle ?: item.title) },
            text = {
                when (item) {
                    is EditTextPreference -> OutlinedTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            validationError = null
                        },
                        singleLine = true,
                        enabled = !busy && !pageBusy,
                        isError = validationError != null || feedback == PreferenceActionFeedback.Rejected,
                        supportingText = validationError?.let { error -> { Text(error) } },
                        visualTransformation = if (item.isSensitive) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (item.isSensitive) KeyboardType.Password else KeyboardType.Text,
                        ),
                    )
                    is ListPreference -> LazyColumn {
                        items(item.entries.zip(item.entryValues)) { (entry, choice) ->
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable(enabled = !busy && !pageBusy) { submit(choice, closeDialog = true) }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = displayedValue == choice, onClick = null)
                                Text(entry, Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    is MultiSelectListPreference -> LazyColumn {
                        items(item.entries.zip(item.entryValues)) { (entry, choice) ->
                            fun toggle() {
                                selection =
                                    if (choice in selection) selection - choice else selection + choice
                            }
                            Row(
                                Modifier.fillMaxWidth().clickable(enabled = !busy && !pageBusy) {
                                    toggle()
                                }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(choice in selection, { toggle() }, enabled = !busy && !pageBusy)
                                Text(entry, Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    else -> Unit
                }
            },
            confirmButton = {
                if (item !is ListPreference) {
                    TextButton(enabled = !busy && !pageBusy, onClick = {
                        submit(if (item is MultiSelectListPreference) selection.toSet() else draft, closeDialog = true)
                    }) { Text(MR.strings.action_ok.localized()) }
                }
            },
            dismissButton = {
                TextButton(enabled = !busy && !pageBusy, onClick = {
                    dialog = false
                }) { Text(MR.strings.action_cancel.localized()) }
            },
        )
    }
}
