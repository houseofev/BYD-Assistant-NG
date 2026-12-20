package com.bydassistantng.wake

import android.content.Context
import android.os.Build
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.Closeable
import java.io.File
import java.io.IOException

/** The rate the model was trained at, and the one the microphone is opened at. */
internal const val WAKE_SAMPLE_RATE = 16_000

// How much a path through the phrase is helped along while the engine searches. Together with the threshold of the
// chosen sensitivity it was set by ear and by count: on recorded voices it heard "Hi BYD" every time in the quiet and
// about three times in four under noise as loud as the voice, and took none of six minutes of other talk for it.
private const val KEYWORD_SCORE = 1.5f

/**
 * The model the engine listens with, which comes in the APK and is copied out of it once: the engine reads files, and
 * the phrase is given to it as one more file beside them.
 *
 * It is the open-vocabulary keyword spotter of the sherpa-onnx project (`sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`,
 * Apache-2.0): a small speech recogniser that only ever looks for the sounds it is told to, so the phrase can be any
 * the user types and no model has to be trained for it.
 */
internal object WakeModel {
    private const val ASSETS = "wake"
    const val ENCODER = "encoder.int8.onnx"
    const val DECODER = "decoder.onnx"
    const val JOINER = "joiner.int8.onnx"
    const val TOKENS = "tokens.txt"
    const val LEXICON = "lexicon.txt"
    private val FILES = listOf(ENCODER, DECODER, JOINER, TOKENS)
    private const val MARK = "copied-for"

    /** The folder with the model's files in it, copied afresh after every update of the app. Throws when the storage is full. */
    @Throws(IOException::class)
    fun folder(context: Context): File {
        val folder = File(context.filesDir, "wake-model")
        val version = installedVersion(context)
        val mark = File(folder, MARK)
        if (mark.isFile && mark.readText() == version && FILES.all { File(folder, it).length() > 0 }) return folder
        folder.mkdirs()
        mark.delete()
        for (name in FILES) {
            context.assets.open("$ASSETS/$name").use { input -> File(folder, name).outputStream().use { input.copyTo(it) } }
        }
        mark.writeText(version)
        return folder
    }

    /** Looks [words] up in the pronouncing dictionary that comes with the model. */
    fun lookUp(context: Context, words: Set<String>): Map<String, List<String>> = try {
        context.assets.open("$ASSETS/$LEXICON").bufferedReader().useLines { WakeLexicon.find(words, it) }
    } catch (_: IOException) {
        emptyMap()
    }

    private fun installedVersion(context: Context): String = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        "$code/${info.lastUpdateTime}"
    } catch (_: Exception) {
        "unknown"
    }
}

/**
 * Listens for one phrase in sound it is fed, a piece at a time. Not safe to share between threads: whoever feeds it
 * owns it. Creating it loads the engine's native library and the model, which takes a moment and can fail on a unit
 * the library was not built for (an [UnsatisfiedLinkError], which is why callers catch a [Throwable]).
 *
 * @param keywordFile a file with the one line of [WakePhrase.keywordLine] in it.
 */
internal class WakeWordEngine(modelFolder: File, keywordFile: File, sensitivity: WakeSensitivity) : Closeable {
    private val spotter = KeywordSpotter(
        config = KeywordSpotterConfig().apply {
            featConfig = FeatureConfig().apply {
                sampleRate = WAKE_SAMPLE_RATE
                featureDim = 80
            }
            modelConfig = OnlineModelConfig().apply {
                transducer = OnlineTransducerModelConfig().apply {
                    encoder = File(modelFolder, WakeModel.ENCODER).path
                    decoder = File(modelFolder, WakeModel.DECODER).path
                    joiner = File(modelFolder, WakeModel.JOINER).path
                }
                tokens = File(modelFolder, WakeModel.TOKENS).path
                // One thread is plenty for a model this small, and leaves the rest of a head unit's processor alone.
                numThreads = 1
                provider = "cpu"
            }
            maxActivePaths = 4
            keywordsFile = keywordFile.path
            keywordsScore = KEYWORD_SCORE
            keywordsThreshold = sensitivity.threshold
            numTrailingBlanks = 1
        },
    )
    private var stream: OnlineStream = spotter.createStream()

    /** Takes the next piece of sound (16 kHz, one channel, each sample between -1 and 1). True when the phrase was in what it has heard. */
    fun accept(samples: FloatArray): Boolean {
        stream.acceptWaveform(samples, WAKE_SAMPLE_RATE)
        var heard = false
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            if (spotter.getResult(stream).keyword.isNotEmpty()) {
                heard = true
                // Start over, so that the same saying of it is not heard twice.
                spotter.reset(stream)
            }
        }
        return heard
    }

    /** Forgets what it has heard so far: for when the listening starts again after a pause. */
    fun reset() {
        stream.release()
        stream = spotter.createStream()
    }

    override fun close() {
        stream.release()
        spotter.release()
    }
}
