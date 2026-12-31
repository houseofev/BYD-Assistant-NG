package com.bydassistantng.ui.settings

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydassistantng.R
import com.bydassistantng.apps.AppLauncherTool
import com.bydassistantng.gemini.mediaActionText
import com.bydassistantng.media.MediaControlTool
import com.bydassistantng.navigation.NavigationTool
import com.bydassistantng.routines.CommandLabels
import com.bydassistantng.routines.EntryRule
import com.bydassistantng.routines.Routine
import com.bydassistantng.routines.RoutineProblem
import com.bydassistantng.routines.RoutineStep
import com.bydassistantng.routines.Routines
import com.bydassistantng.routines.SaveRoutineResult
import com.bydassistantng.ui.AppAlertDialog
import com.bydassistantng.util.AppLanguage
import com.bydassistantng.vehicle.VehicleCommand
import com.bydassistantng.vehicle.VehicleCommandRegistry
import com.bydassistantng.vehicle.VehicleParameter
import com.bydassistantng.vehicle.family
import com.bydassistantng.vehicle.setting

/** What a routine being made or changed looks like so far; [original] is the saved one's name, null for a new one. */
private data class Draft(val original: String?, val name: String, val steps: List<RoutineStep>, val entry: EntryRule?)

private const val HOT_CELSIUS = 30
private const val COLD_CELSIUS = 10

/** The waits offered by hand, in seconds; one asked for by voice can be any. */
private val WAITS = listOf(0, 10, 20, 30, 60, 120, 300, 600, 900, 1800, 3600)

/**
 * The user's routines: a list to run, change or add to, and in its place while one is being made or changed, the editor.
 */
@Composable
internal fun RoutinesPane(viewModel: SettingsViewModel) {
    var draft by remember { mutableStateOf<Draft?>(null) }
    val open = draft
    if (open == null) {
        RoutineList(viewModel, onNew = { draft = Draft(null, "", emptyList(), null) }, onChange = { draft = Draft(it.name, it.name, it.steps, it.entry) })
    } else {
        RoutineEditor(viewModel, open, onChange = { draft = it }, onClose = { draft = null })
    }
}

/** When it runs by itself, in words; null when it does not. */
@Composable
private fun entryText(rule: EntryRule?): String? = when (rule?.kind) {
    null -> null
    EntryRule.Kind.ALWAYS -> stringResource(R.string.routine_when_always)
    EntryRule.Kind.HOT -> stringResource(R.string.routine_when_hot_at, rule.celsius.toString())
    EntryRule.Kind.COLD -> stringResource(R.string.routine_when_cold_at, rule.celsius.toString())
}

private fun stepText(context: Context, step: RoutineStep): String {
    val label = CommandLabels.of(context, step)
    return if (step.afterSeconds == 0) label else AppLanguage.string(context, R.string.routine_step_after, label, CommandLabels.length(context, step.afterSeconds))
}

