package com.bydassistantng.wake

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.bydassistantng.util.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "WakeWord"

// A tenth of a second at a time: often enough that the phrase is answered at once, seldom enough to cost little.
private const val CHUNK_SAMPLES = WAKE_SAMPLE_RATE / 10

// While the assistant is busy the microphone is its own; this is how often the listener looks whether it is free again.
private const val BUSY_POLL_MS = 300L

// The assistant's last words are still in the cabin for a moment after it has stopped: not to be listened to.
private const val AFTER_BUSY_MS = 1_000L

// After the phrase was heard, whoever asked for it gets this long to become busy before the listening goes on.
private const val AFTER_HEARD_MS = 1_500L

// A microphone that stopped in the middle of listening is opened again after this long.
private const val MICROPHONE_GAVE_OUT_MS = 1_000L

// A microphone that could not be opened (taken by something else, or the permission is gone) is tried again this often.
private const val NO_MICROPHONE_RETRY_MS = 5_000L

// The sources to try, in order: the one tuned for recognising speech, then the plain microphone.
private val SOURCES = listOf(
    MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
    MediaRecorder.AudioSource.MIC to "MIC",
)

/**
 * Listens to the microphone for the wake phrase, on the car and without the internet, and tells whoever started it
 * when the phrase is heard. It is the one part of the app that has the microphone open when nobody has pressed
 * anything, so it does as little as it can with what it hears: the sound goes into the engine ([WakeWordEngine]) and
 * nowhere else, is never written down, and is not kept once the engine has looked at it.
 *
 * It listens only while it is wanted and the assistant is idle: while a conversation or a broadcast is on (the
 * `busy` it is given), the microphone is let go of, so the two never hear each other, and the assistant saying the
 * phrase itself cannot start it again.
 *
 * The engine is native code, and native code that fails takes the whole app with it, where nothing can catch it. So a
 * note is left before the engine is started, and taken away once it has loaded and has been run once, on half a second
 * of silence, which is everything it will ever do. If the note is still there at the next start, the engine did not
 * survive the last one, and it is not started again (the app would die at every start) until the user switches the wake
 * word on anew ([forgive]).
 */
@Singleton
class WakeWordListener @Inject constructor(@ApplicationContext private val context: Context) {
    enum class State {
        /** Not asked for. */
        OFF,

        /** The engine is being loaded. */
        STARTING,

        LISTENING,

        /** The assistant is busy: the microphone is its own for now. */
        PAUSED,

        /** The microphone could not be opened; it is tried again in a moment. */
        NO_MICROPHONE,

        /** The engine could not be started on this unit. */
        FAILED,
    }

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * Whoever the listening is for: [busy] is asked often, from the listener's own thread, whether the assistant has
     * the microphone, and [onHeard] is called on that thread too, once for each time the phrase is heard.
     */
    class Host(val busy: () -> Boolean, val onHeard: () -> Unit)

    private var worker: Worker? = null

    // The service that hosts the listening is stopped and started again by the system now and then, and the new one
    // can be up before the old one has gone. So the listening belongs to the last host that asked for it: it is that
    // host the phrase is reported to, and only that host can stop it.
    @Volatile private var host: Host? = null

    private val startingNote get() = File(context.filesDir, "wake-starting")

    /** The user has switched the wake word on by hand: a start that once took the app down may be tried again. */
    fun forgive() {
        startingNote.delete()
    }

    /**
     * Starts listening for [sounds] (see [WakePhrase]) on behalf of [host], or starts over with new ones. Listening
     * that is already going on for the same sounds simply goes on, for the new host.
     */
    @Synchronized
    fun start(sounds: String, sensitivity: WakeSensitivity, host: Host) {
        this.host = host
        val current = worker
        if (current != null && current.isAlive && current.sounds == sounds && current.sensitivity == sensitivity) return
        halt()
        if (!WakePhrase.areSounds(sounds)) {
            AppLogger.log(TAG, "The phrase kept in the settings is not one the engine can listen for")
            _state.value = State.FAILED
            return
        }
        _state.value = State.STARTING
        worker = Worker(sounds, sensitivity).also { it.start() }
    }

    /**
     * Stops listening and lets go of the microphone and the engine, if the listening is [host]'s: a host that has been
     * replaced meanwhile stops nothing.
     */
    @Synchronized
    fun stop(host: Host) {
        if (this.host !== host) return
        this.host = null
        halt()
        _state.value = State.OFF
    }

    private fun halt() {
        val current = worker ?: return
        worker = null
        current.running = false
        current.interrupt()
        // A read that is waiting for sound does not hear an interrupt: stopping the recording is what ends it.
        current.record?.let { runCatching { it.stop() } }
        // Not waited for: the thread lets go of the microphone by itself within a tenth of a second.
    }

