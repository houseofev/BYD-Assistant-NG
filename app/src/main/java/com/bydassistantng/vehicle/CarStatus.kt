package com.bydassistantng.vehicle

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.lang.reflect.InvocationTargetException

private val statusJson = Json { ignoreUnknownKeys = true }

/** Calls a getter of one of the car's device classes; null when the class has none of that name or its answer is no number. */
private fun number(device: Any, getter: String, vararg area: Int): Double? = try {
    val types = Array<Class<*>>(area.size) { Int::class.javaPrimitiveType!! }
    (device.javaClass.getMethod(getter, *types).invoke(device, *area.toTypedArray()) as? Number)?.toDouble()
} catch (_: NoSuchMethodException) {
    null
} catch (e: InvocationTargetException) {
    // A refusal by the car's permission check is for the caller to see; any other failure is one value less.
    (e.targetException as? SecurityException)?.let { throw it }
    null
}

/** What could not be read is named, so that the assistant says so and does not make it up. */
private const val NOT_REPORTED_NOTE = "The car did not report what is listed in not_reported: say that you cannot tell, never guess it."

/**
 * The battery, the fuel and how far they last, as the car's statistics device has them. The getters are known by name from
 * the car's own log (`docs/byd-internals/hal-and-permissions.md`); what they answer is taken only when it is a possible value.
 */
@Serializable
data class EnergyStatus(
    val batteryPercent: Double? = null,
    val electricRangeKm: Int? = null,
    val fuelPercent: Int? = null,
    val fuelRangeKm: Int? = null,
    val odometerKm: Int? = null,
) {
    val empty: Boolean get() = this == EnergyStatus()

    companion object {
        const val DEVICE_CLASS = "android.hardware.bydauto.statistic.BYDAutoStatisticDevice"

        // 1023, 2047, 4095 and 65535 are what a field of the car's bus reads when nothing is in it.
        private val NOTHING = setOf(255.0, 1023.0, 2047.0, 4095.0, 65535.0)

        internal fun readFrom(device: Any): EnergyStatus {
            fun percent(getter: String) = number(device, getter)?.takeIf { it in 0.0..100.0 }
            fun km(getter: String, most: Int) = number(device, getter)?.takeIf { it in 0.0..most.toDouble() && it !in NOTHING }?.toInt()
            val fuelPercent = percent("getFuelPercentageValue")?.toInt()
            val fuelRange = km("getFuelDrivingRangeValue", 2_000)
            // A car with no tank reads nothing in both. An empty tank reads the same, and is then not spoken of, either way.
            val tank = (fuelPercent ?: 0) > 0 || (fuelRange ?: 0) > 0
            return EnergyStatus(
                batteryPercent = percent("getElecPercentageValue"),
                electricRangeKm = km("getElecDrivingRangeValue", 1_500),
                fuelPercent = fuelPercent.takeIf { tank },
                fuelRangeKm = fuelRange.takeIf { tank },
                odometerKm = number(device, "getTotalMileageValue")?.takeIf { it > 0 && it <= 999_999 }?.toInt(),
            )
        }

        fun encode(status: EnergyStatus): String = statusJson.encodeToString(serializer(), status)

        fun parse(text: String): EnergyStatus? = runCatching { statusJson.decodeFromString(serializer(), text) }.getOrNull()

        fun report(status: EnergyStatus): JsonObject = buildJsonObject {
            if (status.empty) {
                put("status", "error")
                put("error", "This car does not report its battery and range to the app.")
                return@buildJsonObject
            }
            put("status", "ok")
            status.batteryPercent?.let { put("battery_percent", Math.round(it)) }
            status.electricRangeKm?.let { put("electric_range_km", it) }
            status.fuelPercent?.let { put("fuel_percent", it) }
            status.fuelRangeKm?.let { put("fuel_range_km", it) }
            status.odometerKm?.let { put("odometer_km", it) }
            val missing = buildList {
                if (status.batteryPercent == null) add("battery")
                if (status.electricRangeKm == null) add("electric range")
                if (status.odometerKm == null) add("odometer")
            }
            if (missing.isNotEmpty()) {
                putJsonArray("not_reported") { missing.forEach { add(it) } }
                put("note", NOT_REPORTED_NOTE)
            }
        }
    }
}

