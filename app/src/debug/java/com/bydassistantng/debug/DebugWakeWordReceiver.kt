package com.bydassistantng.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.bydassistantng.service.WheelKeyService
import com.bydassistantng.util.AppLogger
import com.bydassistantng.wake.WAKE_SAMPLE_RATE
import com.bydassistantng.wake.WakeModel
import com.bydassistantng.wake.WakePhrase
import com.bydassistantng.wake.WakeSensitivity
import com.bydassistantng.wake.WakeWordEngine
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * DEBUG BUILDS ONLY. Runs a recording through the wake word's engine, the way the microphone's sound goes through it,
 * and logs how many times the phrase was heard ("WakeCheck: …"). It is how the engine is tried on a unit without
 * anyone speaking: with a recording of the phrase, and with one of ordinary talk that must not set it off.
 *
 * The recording is a WAV file (16 kHz, one channel, 16 bits) in the app's own files folder:
 *
 * `adb push hi.wav /data/local/tmp/ && adb shell run-as <pkg> cp /data/local/tmp/hi.wav files/hi.wav`
 * `adb shell am broadcast -a com.bydassistantng.debug.WAKE_FILE -n <pkg>/com.bydassistantng.debug.DebugWakeWordReceiver --es file hi.wav`
 *
 * `--es phrase "hello car"` listens for another phrase (read with the app's own dictionary), `--ei sensitivity 0..2`
 * sets how easily it is heard (1 by default).
 */
class DebugWakeWordReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // `--ez heard true`: does what the wheel button's service does once the phrase has been heard, without anyone saying it.
        if (intent.getBooleanExtra("heard", false)) {
            val service = WheelKeyService.instance
            AppLogger.log(TAG, if (service == null) "The wheel button's service is not running" else "Acting as if the wake phrase had been heard")
            service?.wakeWordHeardForDebug()
            return
        }
        val name = intent.getStringExtra("file")?.substringAfterLast('/') ?: return
        val phrase = intent.getStringExtra("phrase")
        val sensitivity = WakeSensitivity.of(intent.getIntExtra("sensitivity", WakeSensitivity.DEFAULT.ordinal))
        val app = context.applicationContext
        Thread {
            try {
                val sounds = if (phrase == null) {
                    WakePhrase.DEFAULT_SOUNDS
                } else {
                    when (val reading = WakePhrase.read(phrase) { WakeModel.lookUp(app, it) }) {
                        is WakePhrase.Reading.Ok -> reading.soundsText.also {
                            AppLogger.log(TAG, "\"$phrase\" is read as: $it (spelled: ${reading.spelled}, guessed: ${reading.guessed})")
                        }
                        is WakePhrase.Reading.Refused -> {
                            AppLogger.log(TAG, "\"$phrase\" cannot be listened for: ${reading.problem}")
                            return@Thread
                        }
                    }
                }
                val samples = samplesOf(File(app.filesDir, name).readBytes())
                val keywords = File(app.cacheDir, "wake-check-keyword.txt").apply { writeText(WakePhrase.keywordLine(sounds) + "\n") }
                val loadedAt = SystemClock.elapsedRealtime()
                WakeWordEngine(WakeModel.folder(app), keywords, sensitivity).use { engine ->
                    val startedAt = SystemClock.elapsedRealtime()
                    var heard = 0
                    val chunk = WAKE_SAMPLE_RATE / 10
                    var at = 0
                    while (at < samples.size) {
                        val end = minOf(at + chunk, samples.size)
                        if (engine.accept(samples.copyOfRange(at, end))) heard++
                        at = end
                    }
                    // A little quiet after it, as there is after a phrase said into a microphone.
                    if (engine.accept(FloatArray(WAKE_SAMPLE_RATE * 6 / 10))) heard++
                    val took = SystemClock.elapsedRealtime() - startedAt
                    val seconds = samples.size / WAKE_SAMPLE_RATE.toFloat()
                    AppLogger.log(
                        TAG,
                        "$name: heard $heard time(s) in ${"%.1f".format(seconds)} s of sound ($sensitivity); the engine loaded in ${startedAt - loadedAt} ms " +
                            "and took $took ms, ${"%.2f".format(took / 1000f / seconds)} of real time",
                    )
                }
            } catch (e: Throwable) {
                AppLogger.logError(TAG, "The check of $name failed", e)
            }
        }.start()
    }

    /** The sound of a WAV file with one channel of 16-bit samples, each between -1 and 1. */
    private fun samplesOf(wav: ByteArray): FloatArray {
        val bytes = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (at + 8 <= wav.size) {
            val id = String(wav, at, 4, Charsets.US_ASCII)
            val size = bytes.getInt(at + 4)
            if (id == "data") {
                val count = minOf(size, wav.size - at - 8) / 2
                return FloatArray(count) { bytes.getShort(at + 8 + it * 2) / 32768f }
            }
            at += 8 + size + (size and 1)
        }
        error("no sound in the file")
    }

    private companion object {
        const val TAG = "WakeCheck"
    }
}
