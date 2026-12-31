package com.bydassistantng.routines

import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.timer.TimedCall
import com.bydassistantng.vehicle.VehicleCommandRegistry
import com.bydassistantng.vehicle.VehicleParameter
import com.bydassistantng.vehicle.family
import com.bydassistantng.vehicle.setting
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What may be in a routine, how the list of them is kept, what the assistant may save, and what running one does. */
class RoutinesTest {
    private val cool = RoutineStep("ac", "temperature", "19")
    private val defrostOff = RoutineStep("ac", "frontDefrost", "off", afterSeconds = 20)
    private val pause = RoutineStep("media_control", value = "pause")
    private val window = VehicleCommandRegistry.known.first { it.family == "window" }
        .let { RoutineStep("window", it.setting, (it.parameter as? VehicleParameter.FixedEnum)?.options?.keys?.first() ?: "50") }

    private fun saved(list: List<Routine>, routine: Routine, replacing: String? = null) = (Routines.save(list, routine, replacing) as SaveRoutineResult.Saved).routines
    private fun refused(list: List<Routine>, routine: Routine, replacing: String? = null) = (Routines.save(list, routine, replacing) as SaveRoutineResult.Refused).problem

    @Test
    fun aRoutineIsKeptAndReadBackAsItWas() {
        val list = saved(emptyList(), Routine("  Cool   it down ", listOf(cool, defrostOff, pause), EntryRule(EntryRule.Kind.HOT, 30)))
        assertEquals("Cool it down", list.single().name)
        assertEquals(list, Routines.decode(Routines.encode(list)))
        assertEquals(emptyList<Routine>(), Routines.decode(null))
        assertEquals(emptyList<Routine>(), Routines.decode("not a list"))
    }

    @Test
    fun namesAreOneWhateverTheirCase() {
        val list = saved(emptyList(), Routine("Good night", listOf(pause)))
        assertEquals(RoutineProblem.NameTaken, refused(list, Routine("good NIGHT", listOf(cool))))
        assertEquals("Good night", Routines.find(list, " good night ")?.name)
        assertNull(Routines.find(list, "night"))
        assertNull(Routines.find(list, " "))
        // Replaced in its place, and renamed; the same name is then no clash with itself.
        val two = saved(list, Routine("Work", listOf(cool)))
        val renamed = saved(two, Routine("Bedtime", listOf(cool)), replacing = "good night")
        assertEquals(listOf("Bedtime", "Work"), renamed.map { it.name })
        assertEquals(RoutineProblem.NameTaken, refused(renamed, Routine("work", listOf(cool)), replacing = "Bedtime"))
        assertEquals(listOf("Work"), Routines.delete(renamed, "bedtime").map { it.name })
    }

    @Test
    fun whatIsNotARoutineIsNotSaved() {
        assertEquals(RoutineProblem.NoName, refused(emptyList(), Routine(" ", listOf(cool))))
        assertEquals(RoutineProblem.NoSteps, refused(emptyList(), Routine("A", emptyList())))
        assertEquals(RoutineProblem.TooManySteps, refused(emptyList(), Routine("A", List(Routines.MAX_STEPS + 1) { cool })))
        val full = (1..Routines.MAX_ROUTINES).fold(emptyList<Routine>()) { list, i -> saved(list, Routine("R$i", listOf(cool))) }
        assertEquals(RoutineProblem.Full, refused(full, Routine("One more", listOf(cool))))
        // Changing one of a full list is not adding one.
        assertEquals(Routines.MAX_ROUTINES, saved(full, Routine("R1b", listOf(cool)), replacing = "R1").size)
        for (step in listOf(
            RoutineStep("rocket", "x", "on"), RoutineStep("ac", "warpDrive", "on"), RoutineStep("ac", "temperature", "warm"),
            RoutineStep("media_control", value = "dance"), RoutineStep("open_app", value = " "),
            RoutineStep("run_routine", value = "A"), RoutineStep("set_timer", value = "x"),
        )) assertTrue("$step", refused(emptyList(), Routine("A", listOf(step))) is RoutineProblem.Unknown)
    }

    @Test
    fun aStepIsKeptWithTheValueThatWillBeSent() {
        val steps = saved(emptyList(), Routine("A", listOf(RoutineStep("ac", "TEMPERATURE", "99"), RoutineStep("ac", "frontDefrost", " ON "), RoutineStep("ac", "temperature", "21.0")))).single().steps
        val hottest = (VehicleCommandRegistry.known.first { it.family == "ac" && it.setting == "temperature" }.parameter as VehicleParameter.Range).max
        assertEquals(listOf("temperature" to "$hottest", "frontDefrost" to "on", "temperature" to "21"), steps.map { it.setting to it.value })
    }

