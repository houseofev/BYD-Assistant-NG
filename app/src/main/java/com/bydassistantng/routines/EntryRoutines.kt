package com.bydassistantng.routines

import com.bydassistantng.data.PreferencesRepository
import com.bydassistantng.util.AppLogger
import com.bydassistantng.vehicle.DriverPresence
import com.bydassistantng.vehicle.OutsideTemperatureTool
import com.bydassistantng.vehicle.ShellHelperVehicleController
import com.bydassistantng.vehicle.VehicleDispatchResult
import com.bydassistantng.vehicle.VehicleQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "EntryRoutines"

/**
 * Runs the routines the user has set to run as they get in: after the car has woken, once the driver is in the seat and the
 * driver's door is shut, and once for each wake. It is told of the wake where the greeting is
 * ([com.bydassistantng.greeting.GreetingCoordinator], which explains how the car reports all this) but does not depend on
 * it: the greeting may be off, and none of this needs the internet.
 *
 * It asks the car nothing at all unless a routine is set to run this way and vehicle control is on.
 */
@Singleton
class EntryRoutines internal constructor(
    private val scope: CoroutineScope,
    private val routines: suspend () -> List<Routine>,
    private val carControl: suspend () -> Boolean,
    private val presence: suspend () -> DriverPresence.State?,
    private val outsideCelsius: suspend () -> Int?,
    private val run: suspend (Routine) -> Unit,
    private val now: () -> Long,
    private val sleep: suspend (Long) -> Unit,
    private val log: (String) -> Unit,
) {
    @Inject
    constructor(preferences: PreferencesRepository, car: ShellHelperVehicleController, runner: RoutineRunner) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        routines = { preferences.routines.first() },
        carControl = { preferences.vehicleControlEnabled.first() },
        presence = { read(car, VehicleQuery.DRIVER_PRESENCE)?.let { DriverPresence.parse(it) } },
        outsideCelsius = {
            // Only a reading in Celsius is trusted (see [OutsideTemperatureTool]).
            read(car, VehicleQuery.OUTSIDE_TEMPERATURE)?.let { OutsideTemperatureTool.parse(it) }?.let { it.celsius.takeIf { _ -> it.unitCode == 1 } }
        },
        run = { runner.run(it, byItself = true) },
        now = System::currentTimeMillis,
        sleep = { delay(it) },
        log = { AppLogger.log(TAG, it) },
    )

    private val lock = Any()
    private var watching: Job? = null
    private var lastWakeAt = Long.MIN_VALUE / 2

    /** The car has woken. The same wake can be announced more than once, a moment apart. */
    fun onWake() {
        val at = now()
        synchronized(lock) {
            if (at - lastWakeAt < SAME_WAKE_MS) return
            lastWakeAt = at
            watching?.cancel()
            watching = scope.launch {
                try {
                    watch(at)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Stopped on an error: $e")
                }
            }
        }
    }

    private suspend fun watch(wakeAt: Long) {
        if (routines().none { it.entry != null }) return
        if (!carControl()) {
            log("Vehicle control is off: not watching for the driver")
            return
        }
        log("The car woke: waiting for the driver to sit down and shut the door")
        var steady = 0
        var first = true
        while (now() - wakeAt < WINDOW_MS) {
            val state = presence()
            steady = when {
                state?.ready != true -> 0
                // Seated with the door shut when first looked at: it was so before the app started, and is no flicker.
                first -> STEADY_READS
                else -> steady + 1
            }
            if (state != null) first = false
            if (steady >= STEADY_READS) return runThose()
            sleep(if (state?.nobodyAbout == true) IDLE_POLL_MS else POLL_MS)
        }
        log("The driver was not in the seat within ${WINDOW_MS / 60_000} min of the wake: nothing was run")
    }

    private suspend fun runThose() {
        // Read now and not at the wake: the driver may have been minutes away.
        val set = routines().filter { it.entry != null }
        if (!carControl()) return
        val celsius = if (set.any { it.entry!!.needsTemperature }) readTemperature() else null
        val due = set.filter { it.entry!!.applies(celsius) }
        log("The driver is in${celsius?.let { ", $it degrees outside" } ?: ""}: ${due.size} of ${set.size} routines apply")
        due.forEach { run(it) }
    }

    /** The cluster may have no temperature yet in the first seconds after a wake. */
    private suspend fun readTemperature(): Int? {
        repeat(TEMPERATURE_TRIES) { i ->
            outsideCelsius()?.let { return it }
            if (i < TEMPERATURE_TRIES - 1) sleep(TEMPERATURE_RETRY_MS)
        }
        log("The outside temperature could not be read: routines that depend on it are left out")
        return null
    }

    internal companion object {
        const val WINDOW_MS = 30 * 60_000L
        const val SAME_WAKE_MS = 2 * 60_000L
        const val POLL_MS = 1_000L
        const val IDLE_POLL_MS = 3_000L
        const val STEADY_READS = 2
        const val TEMPERATURE_TRIES = 5
        const val TEMPERATURE_RETRY_MS = 2_000L

        private suspend fun read(car: ShellHelperVehicleController, query: VehicleQuery): String? = try {
            (withContext(Dispatchers.IO) { car.query(query) } as? VehicleDispatchResult.Success)?.note
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}