/**
 * The doors, the lids, the windows and the locks. Two of these were confirmed on a car: the driver's door and how far each
 * window is open. The other doors, the lids and the locks are asked of the device classes' own getters by the car makers'
 * numbers, so they are believed only as far as they can be checked: the doors when the getter agrees with the confirmed
 * reading of the driver's door, the locks when all four doors say the same.
 */
@Serializable
data class OpeningsStatus(
    /** Whether each door or lid is open, by its name in [DOORS]; what was not read is not in it. */
    val doors: Map<String, Boolean> = emptyMap(),
    /** How far each window is open, in percent, by its name in [WINDOWS]. */
    val windows: Map<String, Int> = emptyMap(),
    val locked: Boolean? = null,
) {
    companion object {
        const val DRIVER_DOOR = "driver"

        /** The area each door and lid has in `BYDAutoBodyworkDevice.getDoorState`. The driver's is the left front one. */
        internal val DOORS = linkedMapOf(DRIVER_DOOR to 1, "front_passenger" to 2, "rear_left" to 3, "rear_right" to 4, "bonnet" to 5, "trunk" to 6)

        /** The commands whose state says how far each window is open (see the registry). */
        val WINDOWS = linkedMapOf(
            "driver" to "window.driver.position", "front_passenger" to "window.passenger.position",
            "rear_left" to "window.rearLeft.position", "rear_right" to "window.rearRight.position",
        )

        const val LOCK_CLASS = "android.hardware.bydauto.doorlock.BYDAutoDoorLockDevice"
        private const val SHUT = 0
        private const val OPEN = 1
        private const val UNLOCKED = 1
        private const val LOCKED = 2

        /** [confirmed] is the driver's door as read by the state that was confirmed on a car (0 shut, 1 open), or null. */
        internal fun doorsFrom(bodywork: Any?, confirmed: Int?): Map<String, Boolean> {
            val known = when (confirmed) {
                SHUT -> false
                OPEN -> true
                else -> null
            }
            val driverOnly = known?.let { mapOf(DRIVER_DOOR to it) }.orEmpty()
            if (bodywork == null || known == null) return driverOnly
            val read = DOORS.mapNotNull { (name, area) ->
                when (number(bodywork, "getDoorState", area)?.toInt()) {
                    SHUT -> name to false
                    OPEN -> name to true
                    else -> null
                }
            }.toMap()
            return if (read[DRIVER_DOOR] == known) read else driverOnly
        }

        /** Locked or unlocked only when every door that answers says the same, and at least the four doors do. */
        internal fun lockedFrom(doorLock: Any): Boolean? {
            val states = (1..4).map { number(doorLock, "getDoorLockStatus", it)?.toInt() }
            return when {
                states.all { it == LOCKED } -> true
                states.all { it == UNLOCKED } -> false
                else -> null
            }
        }

        /** A window's state as percent open: small readings are a shut window's own play. */
        internal fun percentOpen(state: Int?): Int? = state?.takeIf { it in 0..100 }?.let { if (it <= 2) 0 else it }

        fun encode(status: OpeningsStatus): String = statusJson.encodeToString(serializer(), status)

        fun parse(text: String): OpeningsStatus? = runCatching { statusJson.decodeFromString(serializer(), text) }.getOrNull()

        fun report(status: OpeningsStatus): JsonObject = buildJsonObject {
            if (status.doors.isEmpty() && status.windows.isEmpty() && status.locked == null) {
                put("status", "error")
                put("error", "This car does not report its doors and windows to the app.")
                return@buildJsonObject
            }
            put("status", "ok")
            putJsonArray("open_doors_and_lids") { status.doors.filterValues { it }.keys.forEach { add(it) } }
            putJsonArray("shut_doors_and_lids") { status.doors.filterValues { !it }.keys.forEach { add(it) } }
            putJsonObject("windows_percent_open") { status.windows.forEach { (name, open) -> put(name, open) } }
            status.locked?.let { put("doors_locked", it) }
            val missing = (DOORS.keys - status.doors.keys).map { if (it in WINDOWS) "$it door" else it } +
                (WINDOWS.keys - status.windows.keys).map { "$it window" } + (if (status.locked == null) listOf("whether the doors are locked") else emptyList())
            if (missing.isNotEmpty()) {
                putJsonArray("not_reported") { missing.forEach { add(it) } }
                put("note", NOT_REPORTED_NOTE)
            }
        }
    }
}
