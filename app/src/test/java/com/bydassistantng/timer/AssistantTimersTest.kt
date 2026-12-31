package com.bydassistantng.timer

import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.ui.home.countdown
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The timers on a clock of the test's own: what runs when, what does not run, and how they are listed and stopped. */
class AssistantTimersTest {
    private val job = Job()
    private val scope = CoroutineScope(job + Dispatchers.Unconfined)

    /** [clockMs] is the wall's time; a sleeper wakes by the time the head unit was awake, as `delay` does. */
    private var clockMs = 1_000_000L
    private var awakeMs = 0L
    private val sleepers = mutableListOf<Pair<Long, CompletableDeferred<Unit>>>()

    private fun advance(ms: Long) {
        val end = awakeMs + ms
        while (true) {
            val next = sleepers.filter { it.first <= end }.minByOrNull { it.first } ?: break
            sleepers.remove(next)
            clockMs += next.first - awakeMs
            awakeMs = next.first
            next.second.complete(Unit)
        }
        clockMs += end - awakeMs
        awakeMs = end
    }

    private val events = mutableListOf<String>()
    private var succeed: (TimedCall) -> Boolean = { true }
    private val timers = AssistantTimers(
        scope = scope,
        now = { clockMs },
        sleep = { ms -> CompletableDeferred<Unit>().also { sleepers += (awakeMs + ms) to it }.await() },
        prepare = { events += "ready@$awakeMs" },
        run = { call -> events += "${call.function} ${call.args.getValue("value")}@$awakeMs"; succeed(call) },
        ring = { events += "ring@$awakeMs" },
        log = { },
    )
    private val ends = mutableListOf<TimerEnd>().also { list -> scope.launch { timers.ended.collect { list += it } } }

    private val defrostOff = TimedCall("ac", mapOf("setting" to "frontDefrost", "value" to "off"))
    private val seatOff = TimedCall("seat", mapOf("setting" to "driver.heating", "value" to "off"))

    @After
    fun stop() = job.cancel()

    @Test
    fun theDefrostGoesOffTwentySecondsLater() {
        val timer = timers.set(20_000, "Windshield defrost: off", defrostOff)!!
        assertEquals(listOf(timer), timers.running.value)
        advance(19_999)
        // The link to the car is made ready a little ahead, and nothing is sent early.
        assertEquals(listOf("ready@15000"), events)
        assertEquals(1, timers.remainingMs(timer))
        advance(1)
        assertEquals(listOf("ready@15000", "ac off@20000"), events)
        assertTrue(timers.running.value.isEmpty())
        assertEquals(listOf(TimerEnd(timer, TimerEnd.Outcome.DONE)), ends)
        advance(1_000_000)
        assertEquals(2, events.size)
    }

    @Test
    fun aTimerThatOnlyRingsTouchesNothingElse() {
        timers.set(3_000, "eggs", null)
        advance(3_000)
        assertEquals(listOf("ring@3000"), events)
        assertEquals(TimerEnd.Outcome.RANG, ends.single().outcome)
    }

    @Test
    fun severalRunEachAtItsOwnTimeAndAreListedInThatOrder() {
        timers.set(60_000, "later", seatOff)
        timers.set(10_000, "sooner", defrostOff)
        assertEquals(listOf("sooner", "later"), timers.running.value.map { it.label })
        advance(60_000)
        assertEquals(listOf("ac off@10000", "seat off@60000"), events.filterNot { it.startsWith("ready") })
    }

    @Test
    fun aCancelledTimerDoesNothing() {
        val timer = timers.set(20_000, "a", defrostOff)!!
        advance(16_000)
        assertTrue(timers.cancel(timer.id))
        advance(100_000)
        assertEquals(listOf("ready@15000"), events)
        assertTrue(ends.isEmpty())
        // Not twice, and not one that has run out.
        assertFalse(timers.cancel(timer.id))
        val done = timers.set(1_000, "b", null)!!
        advance(1_000)
        assertFalse(timers.cancel(done.id))
    }

    @Test
    fun whatTheCarRefusesIsSaidToHaveFailed() {
        succeed = { false }
        timers.set(1_000, "a", defrostOff)
        succeed = { error("the link broke") }
        timers.set(2_000, "b", seatOff)
        advance(1_000)
        advance(1_000)
        assertEquals(listOf(TimerEnd.Outcome.FAILED, TimerEnd.Outcome.FAILED), ends.map { it.outcome })
    }

