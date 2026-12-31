package com.bydassistantng.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bydassistantng.R
import com.bydassistantng.commands.CommandGuide
import com.bydassistantng.gemini.SwitchableFeature
import com.bydassistantng.routines.CommandLabels
import com.bydassistantng.vehicle.VehicleParameter

/**
 * What you can say: everything the assistant can do with a phrase to say, and every control of the car with its values
 * ([CommandGuide]). What is switched off in Settings, or is not on this car, is listed too and says so.
 */
@Composable
internal fun CommandsPane(viewModel: SettingsViewModel) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    val features by viewModel.guideFeatures.collectAsState()
    val controls = remember { CommandGuide.controls() }
    val offChip = stringResource(R.string.commands_chip_off)
    val absentChip = stringResource(R.string.commands_chip_absent)
    fun matches(vararg texts: String) = query.isBlank() || texts.any { matchesQuery(query, it) }

    val entries = CommandGuide.entries.map { Triple(it, stringResource(it.title), stringResource(it.say)) }.filter { (_, title, say) -> matches(title, say) }
    val families = controls.mapNotNull { (family, list) ->
        val name = CommandLabels.family(context, family)
        val rows = list.map { control ->
            val values = when (val parameter = control.command.parameter) {
                is VehicleParameter.FixedEnum -> parameter.options.keys.joinToString(" · ") { CommandLabels.word(context, it) }
                is VehicleParameter.Range -> stringResource(R.string.commands_range, parameter.min.toString(), parameter.max.toString()) + parameter.unit?.let { " $it" }.orEmpty()
            }
            Triple(control, CommandLabels.command(context, control.command), values)
        }.filter { (_, label, values) -> matches(name, label, values) }
        if (rows.isEmpty()) null else name to rows
    }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsSection("") {
            row {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Text(stringResource(R.string.commands_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SearchField(
                        query = query,
                        onQueryChange = { query = it },
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        hint = stringResource(R.string.commands_search_hint),
                        container = MaterialTheme.colorScheme.background,
                    )
                }
            }
            if (entries.isEmpty() && families.isEmpty()) row { SettingRow(title = stringResource(R.string.commands_none, isolated(query.trim()))) }
        }
        CommandGuide.Group.entries.forEach { group ->
            SettingsSection(stringResource(group.title)) {
                entries.filter { it.first.group == group }.forEach { (entry, title, say) ->
                    val state = entry.feature?.let { features[it] }
                    row {
                        SettingRow(
                            title = title,
                            subtitle = say,
                            trailing = if (state == null || state == GuideFeature.ON) null else { { StatusChip(if (state == GuideFeature.OFF) offChip else absentChip) } },
                        )
                    }
                }
            }
        }
        families.forEach { (name, rows) ->
            SettingsSection(stringResource(R.string.commands_group_car, name)) {
                rows.forEach { (control, label, values) ->
                    row {
                        val off = features[SwitchableFeature.VEHICLE_CONTROL] == GuideFeature.OFF
                        SettingRow(title = label, subtitle = values, trailing = if (!control.here) { { StatusChip(absentChip) } } else if (off) { { StatusChip(offChip) } } else null)
                    }
                }
            }
        }
    }
}

/** Whether a switchable feature can be used now: on, off in Settings, or not on this car. */
enum class GuideFeature { ON, OFF, ABSENT }
