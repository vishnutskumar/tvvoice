package local.tvvoice

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Pluggable Speech-to-Text contract (DIP / OCP) for Standalone On-TV mode.
 * Supports 100% offline on-device Vosk transcription as well as BYOK cloud audio endpoints
 * (Gemini multimodal audio, OpenAI / Groq / custom Whisper APIs).
 */
internal interface SpeechTranscriber {
    val modeId: String

    @Throws(IOException::class)
    fun transcribe(
        pcm16: ByteArray,
        scope: VoiceSessionCoordinator.SessionScope?,
        onConnection: ((HttpURLConnection?) -> Unit)? = null
    ): String
}

internal data class AsrProviderSpec(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val requiresApiKey: Boolean,
    val defaultModel: String,
    val defaultEndpoint: String
)

internal object AsrProviderCatalog {
    const val VOSK_LOCAL = "vosk_local"
    const val SPEACHES_LOCAL = "speaches_local"
    const val GEMINI_AUDIO = "gemini_audio"
    const val OPENAI_WHISPER = "openai_whisper"
    const val GROQ_WHISPER = "groq_whisper"

    val PROVIDERS: List<AsrProviderSpec> = listOf(
        AsrProviderSpec(
            id = VOSK_LOCAL,
            displayName = "Local Vosk (On-Device)",
            subtitle = "100% offline on TV · zero API key · zero cloud audio",
            requiresApiKey = false,
            defaultModel = "vosk-model-small-en-us-0.15",
            defaultEndpoint = ""
        ),
        AsrProviderSpec(
            id = SPEACHES_LOCAL,
            displayName = "Speaches / Custom STT",
            subtitle = "Self-hosted Speaches, whisper.cpp, or OpenAI-compatible STT (CPU/GPU)",
            requiresApiKey = false,
            defaultModel = "Systran/faster-whisper-large-v3-turbo",
            defaultEndpoint = "https://192.168.1.10:8000/v1/audio/transcriptions"
        ),
        AsrProviderSpec(
            id = GEMINI_AUDIO,
            displayName = "Gemini Audio (BYOK)",
            subtitle = "High-accuracy multimodal speech via your Gemini key",
            requiresApiKey = true,
            defaultModel = "gemini-2.5-flash",
            defaultEndpoint = "https://generativelanguage.googleapis.com/v1beta"
        ),
        AsrProviderSpec(
            id = OPENAI_WHISPER,
            displayName = "OpenAI Whisper (BYOK)",
            subtitle = "OpenAI Audio Transcriptions API",
            requiresApiKey = true,
            defaultModel = "gpt-4o-mini-transcribe",
            defaultEndpoint = "https://api.openai.com/v1/audio/transcriptions"
        ),
        AsrProviderSpec(
            id = GROQ_WHISPER,
            displayName = "Groq Whisper (BYOK)",
            subtitle = "Ultra-fast whisper-large-v3-turbo via Groq",
            requiresApiKey = true,
            defaultModel = "whisper-large-v3-turbo",
            defaultEndpoint = "https://api.groq.com/openai/v1/audio/transcriptions"
        )
    )

    fun byId(id: String): AsrProviderSpec = PROVIDERS.firstOrNull { it.id == id } ?: PROVIDERS.first()