    @Test
    fun aTimerTheHeadUnitSleptThroughIsDroppedAndNotDoneLate() {
        timers.set(60_000, "a", defrostOff)
        advance(30_000)
        // Asleep for ten minutes: the clock goes on, nothing runs.
        clockMs += 600_000
        advance(30_000)
        assertEquals(TimerEnd.Outcome.MISSED, ends.single().outcome)
        assertTrue(events.none { it.startsWith("ac") })
        assertTrue(timers.running.value.isEmpty())
        // A short nap only makes it a little late.
        timers.set(60_000, "b", seatOff)
        advance(30_000)
        clockMs += 40_000
        advance(30_000)
        assertEquals(TimerEnd.Outcome.DONE, ends.last().outcome)
    }

    @Test
    fun theSameCallMadeAgainAtOnceIsOneTimer() {
        val first = timers.set(20_000, "a", defrostOff)!!
        repeat(40) {
            advance(200)
            assertEquals(first, timers.set(20_000, "a", defrostOff))
        }
        assertEquals(1, timers.running.value.size)
        // Another length, another thing, or the user asking anew is a timer of its own.
        assertNotEquals(first, timers.set(30_000, "a", defrostOff))
        assertNotEquals(first, timers.set(20_000, "b", seatOff))
        timers.set(20_000, "a", defrostOff)
        timers.newUserTurn()
        timers.set(20_000, "a", defrostOff)
        assertEquals(5, timers.running.value.size)
    }

    @Test
    fun thereIsAMostThatCanRun() {
        repeat(AssistantTimers.MAX_RUNNING) { assertTrue(timers.set(60_000L + it, "t$it", null) != null) }
        assertNull(timers.set(90_000, "one more", null))
        timers.cancel(timers.running.value.first().id)
        assertTrue(timers.set(90_000, "one more", null) != null)
    }

    // ── Listing and stopping them by voice ──────────────────────────────────────────────────────────────────

    private fun ask(vararg args: Pair<String, String>): JsonObject =
        RunningTimersTool.handle(GeminiFunctionCall(RunningTimersTool.FUNCTION_NAME, JsonObject(args.associate { it.first to JsonPrimitive(it.second) })), timers)

    private fun JsonObject.status() = getValue("status").jsonPrimitive.content

    @Test
    fun theTimersAreListedWithTheTimeLeft() {
        val timer = timers.set(20_000, "Windshield defrost: off", defrostOff)!!
        advance(4_500)
        val listed = ask("action" to "list").getValue("timers").jsonArray.single().jsonObject
        assertEquals(timer.id.toString(), listed.getValue("timer").jsonPrimitive.content)
        assertEquals("Windshield defrost: off", listed.getValue("for").jsonPrimitive.content)
        assertEquals("16", listed.getValue("seconds_left").jsonPrimitive.content)
    }

    @Test
    fun oneIsCancelledByNumberOrWhenItIsTheOnlyOne() {
        assertEquals("error", ask("action" to "cancel").status())
        timers.set(20_000, "a", defrostOff)
        assertEquals("ok", ask("action" to "cancel").status())
        val a = timers.set(30_000, "a", defrostOff)!!
        val b = timers.set(40_000, "b", seatOff)!!
        // Two of them, and none named: neither is guessed at, and the answer lists both.
        val which = ask("action" to "cancel")
        assertEquals("error", which.status())
        assertEquals(2, which.getValue("timers").jsonArray.size)
        assertEquals("error", ask("action" to "cancel", "timer" to "99").status())
        // A number may arrive as 2.0.
        assertEquals("ok", ask("action" to "cancel", "timer" to "${b.id}.0").status())
        assertEquals(listOf(a), timers.running.value)
        timers.set(50_000, "c", null)
        assertEquals("2", ask("action" to "cancel_all").getValue("cancelled").jsonPrimitive.content)
        assertTrue(timers.running.value.isEmpty())
        assertEquals("error", ask("action" to "pause").status())
    }

    @Test
    fun theHomeScreenCountsDownInMinutesAndSeconds() {
        assertEquals("0:20", countdown(20_000))
        assertEquals("0:20", countdown(19_001))
        assertEquals("0:01", countdown(1))
        assertEquals("0:00", countdown(0))
        assertEquals("5:00", countdown(300_000))
        assertEquals("1:02:09", countdown(3_729_000))
    }
}
