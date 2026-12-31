package com.bydassistantng.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bydassistantng.R
import com.bydassistantng.vehicle.EnergyStatus
import com.bydassistantng.vehicle.OpeningsStatus

/** What was read from the car for the user to look over: null where nothing has been read yet or it could not be. */
data class CarStatusReading(val energy: EnergyStatus? = null, val openings: OpeningsStatus? = null, val reading: Boolean = false, val failure: String? = null)

private val PLACES = mapOf(
    "driver" to R.string.place_driver, "front_passenger" to R.string.place_front_passenger, "rear_left" to R.string.place_rear_left,
    "rear_right" to R.string.place_rear_right, "bonnet" to R.string.place_bonnet, "trunk" to R.string.place_trunk,
)

/**
 * The battery, the doors and the windows as the car reports them, read when asked. It is here so that they can be compared
 * with the dashboard once: most of these readings were not seen on more than one car, and what a car does not report says so.
 */
internal fun SettingsCardScope.carStatusRows(state: CarStatusReading, onRead: () -> Unit) {
    row {
        SettingRow(
            title = stringResource(R.string.car_status_title),
            subtitle = stringResource(R.string.car_status_desc),
            note = state.failure?.let { stringResource(R.string.car_status_failed, it) },
            trailing = { SettingButton(label = stringResource(if (state.reading) R.string.car_status_reading else R.string.car_status_read), enabled = !state.reading, onClick = onRead) },
        )
    }
    if (state.energy == null && state.openings == null) return
    row(nested = true) {
        val unknown = stringResource(R.string.car_status_unknown)
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)) {
            val energy = state.energy
            Line(R.string.car_status_battery, energy?.batteryPercent?.let { "${Math.round(it)} %" } ?: unknown)
            Line(R.string.car_status_range, energy?.electricRangeKm?.let { "$it km" } ?: unknown)
            // A car with no tank has no such line rather than a "not reported".
            if (energy?.fuelPercent != null || energy?.fuelRangeKm != null) {
                Line(R.string.car_status_fuel, listOfNotNull(energy.fuelPercent?.let { "$it %" }, energy.fuelRangeKm?.let { "$it km" }).joinToString(", "))
            }
            Line(R.string.car_status_odometer, energy?.odometerKm?.let { "$it km" } ?: unknown)
            val openings = state.openings
            Line(R.string.car_status_doors, openings?.doors?.takeIf { it.isNotEmpty() }?.let { doors -> places(doors.filterValues { it }.keys.toList()) } ?: unknown)
            Line(
                R.string.car_status_windows,
                openings?.windows?.takeIf { it.isNotEmpty() }?.let { windows ->
                    val open = windows.filterValues { it > 0 }
                    if (open.isEmpty()) stringResource(R.string.car_status_none) else open.map { (name, percent) -> place(name) + " $percent %" }.joinToString(", ")
                } ?: unknown,
            )
            Line(R.string.car_status_locked, openings?.locked?.let { stringResource(if (it) R.string.car_status_yes else R.string.car_status_no) } ?: unknown)
        }
    }
}

@Composable
private fun place(name: String): String = PLACES[name]?.let { stringResource(it) } ?: name

@Composable
private fun places(names: List<String>): String = if (names.isEmpty()) stringResource(R.string.car_status_none) else names.map { place(it) }.joinToString(", ")

@Composable
private fun Line(title: Int, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(isolated(value), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
    }
}