    fun create(
        context: Context,
        config: VoiceBackendConfig.Standalone,
        asrApiKey: String,
        llmApiKey: String
    ): SpeechTranscriber {
        val spec = byId(config.asrProviderId)
        val sameProvider = when (spec.id) {
            GEMINI_AUDIO -> config.llmProviderId == "gemini"
            OPENAI_WHISPER -> config.llmProviderId == "openai"
            GROQ_WHISPER -> config.llmProviderId == "groq"
            else -> false
        }
        val effectiveKey = if (asrApiKey.isNotBlank()) {
            asrApiKey
        } else if (sameProvider) {
            llmApiKey
        } else {
            ""
        }
        val model = config.asrModel.ifBlank { spec.defaultModel }
        val endpoint = config.asrEndpoint.ifBlank { spec.defaultEndpoint }
        return when (spec.id) {
            VOSK_LOCAL -> VoskOnDeviceTranscriber(context.applicationContext)

            GEMINI_AUDIO -> GeminiAudioTranscriber(effectiveKey, model, endpoint)

            SPEACHES_LOCAL -> OpenAiCompatibleWhisperTranscriber(
                spec.id,
                asrApiKey,
                model,
                endpoint,
                requireKey = false
            )

            OPENAI_WHISPER, GROQ_WHISPER -> OpenAiCompatibleWhisperTranscriber(
                spec.id,
                effectiveKey,
                model,
                endpoint,
                requireKey = true
            )

            else -> VoskOnDeviceTranscriber(context.applicationContext)
        }
    }
}

/** Minimal RIFF WAV wrapper for 16 kHz mono 16-bit PCM buffers. */
internal object PcmWavEncoder {
    fun encode16kMono(pcm16: ByteArray): ByteArray {
        val sampleRate = 16000
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val dataSize = pcm16.size
        val out = ByteArrayOutputStream(44 + dataSize)
        val dos = DataOutputStream(out)
        dos.writeBytes("RIFF")
        writeIntLE(dos, 36 + dataSize)
        dos.writeBytes("WAVE")
        dos.writeBytes("fmt ")
        writeIntLE(dos, 16)
        writeShortLE(dos, 1) // PCM
        writeShortLE(dos, channels)
        writeIntLE(dos, sampleRate)
        writeIntLE(dos, byteRate)
        writeShortLE(dos, channels * (bitsPerSample / 8))
        writeShortLE(dos, bitsPerSample)
        dos.writeBytes("data")
        writeIntLE(dos, dataSize)
        dos.write(pcm16)
        dos.flush()
        return out.toByteArray()
    }

    private fun writeIntLE(out: DataOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun writeShortLE(out: DataOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }
}

/**
 * 100% local full-vocabulary Vosk command transcriber running directly on the TV.
 * Reuses the bundled Vosk acoustic model (zero extra APK bloat, zero network traffic).
 */
internal class VoskOnDeviceTranscriber(private val appContext: Context) : SpeechTranscriber {
    override val modeId: String = AsrProviderCatalog.VOSK_LOCAL

    @Throws(IOException::class)
    override fun transcribe(
        pcm16: ByteArray,
        scope: VoiceSessionCoordinator.SessionScope?,
        onConnection: ((HttpURLConnection?) -> Unit)?
    ): String {
        if (pcm16.isEmpty() || scope?.isCancelled() == true) return ""
        val t0 = SystemClock.elapsedRealtime()
        val model = getOrLoadModel(appContext)
        val recognizer = Recognizer(model, 16000f)
        try {
            var offset = 0
            val step = 8000
            while (offset < pcm16.size) {
                if (scope?.isCancelled() == true) return ""
                val len = minOf(step, pcm16.size - offset)
                val slice = if (offset == 0 && len == pcm16.size) {
                    pcm16
                } else {
                    pcm16.copyOfRange(offset, offset + len)
                }
                recognizer.acceptWaveForm(slice, len)
                offset += len
            }
            val raw = recognizer.finalResult
            val text = try {
                JSONObject(raw).optString("text", "").trim()
            } catch (_: Exception) {
                ""
            }
            Log.i("TVAsr", "Vosk local transcribed in ${SystemClock.elapsedRealtime() - t0}ms: \"$text\"")
            return text
        } finally {
            recognizer.close()
        }
    }