@Composable
private fun RoutineList(viewModel: SettingsViewModel, onNew: () -> Unit, onChange: (Routine) -> Unit) {
    val routines by viewModel.routines.collectAsState()
    val running by viewModel.runningRoutine.collectAsState()
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsSection("") {
            row {
                SettingRow(
                    title = stringResource(R.string.routines_title),
                    subtitle = stringResource(R.string.routines_desc),
                    trailing = {
                        SettingButton(label = stringResource(R.string.routines_new), primary = true, enabled = routines.size < Routines.MAX_ROUTINES, onClick = onNew)
                    },
                )
            }
            if (routines.isEmpty()) {
                row { SettingRow(title = stringResource(R.string.routines_none)) }
            }
            for (routine in routines) {
                row {
                    SettingRow(
                        title = isolated(routine.name),
                        subtitle = (listOfNotNull(entryText(routine.entry)) + routine.steps.map { stepText(context, it) }).joinToString("  ·  "),
                        onClick = { onChange(routine) },
                        trailing = {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                SettingButton(
                                    label = stringResource(if (running == routine.name) R.string.routine_running else R.string.routine_run),
                                    primary = true,
                                    enabled = running == null,
                                    onClick = { viewModel.runRoutine(routine) },
                                )
                                SettingButton(label = stringResource(R.string.action_change), onClick = { onChange(routine) })
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun RoutineEditor(viewModel: SettingsViewModel, draft: Draft, onChange: (Draft) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var problem by remember { mutableStateOf<RoutineProblem?>(null) }
    var picking by remember { mutableStateOf(false) }
    var choosingEntry by remember { mutableStateOf(false) }
    fun change(next: Draft) {
        problem = null
        onChange(next)
    }
    BackHandler(onBack = onClose)

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsSection(stringResource(if (draft.original == null) R.string.routines_new else R.string.action_change)) {
            row {
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                    OutlinedTextField(
                        value = draft.name,
                        onValueChange = { change(draft.copy(name = it.take(Routines.MAX_NAME_CHARS))) },
                        label = { Text(stringResource(R.string.routine_name)) },
                        supportingText = { Text(stringResource(R.string.routine_name_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        SettingsSection(stringResource(R.string.routine_steps)) {
            draft.steps.forEachIndexed { index, step ->
                row {
                    val text = stepText(context, step)
                    SettingRow(
                        title = text,
                        trailing = {
                            IconButton(onClick = { change(draft.copy(steps = draft.steps.filterIndexed { i, _ -> i != index })) }) {
                                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.routine_remove_step, text))
                            }
                        },
                    )
                }
            }
            row {
                Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
                    SettingButton(label = stringResource(R.string.routine_add_step), enabled = draft.steps.size < Routines.MAX_STEPS, onClick = { picking = true })
                }
            }
        }
        SettingsSection("") {
            row {
                ChoiceSetting(
                    title = stringResource(R.string.routine_when),
                    subtitle = stringResource(R.string.routine_when_desc),
                    value = stringResource(entryChoice(draft.entry?.kind)),
                    onClick = { choosingEntry = true },
                )
            }
            draft.entry?.takeIf { it.needsTemperature }?.let { rule ->
                row(nested = true) {
                    StepperSetting(
                        title = stringResource(R.string.routine_when_outside),
                        subtitle = entryText(rule),
                        value = rule.celsius,
                        range = Routines.CELSIUS,
                        step = 1,
                        valueText = { "$it°" },
                        onValueChange = { change(draft.copy(entry = rule.copy(celsius = it))) },
                    )
                }
            }
            if (draft.entry != null) row { SettingNote(stringResource(R.string.routine_needs_start)) }
        }
        problem?.let {
            Text(problemText(context, it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingButton(
                label = stringResource(R.string.action_save),
                primary = true,
                onClick = {
                    viewModel.saveRoutine(Routine(draft.name, draft.steps, draft.entry), draft.original) { result ->
                        when (result) {
                            is SaveRoutineResult.Saved -> onClose()
                            is SaveRoutineResult.Refused -> problem = result.problem
                        }
                    }
                },
            )
            SettingButton(label = stringResource(R.string.action_cancel), onClick = onClose)
            draft.original?.let { name ->
                TextButton(
                    onClick = {
                        viewModel.deleteRoutine(name)
                        onClose()
                    },
                ) { Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error) }
            }
        }
    }

    if (picking) {
        StepPicker(
            viewModel,
            onDone = {
                picking = false
                change(draft.copy(steps = draft.steps + it))
            },
            onDismiss = { picking = false },
        )
    }
    if (choosingEntry) {
        val kinds = listOf(null) + EntryRule.Kind.entries
        ChoiceDialog(
            title = stringResource(R.string.routine_when),
            options = kinds.map { ChoiceOption(it?.name.orEmpty(), stringResource(entryChoice(it))) },
            selectedKey = draft.entry?.kind?.name.orEmpty(),
            onSelect = { key ->
                choosingEntry = false
                val kind = kinds.firstOrNull { it?.name.orEmpty() == key }
                change(
                    draft.copy(
                        entry = when (kind) {
                            null -> null
                            draft.entry?.kind -> draft.entry
                            EntryRule.Kind.ALWAYS -> EntryRule(kind)
                            EntryRule.Kind.HOT -> EntryRule(kind, HOT_CELSIUS)
                            EntryRule.Kind.COLD -> EntryRule(kind, COLD_CELSIUS)
                        },
                    ),
                )
            },
            onDismiss = { choosingEntry = false },
        )
    }
}

private fun entryChoice(kind: EntryRule.Kind?): Int = when (kind) {
    null -> R.string.routine_when_never
    EntryRule.Kind.ALWAYS -> R.string.routine_when_always
    EntryRule.Kind.HOT -> R.string.routine_when_hot
    EntryRule.Kind.COLD -> R.string.routine_when_cold
}

private fun problemText(context: Context, problem: RoutineProblem): String {
    fun text(id: Int, vararg args: Any) = AppLanguage.string(context, id, *args)
    return when (problem) {
        RoutineProblem.NoName -> text(R.string.routine_err_name)
        RoutineProblem.NoSteps -> text(R.string.routine_err_steps)
        RoutineProblem.TooManySteps -> text(R.string.routine_err_many, Routines.MAX_STEPS.toString())
        RoutineProblem.Full -> text(R.string.routine_err_full, Routines.MAX_ROUTINES.toString())
        RoutineProblem.NameTaken -> text(R.string.routine_err_taken)
        is RoutineProblem.Unknown -> text(R.string.routine_err_step, CommandLabels.of(context, problem.step))
        is RoutineProblem.Moves -> text(R.string.routine_err_moves)
        is RoutineProblem.CannotWait -> text(R.string.routine_err_wait)
    }
}

/** Choosing one step, a question at a time: what, which control of it, what value, and when. */
@Composable
private fun StepPicker(viewModel: SettingsViewModel, onDone: (RoutineStep) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var function by remember { mutableStateOf<String?>(null) }
    var command by remember { mutableStateOf<VehicleCommand?>(null) }
    var step by remember { mutableStateOf<RoutineStep?>(null) }

    val chosenFunction = function
    val chosenCommand = command
    val chosenStep = step
    val ofCar = chosenFunction != null && chosenFunction !in Routines.OTHER_FUNCTIONS
    when {
        chosenStep != null -> ChoiceDialog(
            title = stringResource(R.string.routine_pick_wait),
            options = WAITS.map { seconds ->
                ChoiceOption(seconds.toString(), if (seconds == 0) stringResource(R.string.routine_at_once) else stringResource(R.string.routine_after, CommandLabels.length(context, seconds)))
            },
            selectedKey = "0",
            onSelect = { onDone(chosenStep.copy(afterSeconds = it.toInt())) },
            onDismiss = onDismiss,
        )
        chosenFunction == null -> ChoiceDialog(
            title = stringResource(R.string.routine_pick_what),
            options = (VehicleCommandRegistry.functionNames() + Routines.OTHER_FUNCTIONS).map { ChoiceOption(it, CommandLabels.family(context, it)) },
            selectedKey = "",
            onSelect = { name ->
                function = name
                command = VehicleCommandRegistry.known.filter { it.family == name }.singleOrNull()
            },
            onDismiss = onDismiss,
        )
        ofCar && chosenCommand == null -> ChoiceDialog(
            title = CommandLabels.family(context, chosenFunction),
            options = VehicleCommandRegistry.known.filter { it.family == chosenFunction }.map { ChoiceOption(it.id, CommandLabels.command(context, it)) },
            selectedKey = "",
            onSelect = { id -> command = VehicleCommandRegistry.byId(id) },
            onDismiss = onDismiss,
        )
        chosenCommand != null -> {
            // What moves cannot wait, so there is nothing more to ask.
            fun chosen(value: String) {
                val next = RoutineStep(chosenCommand.family, chosenCommand.setting, value)
                if (Routines.moves(next)) onDone(next) else step = next
            }
            when (val parameter = chosenCommand.parameter) {
                is VehicleParameter.FixedEnum -> ChoiceDialog(
                    title = CommandLabels.command(context, chosenCommand),
                    options = parameter.options.keys.map { ChoiceOption(it, CommandLabels.word(context, it)) },
                    selectedKey = "",
                    onSelect = ::chosen,
                    onDismiss = onDismiss,
                )
                is VehicleParameter.Range -> RangeDialog(CommandLabels.command(context, chosenCommand), parameter, onSelect = { chosen(it.toString()) }, onDismiss = onDismiss)
            }
        }
        chosenFunction == MediaControlTool.FUNCTION_NAME -> ChoiceDialog(
            title = CommandLabels.family(context, chosenFunction),
            options = MediaControlTool.actions.map { ChoiceOption(it, mediaActionText(context, it)) },
            selectedKey = "",
            onSelect = { step = RoutineStep(chosenFunction, value = it) },
            onDismiss = onDismiss,
        )
        chosenFunction == AppLauncherTool.FUNCTION_NAME -> {
            val apps = remember { AppLauncherTool.installedApps(context).map { it.label }.distinct().sortedBy { it.lowercase() } }
            ChoiceDialog(
                title = stringResource(R.string.routine_app_name),
                options = apps.map { ChoiceOption(it, it) },
                selectedKey = "",
                onSelect = { onDone(RoutineStep(chosenFunction, value = it)) },
                onDismiss = onDismiss,
            )
        }
        else -> PlaceDialog(viewModel, onSelect = { onDone(RoutineStep(NavigationTool.FUNCTION_NAME, value = it)) }, onDismiss = onDismiss)
    }
}

@Composable
private fun RangeDialog(title: String, range: VehicleParameter.Range, onSelect: (Int) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableIntStateOf((range.min + range.max) / 2) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            StepperSetting(
                title = stringResource(R.string.commands_range, range.min.toString(), range.max.toString()),
                subtitle = null,
                value = value,
                range = range.min..range.max,
                step = 1,
                valueText = { "$it${range.unit?.let { unit -> " $unit" }.orEmpty()}" },
                onValueChange = { value = it.coerceIn(range.min, range.max) },
            )
        },
        confirmButton = { TextButton(onClick = { onSelect(value) }) { Text(stringResource(R.string.action_add)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Where to go: one of the favorite places by a touch, or whatever is typed. */
@Composable
private fun PlaceDialog(viewModel: SettingsViewModel, onSelect: (String) -> Unit, onDismiss: () -> Unit) {
    val places by viewModel.favoritePlaces.collectAsState()
    var input by remember { mutableStateOf("") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fam_navigate)) },
        text = {
            Column {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(stringResource(R.string.routine_place)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                places.forEach { place -> TextButton(onClick = { onSelect(place.name) }) { Text(isolated(place.name)) } }
            }
        },
        confirmButton = { TextButton(enabled = input.isNotBlank(), onClick = { onSelect(input.trim()) }) { Text(stringResource(R.string.action_add)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