    @Test
    fun whatMovesNeverWaitsAndNeverRunsByItself() {
        assertTrue(Routines.moves(window))
        // Asked for by name, with somebody there: as if the window itself had been asked for.
        assertEquals(1, saved(emptyList(), Routine("A", listOf(window))).size)
        assertTrue(refused(emptyList(), Routine("A", listOf(window.copy(afterSeconds = 5)))) is RoutineProblem.Moves)
        for (kind in EntryRule.Kind.entries) assertTrue(refused(emptyList(), Routine("A", listOf(cool, window), EntryRule(kind))) is RoutineProblem.Moves)
        // And every control of the families that move is one.
        for (command in VehicleCommandRegistry.known.filter { it.family in setOf("window", "sunshade", "trunk", "screen") }) {
            assertTrue(command.id, Routines.moves(RoutineStep(command.family, command.setting, "x")))
        }
    }

    @Test
    fun onlyTheCarAndTheMusicCanWait() {
        for (function in listOf("open_app", "navigate_to")) {
            assertTrue(refused(emptyList(), Routine("A", listOf(RoutineStep(function, value = "Home", afterSeconds = 1)))) is RoutineProblem.CannotWait)
            assertEquals(1, saved(emptyList(), Routine("A", listOf(RoutineStep(function, value = "Home")))).size)
        }
        assertTrue(refused(emptyList(), Routine("A", listOf(pause.copy(afterSeconds = Routines.MAX_AFTER_SECONDS + 1)))) is RoutineProblem.CannotWait)
        assertTrue(refused(emptyList(), Routine("A", listOf(pause.copy(afterSeconds = -1)))) is RoutineProblem.CannotWait)
    }

    @Test
    fun aRuleAboutTheWeatherNeedsTheWeather() {
        val hot = EntryRule(EntryRule.Kind.HOT, 30)
        assertEquals(listOf(true, true, false, false), listOf(35, 30, 29, null).map { hot.applies(it) })
        val cold = EntryRule(EntryRule.Kind.COLD, 5)
        assertEquals(listOf(false, true, true, false), listOf(6, 5, -10, null).map { cold.applies(it) })
        assertTrue(EntryRule(EntryRule.Kind.ALWAYS).applies(null))
        // A rule from anywhere is brought within what can be set by hand.
        assertEquals(50, saved(emptyList(), Routine("A", listOf(cool), EntryRule(EntryRule.Kind.HOT, 400))).single().entry?.celsius)
    }

    // ── what the assistant saves ──

    private fun call(args: String) = GeminiFunctionCall("save_routine", Json.parseToJsonElement(args).jsonObject)
    private fun read(args: String) = SaveRoutineTool.read(call(args))
    private fun why(args: String) = (read(args) as SaveRoutineTool.Request.Refused).why

    @Test
    fun theAssistantsRoutineIsReadWithItsWaitsAndItsRule() {
        val request = read(
            """{"name":"Cool it down","steps":[{"what":"ac","setting":"temperature","value":19},{"what":"ac","setting":"frontDefrost","value":"off","after_seconds":20.0},
               {"what":"media_control","value":"pause","after_seconds":"60"}],"when_getting_in":"hot_outside","outside_celsius":30}""",
        ) as SaveRoutineTool.Request.Ok
        assertEquals(listOf(cool, defrostOff, pause.copy(afterSeconds = 60)), request.routine.steps)
        assertEquals(EntryRule(EntryRule.Kind.HOT, 30), request.routine.entry)
        assertEquals(false, request.replace)
        assertEquals("Cool it down", saved(emptyList(), request.routine).single().name)
        val plain = read("""{"name":"A","steps":[],"replace":true}""") as SaveRoutineTool.Request.Ok
        assertNull(plain.routine.entry)
        assertEquals(true, plain.replace)
    }

    @Test
    fun whatItCannotReadItSaysSo() {
        assertTrue(why("""{"name":"A"}""").contains("steps"))
        assertTrue(why("""{"name":"A","steps":["ac on"]}""").contains("object"))
        assertTrue(why("""{"name":"A","steps":[{"what":"ac","value":"on","after_seconds":"soon"}]}""").contains("after_seconds"))
        assertTrue(why("""{"name":"A","steps":[],"when_getting_in":"sometimes"}""").contains("never"))
        assertTrue(why("""{"name":"A","steps":[],"when_getting_in":"cold_outside"}""").contains("outside_celsius"))
        // Each problem has words of its own.
        val problems = listOf(
            RoutineProblem.NoName, RoutineProblem.NoSteps, RoutineProblem.TooManySteps, RoutineProblem.Full, RoutineProblem.NameTaken,
            RoutineProblem.Unknown(cool, "x"), RoutineProblem.Moves(window), RoutineProblem.CannotWait(pause),
        )
        assertEquals(problems.size, problems.map { SaveRoutineTool.explain(it) }.toSet().size)
    }

