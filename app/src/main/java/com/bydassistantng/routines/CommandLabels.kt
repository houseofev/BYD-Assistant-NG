package com.bydassistantng.routines

import android.content.Context
import androidx.annotation.StringRes
import com.bydassistantng.R
import com.bydassistantng.apps.AppLauncherTool
import com.bydassistantng.gemini.mediaActionText
import com.bydassistantng.media.MediaControlTool
import com.bydassistantng.navigation.NavigationTool
import com.bydassistantng.util.AppLanguage
import com.bydassistantng.vehicle.VehicleCommand
import com.bydassistantng.vehicle.VehicleParameter
import com.bydassistantng.vehicle.labelFor

/**
 * What the assistant's functions and their values are called on the screens, in the app's language. The registry's own words
 * for values ("whole_car", "feetAndDefrost") are for the model; a person is shown these.
 */
object CommandLabels {
    /** Every value word the registry has (a test keeps the two in step). */
    internal val WORDS: Map<String, Int> = mapOf(
        "on" to R.string.word_on, "off" to R.string.word_off, "face" to R.string.word_face, "faceAndFeet" to R.string.word_face_feet,
        "feet" to R.string.word_feet, "feetAndDefrost" to R.string.word_feet_defrost, "defrost" to R.string.word_defrost,
        "open" to R.string.word_open, "close" to R.string.word_close, "stop" to R.string.word_stop, "half" to R.string.word_half,
        "breath" to R.string.word_breath, "unmute" to R.string.word_unmute, "mute" to R.string.word_mute, "whole_car" to R.string.word_whole_car,
        "front" to R.string.word_front, "back_seats" to R.string.word_back_seats, "soft" to R.string.word_soft, "standard" to R.string.word_standard,
        "strong" to R.string.word_strong, "surround" to R.string.word_surround, "interactive" to R.string.word_interactive,
        "exclusive" to R.string.word_exclusive, "fidelity" to R.string.word_fidelity, "dynamic" to R.string.word_dynamic, "heavy" to R.string.word_heavy,
        "speech" to R.string.word_speech, "custom" to R.string.word_custom, "horizontal" to R.string.word_horizontal, "vertical" to R.string.word_vertical,
        "pink" to R.string.word_pink, "magenta" to R.string.word_magenta, "purple" to R.string.word_purple, "dark_blue" to R.string.word_dark_blue,
        "blue" to R.string.word_blue, "sky_blue" to R.string.word_sky_blue, "cyan" to R.string.word_cyan, "mint" to R.string.word_mint,
        "light_green" to R.string.word_light_green, "green" to R.string.word_green, "lime" to R.string.word_lime, "yellow" to R.string.word_yellow,
        "gold" to R.string.word_gold, "amber" to R.string.word_amber, "orange" to R.string.word_orange, "deep_orange" to R.string.word_deep_orange,
        "red" to R.string.word_red, "crimson" to R.string.word_crimson, "coral" to R.string.word_coral, "warm_white" to R.string.word_warm_white,
        "cold_white" to R.string.word_cold_white, "ice_blue" to R.string.word_ice_blue, "cool" to R.string.word_cool, "heat" to R.string.word_heat,
        "low" to R.string.word_low, "medium" to R.string.word_medium, "middle" to R.string.word_medium, "high" to R.string.word_high,
        "start" to R.string.word_start, "take" to R.string.word_take, "save" to R.string.word_save, "outside" to R.string.word_outside,
        "inside" to R.string.word_inside, "auto" to R.string.word_auto,
    )

    /** Every family of the registry, and the functions that are not the car's (a test keeps them in step too). */
    internal val FAMILIES: Map<String, Int> = mapOf(
        "ac" to R.string.fam_ac, "window" to R.string.fam_window, "sunshade" to R.string.fam_sunshade, "audio" to R.string.fam_audio,
        "trunk" to R.string.fam_trunk, "screen" to R.string.fam_screen, "mirrors" to R.string.fam_mirrors, "ambient" to R.string.fam_ambient,
        "fridge" to R.string.fam_fridge, "seat" to R.string.fam_seat, "steeringWheel" to R.string.fam_wheel, "dashcam" to R.string.fam_dashcam,
        "cabin" to R.string.fam_cabin, MediaControlTool.FUNCTION_NAME to R.string.fam_music, AppLauncherTool.FUNCTION_NAME to R.string.fam_open_app,
        NavigationTool.FUNCTION_NAME to R.string.fam_navigate,
    )

    private fun text(context: Context, @StringRes id: Int, vararg args: Any) = AppLanguage.string(context, id, *args)

    fun family(context: Context, name: String): String = FAMILIES[name]?.let { text(context, it) } ?: name

    fun word(context: Context, value: String): String =
        (WORDS[value] ?: WORDS.entries.firstOrNull { it.key.equals(value, ignoreCase = true) }?.value)?.let { text(context, it) } ?: value

    fun command(context: Context, command: VehicleCommand): String = command.labelFor(AppLanguage.locale(context).language)

    /** "Windshield defrost: off", "A/C temperature: 19 °C". */
    fun command(context: Context, command: VehicleCommand, value: String): String {
        val shown = when (val parameter = command.parameter) {
            is VehicleParameter.Range -> value + (parameter.unit?.let { " $it" } ?: "")
            is VehicleParameter.FixedEnum -> word(context, value)
        }
        return "${command(context, command)}: $shown"
    }

    fun media(context: Context, action: String): String = text(context, R.string.banner_media, mediaActionText(context, action))

    fun of(context: Context, step: RoutineStep): String = when (step.function) {
        MediaControlTool.FUNCTION_NAME -> media(context, step.value)
        AppLauncherTool.FUNCTION_NAME, NavigationTool.FUNCTION_NAME -> "${family(context, step.function)}: ${step.value}"
        else -> Routines.commandOf(step)?.let { command(context, it, step.value) } ?: "${family(context, step.function)}: ${word(context, step.value)}"
    }

    /** "20 s", "5 min". */
    fun length(context: Context, seconds: Int): String =
        if (seconds >= 60 && seconds % 60 == 0) text(context, R.string.time_minutes, (seconds / 60).toString()) else text(context, R.string.time_seconds, seconds.toString())
}
