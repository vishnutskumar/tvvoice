package local.tvvoice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

/**
 * 100% local Vosk wake-word detector backed by [WakeDecisionPolicy] (SSoT) and
 * absolute sample-index timestamp translation across recognizer resets.
 * Owned strictly by WakeService's single permanent decoder thread.
 */
internal class VoskWakeDetector(context: Context) : WakeDetector {
    private val model: Model
    private val decoder: Recognizer
    private val policy = WakeDecisionPolicy()

    private var totalSamplesFedToVosk: Long = 0L
    private var voskZeroSample: Long = 0L
    private var anchored: Boolean = false
    private var lastLoggedPartial: String = ""

    init {
        val t0 = SystemClock.elapsedRealtime()
        val folder = unpackModel(context.applicationContext)
        model = Model(folder.path)
        decoder = Recognizer(model, 16000f, WAKE_GRAMMAR).apply { setWords(true) }
        Log.i("TVWake", "Vosk loaded in ${SystemClock.elapsedRealtime() - t0}ms")
    }

    override fun feed(
        firstSampleIndex: Long,
        pcm16: ByteArray,
        offset: Int,
        length: Int,
        metrics: PipelineMetrics?,
        playbackActive: Boolean,
        sensitivity: WakeSensitivity
    ): WakeDetector.Match? {
        if (length <= 1) return null
        val samples = length / 2
        if (!anchored) {
            voskZeroSample = firstSampleIndex - totalSamplesFedToVosk
            anchored = true
        }
        val chunk = if (offset == 0 && length == pcm16.size) {
            pcm16
        } else {
            pcm16.copyOfRange(offset, offset + length)
        }

        val t0 = SystemClock.elapsedRealtime()
        val complete = decoder.acceptWaveForm(chunk, length)
        totalSamplesFedToVosk += samples
        metrics?.let { m ->
            m.decoderConsumedSamples.addAndGet(samples.toLong())
            m.recordInferenceMs(SystemClock.elapsedRealtime() - t0)
        }

        if (complete) {
            metrics?.naturalFinals?.incrementAndGet()
            val stable = policy.consumeStablePartialFlag()
            lastLoggedPartial = ""
            return evaluateJson(decoder.result, "vosk-final", stable, playbackActive, sensitivity)
        }
        return checkPartial(metrics, playbackActive, sensitivity)
    }

    private fun checkPartial(
        metrics: PipelineMetrics?,
        playbackActive: Boolean,
        sensitivity: WakeSensitivity
    ): WakeDetector.Match? {
        metrics?.partialCalls?.incrementAndGet()
        try {
            val partial = JSONObject(decoder.partialResult).optString("partial", "").trim()
            when {
                partial.isEmpty() -> metrics?.emptyPartials?.incrementAndGet()
                WakeDecisionPolicy.endsWithWake(partial) -> metrics?.wakePartials?.incrementAndGet()
                partial.contains("hey") -> metrics?.heyOnlyPartials?.incrementAndGet()
            }
            if (partial != lastLoggedPartial) {
                if (partial.contains("hey") || partial.contains("tv")) {
                    Log.i("TVWake", "Partial: $partial")
                }
                lastLoggedPartial = partial
            }
            if (policy.onPartial(partial)) {
                metrics?.forcedFinals?.incrementAndGet()
                lastLoggedPartial = ""
                val finalJson = decoder.finalResult
                decoder.reset()
                anchored = false
                metrics?.resets?.incrementAndGet()
                val match = evaluateJson(finalJson, "vosk-partial-verified", true, playbackActive, sensitivity)
                if (match != null) {
                    policy.reset()
                } else {
                    // Preserve any staged "hey" so a trailing "tv" after a premature final still wakes.
                    policy.clearPartialState()
                }
                return match
            }
        } catch (malformed: JSONException) {
            Log.w("TVWake", "Malformed Vosk partial JSON; resetting", malformed)
            discontinuity(voskZeroSample + totalSamplesFedToVosk, metrics)
        }
        return null
    }

    private fun evaluateJson(
        rawJson: String?,
        source: String,
        hadStablePartial: Boolean,
        playbackActive: Boolean,
        sensitivity: WakeSensitivity
    ): WakeDetector.Match? {
        if (rawJson.isNullOrEmpty()) return null
        try {
            val obj = JSONObject(rawJson)
            val text = obj.optString("text", "").trim()
            if (text.isNotEmpty()) {
                Log.i("TVWake", "Result ($source): $text")
            }
            val tokens = parseTokens(obj.optJSONArray("result"))
            val decision = policy.evaluateFinal(tokens, voskZeroSample, hadStablePartial, playbackActive, sensitivity)
            if (decision.accepted) {
                val endSample = if (decision.endSec >= 0.0) {
                    voskZeroSample + (decision.endSec * 16000.0).roundToLong()
                } else {
                    -1L
                }
                Log.i(
                    "TVWake",
                    "Wake accepted ($source/${decision.reason}) pb=$playbackActive sens=${sensitivity.id} text=\"$text\" endSample=$endSample"
                )
                return WakeDetector.Match("$source:${decision.reason}", endSample)
            }
            if (decision.reason.startsWith("rejected")) {
                Log.i("TVWake", "Wake ${decision.reason} text=\"$text\"")
            }
        } catch (malformed: JSONException) {
            Log.w("TVWake", "Malformed Vosk result JSON; resetting", malformed)
            decoder.reset()
            policy.reset()
            anchored = false
        }
        return null
    }

    override fun discontinuity(nextSampleIndex: Long, metrics: PipelineMetrics?) {
        decoder.reset()
        policy.reset()
        lastLoggedPartial = ""
        voskZeroSample = nextSampleIndex - totalSamplesFedToVosk
        anchored = true
        metrics?.resets?.incrementAndGet()
    }

    override fun close() {
        try {
            decoder.close()
        } finally {
            model.close()
        }
    }

    companion object {
        private const val WAKE_GRAMMAR = "[\"hey tv\", \"[unk]\"]"
        private const val READY_MARKER = "ready_v2"

        @Throws(IOException::class)
        internal fun unpackModel(context: Context): File {
            val root = context.filesDir
            val rootCanonical = root.canonicalPath + File.separator
            val folder = File(root, "vosk-model-small-en-us-0.15")
            val ready = File(folder, READY_MARKER)
            if (ready.isFile) return folder
            ZipInputStream(context.assets.open("model.zip")).use { archive ->
                val buffer = ByteArray(65536)
                while (true) {
                    val entry = archive.nextEntry ?: break
                    val file = File(root, entry.name)
                    if (!file.canonicalPath.startsWith(rootCanonical)) {
                        throw IOException("Invalid model path")
                    }
                    if (entry.isDirectory) {
                        file.mkdirs()
                        continue
                    }
                    file.parentFile?.mkdirs()
                    FileOutputStream(file).use { output ->
                        while (true) {
                            val count = archive.read(buffer)
                            if (count <= 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            ready.createNewFile()
            return folder
        }

        private fun parseTokens(arr: JSONArray?): List<WakeDecisionPolicy.WordToken> {
            if (arr == null || arr.length() == 0) return emptyList()
            val out = ArrayList<WakeDecisionPolicy.WordToken>(arr.length())
            for (i in 0 until arr.length()) {
                val w = arr.optJSONObject(i) ?: continue
                out.add(
                    WakeDecisionPolicy.WordToken(
                        word = w.optString("word", ""),
                        startSec = w.optDouble("start", 0.0),
                        endSec = w.optDouble("end", 0.0),
                        conf = w.optDouble("conf", 0.0)
                    )
                )
            }
            return out
        }
    }
}