    // ── running one ──

    private val sent = mutableListOf<TimedCall>()
    private val timed = mutableListOf<Pair<Int, TimedCall>>()

    private var clock = 0L

    private fun runner(works: (TimedCall) -> Boolean = { true }, room: Boolean = true) = RoutineRunner(
        dispatch = { sent += it; works(it) },
        later = { seconds, _, call -> if (room) timed += seconds to call; room },
        label = { it.setting.ifEmpty { it.function } },
        log = { },
        now = { clock },
    )

    @Test
    fun oneCallMadeManyTimesRunsTheRoutineOnce() = runBlocking {
        val runner = runner()
        val next = Routine("Next", listOf(RoutineStep("media_control", value = "next")))
        val first = runner.runAsked(next)
        repeat(20) {
            clock += 900
            assertEquals(first, runner.runAsked(next))
        }
        assertEquals(1, sent.size)
        // Another routine is another matter, and so is the same one once the user has spoken, or after a while.
        runner.runAsked(Routine("Other", listOf(pause)))
        runner.runAsked(next)
        assertEquals(3, sent.size)
        runner.newUserTurn()
        runner.runAsked(next)
        assertEquals(4, sent.size)
        clock += 60_000
        runner.runAsked(next)
        assertEquals(5, sent.size)
        // A touch on the button is always meant.
        runner.run(next)
        runner.run(next)
        assertEquals(7, sent.size)
    }

    @Test
    fun savingTheVerySameRoutineAgainIsNoClash() {
        val routine = Routine("Cool", listOf(cool, defrostOff))
        val list = saved(emptyList(), routine)
        assertEquals(list, saved(list, routine))
        assertEquals(RoutineProblem.NameTaken, refused(list, routine.copy(steps = listOf(cool))))
    }

    @Test
    fun itsStepsAreDoneInOrderAndTheLaterOnesBecomeTimers() = runBlocking {
        val run = runner().run(Routine("A", listOf(cool, defrostOff, pause, RoutineStep("open_app", value = "Maps"), RoutineStep("navigate_to", value = "Home"))))
        assertEquals(
            listOf(
                TimedCall("ac", mapOf("setting" to "temperature", "value" to "19")), TimedCall("media_control", mapOf("action" to "pause")),
                TimedCall("open_app", mapOf("name" to "Maps")), TimedCall("navigate_to", mapOf("destination" to "Home")),
            ),
            sent,
        )
        assertEquals(listOf(20 to TimedCall("ac", mapOf("setting" to "frontDefrost", "value" to "off"))), timed)
        assertEquals(emptyList<StepResult>(), run.failed)
        assertEquals(StepResult.Outcome.WAITING, run.results[1].outcome)
    }

    @Test
    fun aStepThatFailsIsNamedAndTheRestIsStillDone() = runBlocking {
        val run = runner(works = { if (it.function == "ac") error("the car is asleep") else true }, room = false).run(Routine("A", listOf(cool, defrostOff, pause)))
        assertEquals(listOf("temperature", "frontDefrost"), run.failed.map { it.label })
        assertEquals(StepResult.Outcome.DONE, run.results.last().outcome)
        val after = runner()
        after.run(Routine("B", listOf(pause)))
        assertNull(after.running.value)
    }

    @Test
    fun nothingMovesByItselfEvenIfItWasStoredThatWay() = runBlocking {
        val stored = Routine("A", listOf(window, pause), EntryRule(EntryRule.Kind.ALWAYS))
        val run = runner().run(stored, byItself = true)
        assertEquals(listOf("media_control"), sent.map { it.function })
        assertEquals(1, run.failed.size)
        runner().run(Routine("B", listOf(window.copy(afterSeconds = 60))))
        assertEquals(1, sent.size)
        assertEquals(emptyList<Any>(), timed)
    }

    @Test
    fun theFunctionNamesTheRoutinesThereAre() {
        assertTrue(RunRoutineTool.declarationFor(listOf("Cool it down", "Work")).description.contains("\"Cool it down\", \"Work\""))
        assertTrue(RunRoutineTool.declarationFor(emptyList()).description.contains("none yet"))
        // Everything a step may use is offered, and nothing else.
        val what = SaveRoutineTool.declaration.parameters!!.properties!!.getValue("steps").items!!.properties!!.getValue("what").enum!!
        assertEquals((VehicleCommandRegistry.functionNames() + Routines.OTHER_FUNCTIONS).toSet(), what.toSet())
    }
}