    private inner class Worker(val sounds: String, val sensitivity: WakeSensitivity) : Thread("wake-word") {
        @Volatile var running = true

        /** The microphone while it is open, for [stop] to end a read that is waiting. */
        @Volatile var record: AudioRecord? = null

        init {
            isDaemon = true
        }

        // Asked of whoever hosts the listening now. With no host there is nobody to listen for.
        private fun busy(): Boolean = host?.busy?.invoke() ?: true

        /** Says where the listening stands, unless this thread has been replaced meanwhile. */
        private fun say(state: WakeWordListener.State) {
            synchronized(this@WakeWordListener) { if (worker === this) _state.value = state }
        }

        override fun run() {
            if (startingNote.exists()) {
                AppLogger.log(TAG, "The engine took the app down the last time it was started: not starting it until the wake word is switched on again")
                say(WakeWordListener.State.FAILED)
                return
            }
            val engine = try {
                startingNote.writeText("")
                val keywords = File(context.filesDir, "wake-keyword.txt").apply { writeText(WakePhrase.keywordLine(sounds) + "\n") }
                WakeWordEngine(WakeModel.folder(context), keywords, sensitivity).also {
                    // Once through the whole of it, on silence: what does not survive this does not survive a microphone either.
                    it.accept(FloatArray(WAKE_SAMPLE_RATE / 2))
                    it.reset()
                    startingNote.delete()
                }
            } catch (e: Throwable) {
                // The native library is missing for this processor, or the storage is full: the wake word is off, the rest goes on.
                // That is a failure the app lived through, so it may be tried again.
                startingNote.delete()
                AppLogger.logError(TAG, "The wake word's engine could not be started", e)
                say(WakeWordListener.State.FAILED)
                return
            }
            AppLogger.log(TAG, "Listening for the wake phrase (${sounds.split(' ').size} sounds, sensitivity $sensitivity)")
            try {
                listen(engine)
            } catch (_: InterruptedException) {
                // Stopped while it slept.
            } catch (e: Throwable) {
                AppLogger.logError(TAG, "The wake word stopped", e)
                say(WakeWordListener.State.FAILED)
            } finally {
                engine.close()
            }
        }

        private fun listen(engine: WakeWordEngine) {
            val shorts = ShortArray(CHUNK_SAMPLES)
            val floats = FloatArray(CHUNK_SAMPLES)
            while (running) {
                if (busy()) {
                    say(WakeWordListener.State.PAUSED)
                    while (running && busy()) sleep(BUSY_POLL_MS)
                    sleep(AFTER_BUSY_MS)
                    continue
                }
                val record = open()
                if (record == null) {
                    say(WakeWordListener.State.NO_MICROPHONE)
                    sleep(NO_MICROPHONE_RETRY_MS)
                    continue
                }
                var heard = false
                var gaveOut = false
                try {
                    engine.reset()
                    this.record = record
                    record.startRecording()
                    // A microphone that something else still holds opens, but does not start.
                    if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        gaveOut = true
                    } else {
                        say(WakeWordListener.State.LISTENING)
                    }
                    while (running && !gaveOut && !busy()) {
                        val read = record.read(shorts, 0, shorts.size)
                        if (read <= 0) {
                            if (running) AppLogger.log(TAG, "The microphone stopped giving sound ($read): opening it again")
                            gaveOut = true
                            break
                        }
                        for (i in 0 until read) floats[i] = shorts[i] / 32768f
                        if (engine.accept(if (read == floats.size) floats else floats.copyOf(read))) {
                            heard = true
                            break
                        }
                    }
                } finally {
                    this.record = null
                    runCatching { record.stop() }
                    record.release()
                }
                // A microphone that gave out (the system took it back) is opened again, after a breath rather than at once.
                if (gaveOut && running) sleep(MICROPHONE_GAVE_OUT_MS)
                if (heard && running) {
                    AppLogger.log(TAG, "The wake phrase was heard")
                    host?.onHeard?.invoke()
                    sleep(AFTER_HEARD_MS)
                }
            }
        }

        private fun open(): AudioRecord? {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
            val minBuffer = AudioRecord.getMinBufferSize(WAKE_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) return null
            for ((source, name) in SOURCES) {
                val record = try {
                    AudioRecord(source, WAKE_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer * 2, CHUNK_SAMPLES * 4))
                } catch (e: Exception) {
                    AppLogger.log(TAG, "Could not open the $name microphone: ${e.javaClass.simpleName}")
                    continue
                }
                if (record.state == AudioRecord.STATE_INITIALIZED) return record
                record.release()
            }
            return null
        }
    }
}
