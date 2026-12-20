package com.bydassistantng.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydassistantng.R
import com.bydassistantng.data.UserName
import com.bydassistantng.ui.AppAlertDialog
import com.bydassistantng.ui.rememberCarVoiceAssistantSetup
import com.bydassistantng.ui.rememberWheelServiceSetup
import com.bydassistantng.util.CarVoiceAssistant
import com.bydassistantng.wake.WakePhrase
import com.bydassistantng.wake.WakeWordListener

/*
 * The wake word's part of the Conversation page, and the "what to call you" row of the Assistant page: two short
 * things the user types, each with the dialog it is typed in.
 */

/**
 * The wake word: a switch, and once it is on the phrase, how easily it reacts, and a line saying what the listening
 * is doing right now, which is how the user sees that a phrase of their own is being listened for.
 */
internal fun SettingsCardScope.wakeWordRows(viewModel: SettingsViewModel, on: Boolean) {
    row {
        SwitchSetting(
            title = stringResource(R.string.wake_title),
            subtitle = stringResource(R.string.wake_desc),
            checked = on,
            onCheckedChange = { viewModel.setWakeWordEnabled(it) },
        )
    }
    if (on) row(nested = true) { WakeWordOptions(viewModel) }
}

@Composable
private fun WakeWordOptions(viewModel: SettingsViewModel) {
    val phrase by viewModel.wakeWordPhrase.collectAsState()
    val level by viewModel.wakeWordSensitivity.collectAsState()
    val listening by viewModel.wakeWordState.collectAsState()
    val reading by viewModel.wakeWordReading.collectAsState()
    val wheel = rememberWheelServiceSetup()
    val carVoice = rememberCarVoiceAssistantSetup()
    var editing by remember { mutableStateOf(false) }

    Column {
        // A word read letter by letter is worth saying; a word whose sound was guessed is worth a warning.
        val about = reading?.takeIf { it.phrase == phrase }
        SettingRow(
            title = stringResource(R.string.wake_phrase_title),
            subtitle = listOfNotNull(
                stringResource(R.string.wake_phrase_desc),
                about?.spelled?.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.wake_note_spelled, it.joinToString(", ")) },
            ).joinToString(" "),
            note = listOfNotNull(
                about?.guessed?.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.wake_note_guessed, it.joinToString(", ")) },
                // The car's own assistant listens for the same words out of the factory, and both would answer.
                stringResource(R.string.wake_car_assistant_note).takeIf {
                    carVoice.state == CarVoiceAssistant.State.ON && phrase.equals(WakePhrase.DEFAULT, ignoreCase = true)
                },
            ).joinToString(" ").ifEmpty { null },
            onClick = { editing = true },
            trailing = { SettingButton(label = isolated(phrase), onClick = { editing = true }) },
        )
        SettingRow(
            title = stringResource(R.string.wake_sensitivity_title),
            subtitle = stringResource(R.string.wake_sensitivity_desc),
            below = {
                SegmentedControl(
                    options = listOf(
                        stringResource(R.string.exterior_volume_low),
                        stringResource(R.string.exterior_volume_medium),
                        stringResource(R.string.exterior_volume_high),
                    ),
                    selected = level,
                    onSelect = { viewModel.setWakeWordSensitivity(it) },
                )
            },
        )
        // Without the wheel button's service nothing is running to listen when the app is not on the screen.
        val needsWheel = !wheel.enabled
        val failed = needsWheel || listening == WakeWordListener.State.NO_MICROPHONE || listening == WakeWordListener.State.FAILED
        Text(
            text = when {
                needsWheel -> stringResource(R.string.wake_state_needs_wheel)
                else -> when (listening) {
                    WakeWordListener.State.LISTENING -> stringResource(R.string.wake_state_listening, isolated(phrase))
                    WakeWordListener.State.PAUSED -> stringResource(R.string.wake_state_paused)
                    WakeWordListener.State.STARTING -> stringResource(R.string.wake_state_starting)
                    WakeWordListener.State.NO_MICROPHONE -> stringResource(R.string.wake_state_no_mic)
                    WakeWordListener.State.FAILED -> stringResource(R.string.wake_state_failed)
                    WakeWordListener.State.OFF -> stringResource(R.string.wake_state_waiting)
                }
            },
            style = MaterialTheme.typography.bodyMedium,
            color = if (failed) AttentionColor else MaterialTheme.colorScheme.primary,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        )
    }

    if (editing) {
        WakePhraseDialog(
            current = phrase,
            onSave = { text, refused -> viewModel.saveWakePhrase(text) { result -> if (result is WakePhrase.Reading.Refused) refused(result.problem) else editing = false } },
            onDismiss = { editing = false },
        )
    }
}

/** Where the phrase is typed. A phrase that cannot be listened for is said so under the field, and the dialog stays. */
@Composable
private fun WakePhraseDialog(current: String, onSave: (String, (WakePhrase.Problem) -> Unit) -> Unit, onDismiss: () -> Unit) {
    var input by remember { mutableStateOf(current) }
    var problem by remember { mutableStateOf<WakePhrase.Problem?>(null) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wake_phrase_dialog_title)) },
        text = {
            Column {
                Text(stringResource(R.string.wake_phrase_hint), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it.take(WakePhrase.MAX_LENGTH)
                        problem = null
                    },
                    label = { Text(stringResource(R.string.wake_phrase_title)) },
                    singleLine = true,
                    isError = problem != null,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                problem?.let {
                    Text(
                        stringResource(
                            when (it) {
                                WakePhrase.Problem.EMPTY -> R.string.wake_err_empty
                                WakePhrase.Problem.NOT_LATIN -> R.string.wake_err_latin
                                WakePhrase.Problem.TOO_SHORT -> R.string.wake_err_short
                                WakePhrase.Problem.TOO_LONG -> R.string.wake_err_long
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (!input.trim().equals(WakePhrase.DEFAULT, ignoreCase = true)) {
                    TextButton(onClick = { input = WakePhrase.DEFAULT; problem = null }) {
                        Text(stringResource(R.string.wake_phrase_default, WakePhrase.DEFAULT))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(input) { problem = it } }) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** What the assistant calls the user: a row that shows the name, and the dialog it is typed in. */
@Composable
internal fun UserNameRow(viewModel: SettingsViewModel) {
    val name by viewModel.userName.collectAsState()
    var editing by remember { mutableStateOf(false) }
    SettingRow(
        title = stringResource(R.string.name_title),
        subtitle = stringResource(R.string.name_desc),
        onClick = { editing = true },
        trailing = {
            SettingButton(label = if (name.isEmpty()) stringResource(R.string.action_add) else isolated(name), onClick = { editing = true })
        },
    )
    if (editing) {
        var input by remember { mutableStateOf(name) }
        AppAlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(stringResource(R.string.name_dialog_title)) },
            text = {
                Column {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it.take(UserName.MAX_LENGTH) },
                        label = { Text(stringResource(R.string.name_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (name.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                viewModel.setUserName("")
                                editing = false
                            },
                        ) { Text(stringResource(R.string.action_clear)) }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.setUserName(input)
                        editing = false
                    },
                ) { Text(stringResource(R.string.action_save)) }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
