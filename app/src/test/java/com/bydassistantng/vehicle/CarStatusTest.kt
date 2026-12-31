package com.bydassistantng.vehicle

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The battery, the doors and the windows: only possible values are taken, and what a car does not say is said to be missing. */
class CarStatusTest {
    @Suppress("unused")
    class Statistic(private val battery: Double, private val range: Int, private val fuel: Int, private val fuelRange: Int, private val total: Int) {
        fun getElecPercentageValue(): Double = battery
        fun getElecDrivingRangeValue(): Int = range
        fun getFuelPercentageValue(): Int = fuel
        fun getFuelDrivingRangeValue(): Int = fuelRange
        fun getTotalMileageValue(): Int = total
    }

    @Suppress("unused")
    class OnlyBattery {
        fun getElecPercentageValue(): Double = 71.0
        fun getElecDrivingRangeValue(): Int = throw IllegalStateException("no such value")
    }

    @Suppress("unused")
    class Refusing {
        fun getElecPercentageValue(): Double = throw SecurityException("not for this app")
    }

    @Suppress("unused")
    class Bodywork(private val states: Map<Int, Int>) {
        fun getDoorState(area: Int): Int = states[area] ?: -2147482645
    }

    @Suppress("unused")
    class DoorLock(private val states: List<Int>) {
        fun getDoorLockStatus(area: Int): Int = states[area - 1]
    }

    @Test
    fun anElectricCarHasNoFuelToSpeakOf() {
        val status = EnergyStatus.readFrom(Statistic(63.6, 312, 0, 0, 18_450))
        assertEquals(EnergyStatus(63.6, 312, null, null, 18_450), status)
        assertEquals(status, EnergyStatus.parse(EnergyStatus.encode(status)))
        val report = EnergyStatus.report(status)
        assertEquals("64", report["battery_percent"]?.jsonPrimitive?.content)
        assertFalse("fuel_percent" in report)
        assertFalse("not_reported" in report)
    }

    @Test
    fun aHybridHasBoth() {
        assertEquals(EnergyStatus(40.0, 45, 80, 720, 9_000), EnergyStatus.readFrom(Statistic(40.0, 45, 80, 720, 9_000)))
    }

    @Test
    fun whatCannotBeIsNotReported() {
        assertTrue(EnergyStatus.readFrom(Statistic(-10011.0, 2047, 255, 65535, -10011)).empty)
        assertTrue(EnergyStatus.readFrom(Statistic(Double.NaN, 1023, -1, 4095, 0)).empty)
        assertTrue(EnergyStatus.readFrom(Any()).empty)
        assertEquals("error", EnergyStatus.report(EnergyStatus())["status"]?.jsonPrimitive?.content)
    }

    @Test
    fun oneReadingThatFailsLeavesTheOthersAndIsNamed() {
        val report = EnergyStatus.report(EnergyStatus.readFrom(OnlyBattery()))
        assertEquals("71", report["battery_percent"]?.jsonPrimitive?.content)
        assertEquals(listOf("electric range", "odometer"), report["not_reported"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(report["note"]!!.jsonPrimitive.content.contains("never guess"))
        // A refusal is not a missing value: the helper has to hear of it.
        assertThrows(SecurityException::class.java) { EnergyStatus.readFrom(Refusing()) }
    }

    @Test
    fun theOtherDoorsAreBelievedOnlyWhenTheDriversAgrees() {
        val shut = (1..6).associateWith { 0 }
        assertEquals(6, OpeningsStatus.doorsFrom(Bodywork(shut), 0).size)
        assertEquals(setOf("rear_left"), OpeningsStatus.doorsFrom(Bodywork(shut + (3 to 1)), 0).filterValues { it }.keys)
        // The getter says shut and the confirmed reading says open: its numbers mean something else on this car.
        assertEquals(mapOf("driver" to true), OpeningsStatus.doorsFrom(Bodywork(shut), 1))
        assertEquals(mapOf("driver" to false), OpeningsStatus.doorsFrom(null, 0))
        assertEquals(mapOf("driver" to false), OpeningsStatus.doorsFrom(Any(), 0))
        assertEquals(emptyMap<String, Boolean>(), OpeningsStatus.doorsFrom(Bodywork(shut), null))
        // One that is not reported is left out, not called shut.
        assertFalse("trunk" in OpeningsStatus.doorsFrom(Bodywork(shut - 6), 0))
    }

    @Test
    fun theLocksCountOnlyWhenAllFourDoorsAgree() {
        assertEquals(true, OpeningsStatus.lockedFrom(DoorLock(listOf(2, 2, 2, 2))))
        assertEquals(false, OpeningsStatus.lockedFrom(DoorLock(listOf(1, 1, 1, 1))))
        assertNull(OpeningsStatus.lockedFrom(DoorLock(listOf(2, 2, 1, 2))))
        assertNull(OpeningsStatus.lockedFrom(DoorLock(listOf(0, 0, 0, 0))))
        assertNull(OpeningsStatus.lockedFrom(Any()))
    }

    @Test
    fun theReportNamesWhatIsOpenAndWhatIsNotKnown() {
        assertEquals(listOf(0, 0, 3, 100, null, null, null), listOf(0, 2, 3, 100, 101, -1, null).map { OpeningsStatus.percentOpen(it) })
        val status = OpeningsStatus(mapOf("driver" to true, "trunk" to false), mapOf("rear_right" to 40), null)
        assertEquals(status, OpeningsStatus.parse(OpeningsStatus.encode(status)))
        val report = OpeningsStatus.report(status)
        assertEquals(listOf("driver"), report["open_doors_and_lids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("40", report["windows_percent_open"]!!.jsonObject["rear_right"]?.jsonPrimitive?.content)
        assertFalse("doors_locked" in report)
        val missing = report["not_reported"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(missing.containsAll(listOf("rear_left door", "bonnet", "driver window", "whether the doors are locked")))
        assertFalse("trunk" in missing)
        assertEquals("error", OpeningsStatus.report(OpeningsStatus())["status"]?.jsonPrimitive?.content)
        // Every window it reads is a control the registry has.
        for (id in OpeningsStatus.WINDOWS.values) assertTrue(id, VehicleCommandRegistry.known.any { it.id == id })
    }
}