    companion object {
        @Volatile
        private var sharedModel: Model? = null
        private val loadLock = Any()

        @Throws(IOException::class)
        private fun getOrLoadModel(context: Context): Model {
            sharedModel?.let { return it }
            synchronized(loadLock) {
                sharedModel?.let { return it }
                val folder = VoskWakeDetector.unpackModel(context)
                return Model(folder.path).also { sharedModel = it }
            }
        }
    }
}

/** BYOK Gemini multimodal audio transcription (works with standard Gemini API key). */
internal class GeminiAudioTranscriber(
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String
) : SpeechTranscriber {
    override val modeId: String = AsrProviderCatalog.GEMINI_AUDIO

    @Throws(IOException::class)
    override fun transcribe(
        pcm16: ByteArray,
        scope: VoiceSessionCoordinator.SessionScope?,
        onConnection: ((HttpURLConnection?) -> Unit)?
    ): String {
        if (apiKey.isBlank()) throw IOException("Set your Gemini API key in TV Voice Settings")
        if (pcm16.isEmpty() || scope?.isCancelled() == true) return ""
        val wavB64 = Base64.encodeToString(PcmWavEncoder.encode16kMono(pcm16), Base64.NO_WRAP)
        val url = "${baseUrl.trimEnd('/')}/models/$model:generateContent?key=$apiKey"
        val body = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put(
                            "parts",
                            JSONArray()
                                .put(
                                    JSONObject().put(
                                        "text",
                                        "Transcribe this Android TV voice command verbatim. " +
                                            "Return ONLY the spoken words with no quotes or commentary. " +
                                            "If there is no speech, return an empty string."
                                    )
                                )
                                .put(
                                    JSONObject().put(
                                        "inline_data",
                                        JSONObject()
                                            .put("mime_type", "audio/wav")
                                            .put("data", wavB64)
                                    )
                                )
                        )
                    }
                )
            )
            put("generationConfig", JSONObject().put("temperature", 0.0).put("maxOutputTokens", 128))
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 20000
            setRequestProperty("Content-Type", "application/json")
        }
        onConnection?.invoke(conn)
        try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val respStr = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Gemini audio HTTP $code")
            }
            val json = JSONObject(respStr)
            val candidates = json.optJSONArray("candidates") ?: return ""
            val parts = candidates.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return ""
            return parts.optJSONObject(0)?.optString("text", "").orEmpty().trim()
        } finally {
            onConnection?.invoke(null)
            conn.disconnect()
        }
    }
}

/** BYOK OpenAI-compatible multipart Whisper endpoint (OpenAI, Groq, Speaches, whisper.cpp). */
internal class OpenAiCompatibleWhisperTranscriber(
    override val modeId: String,
    private val apiKey: String,
    private val model: String,
    private val endpoint: String,
    private val requireKey: Boolean = true
) : SpeechTranscriber {
    @Throws(IOException::class)
    override fun transcribe(
        pcm16: ByteArray,
        scope: VoiceSessionCoordinator.SessionScope?,
        onConnection: ((HttpURLConnection?) -> Unit)?
    ): String {
        if (requireKey && apiKey.isBlank()) throw IOException("Set your API key in TV Voice Settings")
        if (pcm16.isEmpty() || scope?.isCancelled() == true) return ""
        val wav = PcmWavEncoder.encode16kMono(pcm16)
        val boundary = "----TVVoiceBoundary${SystemClock.elapsedRealtime()}"
        val payload = ByteArrayOutputStream().apply {
            write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
            write("Content-Disposition: form-data; name=\"model\"\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            write("$model\r\n".toByteArray(StandardCharsets.UTF_8))
            write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
            write(
                "Content-Disposition: form-data; name=\"file\"; filename=\"command.wav\"\r\n"
                    .toByteArray(StandardCharsets.UTF_8)
            )
            write("Content-Type: audio/wav\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
            write(wav)
            write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
        }.toByteArray()

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 20000
            if (apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        onConnection?.invoke(conn)
        try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val respStr = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Audio transcription HTTP $code")
            }
            return JSONObject(respStr).optString("text", "").trim()
        } finally {
            onConnection?.invoke(null)
            conn.disconnect()
        }
    }
}
