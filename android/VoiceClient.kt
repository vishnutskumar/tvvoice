package local.tvvoice

import android.content.Context
import android.util.Base64
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * HTTPS client for the LAN TV Voice relay. Resolves host URL and Keystore-encrypted Bearer token
 * via [VoiceSettingsStore] (falling back to optional bundled `res/raw/endpoint.txt` and `res/raw/token.txt`).
 */
internal class VoiceClient(context: Context) {
    fun interface TranscriptListener {
        fun onTranscript(heard: String)
    }

    data class PartialResponse(val text: String, val state: String)

    data class Response(
        val text: String,
        val action: String,
        val actionData: JSONObject?,
        val question: String,
        val error: String,
        val done: Boolean = true,
        val waitMs: Int = 0,
        val summary: String = ""
    )

    class BackendException(message: String) : IOException(message)

    private val appContext: Context = context.applicationContext
    private val settingsStore = VoiceSettingsStore(appContext)

    @Throws(IOException::class)
    fun send(
        pcm: ByteArray,
        appsManifest: JSONArray,
        session: String,
        screenSnapshot: ScreenController.Snapshot?,
        activeConnection: AtomicReference<HttpURLConnection?>?,
        transcriptListener: TranscriptListener?,
        maxSteps: Int = VoiceSettingsStore.DEFAULT_AGENT_STEPS
    ): Response {
        val envelope = try {
            JSONObject().apply {
                put("audio_b64", Base64.encodeToString(pcm, Base64.NO_WRAP))
                put("apps", appsManifest)
                put("session", session)
                put("max_steps", maxSteps.coerceIn(1, 8))
                if (screenSnapshot != null) {
                    put("screen", screenSnapshot.toJson())
                }
            }
        } catch (err: JSONException) {
            throw IOException("Failed to encode request", err)
        }

        val payload = envelope.toString().toByteArray(StandardCharsets.UTF_8)
        val baseUrl = readBaseEndpoint()
        val connection = LanTlsTrust.openConnection(
            "$baseUrl/voice",
            pinnedSha256 = settingsStore.resolveRelayCertPin(baseUrl)
        )
        activeConnection?.set(connection)
        try {
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Bearer ${readBearerToken()}")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("X-Session", session)
            connection.setRequestProperty(
                HostConfigClient.API_VERSION_HEADER,
                HostConfigClient.API_VERSION.toString()
            )
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)

            connection.outputStream.use { it.write(payload) }

            val status = connection.responseCode
            val header = connection.getHeaderField("X-Transcript")
            if (status == 200 && header != null && transcriptListener != null) {
                runCatching {
                    val heard = String(Base64.decode(header, Base64.DEFAULT), StandardCharsets.UTF_8)
                    if (heard.isNotEmpty()) transcriptListener.onTranscript(heard)
                }
            }

            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val rawBody = readAll(stream)
            if (status != 200) {
                throw BackendException(parseErrorBody(rawBody, status))
            }
            return parseResponseJson(rawBody)
        } catch (_: JSONException) {
            throw BackendException("Invalid TV service response")
        } finally {
            activeConnection?.compareAndSet(connection, null)
            connection.disconnect()
        }
    }

    @Throws(IOException::class)
    fun sendStep(
        transcript: String,
        appsManifest: JSONArray,
        session: String,
        screenSnapshot: ScreenController.Snapshot?,
        step: Int,
        maxSteps: Int,
        history: JSONArray,
        mediaPlaying: Boolean,
        stuckHint: Boolean,
        activeConnection: AtomicReference<HttpURLConnection?>?
    ): Response {
        val envelope = try {
            JSONObject().apply {
                put("transcript", transcript)
                put("apps", appsManifest)
                put("session", session)
                put("step", step.coerceIn(1, 8))
                put("max_steps", maxSteps.coerceIn(1, 8))
                put("history", history)
                put("media_playing", mediaPlaying)
                put("stuck_hint", stuckHint)
                if (screenSnapshot != null) {
                    put("screen", screenSnapshot.toJson())
                }
            }
        } catch (err: JSONException) {
            throw IOException("Failed to encode agent step request", err)
        }

        val payload = envelope.toString().toByteArray(StandardCharsets.UTF_8)
        val baseUrl = readBaseEndpoint()
        val connection = LanTlsTrust.openConnection(
            "$baseUrl/voice/step",
            pinnedSha256 = settingsStore.resolveRelayCertPin(baseUrl)
        )
        activeConnection?.set(connection)
        try {
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Bearer ${readBearerToken()}")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("X-Session", session)
            connection.setRequestProperty(
                HostConfigClient.API_VERSION_HEADER,
                HostConfigClient.API_VERSION.toString()
            )
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)

            connection.outputStream.use { it.write(payload) }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val rawBody = readAll(stream)
            if (status != 200) {
                throw BackendException(parseErrorBody(rawBody, status))
            }
            return parseResponseJson(rawBody)
        } catch (_: JSONException) {
            throw BackendException("Invalid TV service response")
        } finally {
            activeConnection?.compareAndSet(connection, null)
            connection.disconnect()
        }
    }

    @Throws(JSONException::class)
    private fun parseResponseJson(rawBody: String): Response {
        val json = JSONObject(rawBody)
        return Response(
            text = json.optString("text", "").trim(),
            action = json.optString("action", ""),
            actionData = json.optJSONObject("action_data"),
            question = json.optString("question", ""),
            error = json.optString("error", ""),
            done = json.optBoolean("done", true),
            waitMs = json.optInt("wait_ms", 0).coerceIn(0, 3000),
            summary = json.optString("summary", "").trim()
        )
    }

    fun sendPartial(
        pcm: ByteArray?,
        length: Int,
        sessionScope: VoiceSessionCoordinator.SessionScope? = null
    ): PartialResponse? {
        if (pcm == null || length < 6400 || sessionScope?.isCancelled() == true) return null
        var connection: HttpURLConnection? = null
        return try {
            val body = JSONObject().apply {
                put("audio_b64", Base64.encodeToString(pcm, 0, length, Base64.NO_WRAP))
            }
            val payload = body.toString().toByteArray(StandardCharsets.UTF_8)
            val baseUrl = readBaseEndpoint()
            val conn = LanTlsTrust.openConnection(
                "$baseUrl/partial",
                pinnedSha256 = settingsStore.resolveRelayCertPin(baseUrl)
            ).apply {
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer ${readBearerToken()}")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connectTimeout = 1000
                readTimeout = 1800
                doOutput = true
                setFixedLengthStreamingMode(payload.size)
            }
            connection = conn
            sessionScope?.onCancel { conn.disconnect() }
            if (sessionScope?.isCancelled() == true) return null
            conn.outputStream.use { it.write(payload) }
            if (conn.responseCode != 200) return null
            val json = JSONObject(readAll(conn.inputStream))
            PartialResponse(
                text = json.optString("text", "").trim(),
                state = json.optString("state", "neutral")
            )
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    @Throws(IOException::class)
    fun sendDpad(keys: Array<String>) {
        val body = try {
            val arr = JSONArray()
            for (key in keys) {
                val trimmed = key.trim()
                if (trimmed.isNotEmpty()) arr.put(trimmed)
            }
            JSONObject().put("keys", arr)
        } catch (err: JSONException) {
            throw IOException("Failed to encode D-pad keys", err)
        }

        val payload = body.toString().toByteArray(StandardCharsets.UTF_8)
        val baseUrl = readBaseEndpoint()
        val connection = LanTlsTrust.openConnection(
            "$baseUrl/dpad",
            pinnedSha256 = settingsStore.resolveRelayCertPin(baseUrl)
        )
        try {
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Bearer ${readBearerToken()}")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = 6000
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val status = connection.responseCode
            if (status != 200) {
                val raw = readAll(connection.errorStream)
                throw BackendException(parseErrorBody(raw, status))
            }
        } finally {
            connection.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun readBaseEndpoint(): String {
        val raw = settingsStore.resolveRelayEndpoint()
        if (raw.isEmpty()) {
            throw BackendException("Configure TV Voice relay URL in Settings")
        }
        return raw
    }

    @Throws(IOException::class)
    private fun readBearerToken(): String = settingsStore.resolveRelayToken()

    companion object {
        private const val CONNECT_TIMEOUT_MS: Int = 3000
        private const val READ_TIMEOUT_MS: Int = 22000

        @Throws(IOException::class)
        private fun readAll(stream: InputStream?): String {
            if (stream == null) return ""
            val sb = StringBuilder()
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    sb.append(line)
                }
            }
            return sb.toString()
        }

        private fun parseErrorBody(rawBody: String?, status: Int): String {
            if (!rawBody.isNullOrEmpty()) {
                runCatching {
                    val err = JSONObject(rawBody).optString("error", "").trim()
                    if (err.isNotEmpty()) return err
                }
            }
            return when (status) {
                403 -> "TV Voice authentication error"
                408, 504 -> "TV service response timed out"
                503 -> "TV service unavailable"
                else -> "TV service error ($status)"
            }
        }
    }
}
