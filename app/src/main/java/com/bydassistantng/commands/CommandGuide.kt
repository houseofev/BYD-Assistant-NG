package com.bydassistantng.commands

import androidx.annotation.StringRes
import com.bydassistantng.R
import com.bydassistantng.apps.AppLauncherTool
import com.bydassistantng.apps.CloseAppTool
import com.bydassistantng.audio.PlaySoundOutsideTool
import com.bydassistantng.audio.SpeakOutsideTool
import com.bydassistantng.cluster.ClusterScreenTool
import com.bydassistantng.gemini.END_CONVERSATION_FUNCTION
import com.bydassistantng.gemini.SwitchableFeature
import com.bydassistantng.media.MediaControlTool
import com.bydassistantng.media.PlayMediaTool
import com.bydassistantng.memory.ForgetMemoryTool
import com.bydassistantng.memory.RememberTool
import com.bydassistantng.navigation.NavigationTool
import com.bydassistantng.navigation.SavePlaceTool
import com.bydassistantng.passenger.PassengerScreenTool
import com.bydassistantng.routines.RunRoutineTool
import com.bydassistantng.routines.SaveRoutineTool
import com.bydassistantng.timer.RunningTimersTool
import com.bydassistantng.timer.SetTimerTool
import com.bydassistantng.vehicle.DiLinkPlatform
import com.bydassistantng.vehicle.ReadCarTool
import com.bydassistantng.vehicle.SetDriveModeTool
import com.bydassistantng.vehicle.SunroofTool
import com.bydassistantng.vehicle.VehicleCommand
import com.bydassistantng.vehicle.VehicleCommandRegistry
import com.bydassistantng.vehicle.VolumeTool
import com.bydassistantng.vehicle.byFamily

/**
 * What the "What you can say" page of the settings lists. The car's controls are taken from the registry itself, so they are
 * never out of date; everything else the assistant can do has an entry here, and a test compares the entries with the
 * functions the assistant is really given: a function added without one fails the build.
 */
object CommandGuide {
    enum class Group(@StringRes val title: Int) {
        TALK(R.string.commands_group_talk),
        TIME(R.string.commands_group_time),
        ASK(R.string.commands_group_ask),
        MORE(R.string.commands_group_more),
    }

    /** One thing the assistant can do, with a phrase or two; [functions] are the ones it does it with, [feature] the switch it needs. */
    data class Entry(
        val group: Group,
        @StringRes val title: Int,
        @StringRes val say: Int,
        val functions: Set<String>,
        val feature: SwitchableFeature? = null,
        val reading: Set<ReadCarTool.What> = emptySet(),
    )

    val entries: List<Entry> = listOf(
        Entry(Group.TALK, R.string.cmd_navigate, R.string.cmd_navigate_say, setOf(NavigationTool.FUNCTION_NAME)),
        Entry(Group.TALK, R.string.cmd_save_place, R.string.cmd_save_place_say, setOf(SavePlaceTool.FUNCTION_NAME)),
        Entry(Group.TALK, R.string.cmd_open_app, R.string.cmd_open_app_say, setOf(AppLauncherTool.FUNCTION_NAME, CloseAppTool.FUNCTION_NAME)),
        Entry(Group.TALK, R.string.cmd_play, R.string.cmd_play_say, setOf(PlayMediaTool.FUNCTION_NAME)),
        Entry(Group.TALK, R.string.cmd_media, R.string.cmd_media_say, setOf(MediaControlTool.FUNCTION_NAME)),
        Entry(Group.TALK, R.string.cmd_volume, R.string.cmd_volume_say, setOf(VolumeTool.FUNCTION_NAME)),
        Entry(Group.TALK, R.string.cmd_passenger, R.string.cmd_passenger_say, setOf(PassengerScreenTool.FUNCTION_NAME), SwitchableFeature.VEHICLE_CONTROL),
        // Google Search is a tool of the server's own and has no function here.
        Entry(Group.TALK, R.string.cmd_search, R.string.cmd_search_say, emptySet(), SwitchableFeature.WEB_SEARCH),
        Entry(Group.TALK, R.string.cmd_end, R.string.cmd_end_say, setOf(END_CONVERSATION_FUNCTION)),
        Entry(Group.TIME, R.string.cmd_timer, R.string.cmd_timer_say, setOf(SetTimerTool.FUNCTION_NAME, RunningTimersTool.FUNCTION_NAME)),
        Entry(Group.TIME, R.string.cmd_routine, R.string.cmd_routine_say, setOf(RunRoutineTool.FUNCTION_NAME, SaveRoutineTool.FUNCTION_NAME)),
        Entry(Group.TIME, R.string.cmd_remember, R.string.cmd_remember_say, setOf(RememberTool.FUNCTION_NAME, ForgetMemoryTool.FUNCTION_NAME), SwitchableFeature.LONG_TERM_MEMORY),
        read(R.string.banner_battery, R.string.cmd_battery_say, ReadCarTool.What.BATTERY_AND_RANGE),
        read(R.string.banner_openings, R.string.cmd_openings_say, ReadCarTool.What.DOORS_AND_WINDOWS),
        read(R.string.cmd_tyres, R.string.cmd_tyres_say, ReadCarTool.What.TYRES),
        read(R.string.cmd_temperature, R.string.cmd_temperature_say, ReadCarTool.What.OUTSIDE_TEMPERATURE, ReadCarTool.What.INSIDE_TEMPERATURE),
        read(R.string.cmd_air, R.string.cmd_air_say, ReadCarTool.What.AIR_QUALITY),
        Entry(
            Group.MORE, R.string.cmd_speak_outside, R.string.cmd_speak_outside_say,
            setOf(SpeakOutsideTool.FUNCTION_NAME, PlaySoundOutsideTool.FUNCTION_NAME), SwitchableFeature.EXTERIOR_SPEAKER,
        ),
        Entry(Group.MORE, R.string.cmd_drive_mode, R.string.cmd_drive_mode_say, setOf(SetDriveModeTool.FUNCTION_NAME), SwitchableFeature.DRIVE_MODES),
        Entry(Group.MORE, R.string.cmd_cluster, R.string.cmd_cluster_say, setOf(ClusterScreenTool.FUNCTION_NAME), SwitchableFeature.CLUSTER_SCREEN),
    )

    private fun read(@StringRes title: Int, @StringRes say: Int, vararg what: ReadCarTool.What) =
        Entry(Group.ASK, title, say, setOf(ReadCarTool.FUNCTION_NAME), SwitchableFeature.VEHICLE_CONTROL, what.toSet())

    /** Functions that are there only to say no. */
    internal val NOT_LISTED = setOf(SunroofTool.FUNCTION_NAME)

    /** A control of the car, and whether this car has it. */
    data class Control(val command: VehicleCommand, val here: Boolean)

    /** Every control the registry knows, by family, in its order. */
    fun controls(): Map<String, List<Control>> =
        VehicleCommandRegistry.commandsFor(DiLinkPlatform.UNKNOWN).known.byFamily()
            .mapValues { (_, commands) -> commands.map { Control(it, here = VehicleCommandRegistry.byId(it.id) != null) } }
}
