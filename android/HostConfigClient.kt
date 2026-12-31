package local.tvvoice

import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

internal data class HostToolSpec(
    val id: String,
    val displayName: String,
    val subscriptionLabel: String,
    val installed: Boolean,
    val signedIn: Boolean,
    val apiKeyEnv: String,
    val defaultModel: String,
    val models: List<String>,
    val efforts: List<String>,
    val profiles: List<String>
)

internal data class HostAuthState(
    val orchestrator: String,
    val profile: String,
    val signedIn: Boolean,
    val loginRunning: Boolean,
    val verificationUrl: String,
    val userCode: String,
    val envVar: String,
    val detail: String
)

internal sealed interface HostAuthResult {
    data class Ok(val state: HostAuthState) : HostAuthResult

    data class Error(val message: String) : HostAuthResult
}

internal sealed interface HostPairResult {
    data class Paired(val bearerToken: String, val certPinSha256: String = "") : HostPairResult

    data class Error(val message: String) : HostPairResult
}

internal data class HostAsrModelSpec(val id: String, val description: String, val cached: Boolean)

internal data class HostConfigState(
    val orchestrator: String,
    val model: String,
    val reasoningEffort: String,
    val subscriptionProfile: String,
    val asrDevice: String,
    val asrDevicePref: String,
    val cudaAvailable: Boolean,
    val accelerators: List<String>,
    val asrModel: String,
    val asrStatus: String,
    val asrError: String,
    val asrModels: List<HostAsrModelSpec>,
    val tools: List<HostToolSpec>
) {
    fun currentTool(): HostToolSpec? = tools.firstOrNull { it.id == orchestrator }

    fun hasAccelerator(): Boolean = cudaAvailable || accelerators.isNotEmpty()

    fun acceleratorNames(): List<String> {
        val raw = accelerators.ifEmpty { if (cudaAvailable) listOf("cuda") else emptyList() }
        return raw.map { id ->
            when (id.lowercase()) {
                "cuda" -> "NVIDIA CUDA GPU"
                "rocm" -> "AMD ROCm GPU"
                "apple-ane" -> "Apple Neural Engine / Metal"
                "intel-npu" -> "Intel NPU"
                "hailo-npu" -> "Hailo NPU"
                "rockchip-npu" -> "Rockchip NPU"
                "coral-tpu" -> "Coral Edge TPU"
                "drm-gpu" -> "DRM GPU"
                "external" -> "External GPU / NPU Endpoint"
                else -> id.uppercase()
            }
        }
    }

    fun acceleratorSummary(): String {
        val names = acceleratorNames()
        return if (names.isEmpty()) {
            "CPU mode · no GPU / NPU accelerator attached"
        } else {
            "${names.joinToString(" · ")} detected on host"
        }
    }
}

internal sealed interface HostConfigResult {
    data class Ok(val state: HostConfigState) : HostConfigResult

    data class Error(val message: String) : HostConfigResult
}

/**
 * Authenticated HTTPS control-plane client for live host agent, subscription, and ASR configuration.
 * Surfaces exact server validation errors (e.g., uninstalled CLI tool or unavailable CUDA GPU)
 * cleanly to the TV Settings UI.
 */
internal object HostConfigClient {
    const val API_VERSION = 1
    const val API_VERSION_HEADER = "X-TVVoice-API-Version"

    fun pairWithCode(
        baseUrl: String,
        pairingCode: String,
        expectedPin: String = "",
        setupId: String? = null
    ): HostPairResult {
        if (baseUrl.isBlank()) return HostPairResult.Error("Set a Host Server URL first")
        val capturedPin = AtomicReference<String?>(null)
        return try {
            val conn = LanTlsTrust.openConnection(
                "$baseUrl/pair",
                pinnedSha256 = expectedPin,
                captureFingerprint = capturedPin
            ).apply {
                requestMethod = "POST"
                instanceFollowRedirects = false
                doOutput = true
                connectTimeout = 4000
                readTimeout = 6000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty(API_VERSION_HEADER, API_VERSION.toString())
            }
            try {
                val payload = JSONObject()
                    .put("code", pairingCode.trim())
                    .put("setup_id", setupId)
                    .toString()
                    .toByteArray(StandardCharsets.UTF_8)
                conn.outputStream.use { it.write(payload) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val msg = try {
                        JSONObject(raw).optString("error", "").trim()
                    } catch (_: Exception) {
                        ""
                    }
                    HostPairResult.Error(msg.ifEmpty { "Pairing failed (HTTP $code)" })
                } else {
                    val tok = JSONObject(raw).optString("token", "").trim()
                    if (tok.isEmpty()) {
                        HostPairResult.Error("Host did not return a pairing token")
                    } else {
                        HostPairResult.Paired(tok, expectedPin.ifBlank { capturedPin.get().orEmpty() })
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (err: Exception) {
            HostPairResult.Error("Host unreachable (${err.javaClass.simpleName})")
        }
    }

    fun fetch(baseUrl: String, token: String, certPin: String = ""): HostConfigResult {
        if (baseUrl.isBlank()) return HostConfigResult.Error("Set a Host Server URL first")
        return request("GET", "$baseUrl/config", token, null, certPin)
    }

    fun update(baseUrl: String, token: String, patch: JSONObject, certPin: String = ""): HostConfigResult {
        if (baseUrl.isBlank()) return HostConfigResult.Error("Set a Host Server URL first")
        return request("POST", "$baseUrl/config", token, patch, certPin)
    }

    fun startDeviceLogin(
        baseUrl: String,
        token: String,
        orchestrator: String,
        profile: String,
        certPin: String = ""
    ): HostAuthResult {
        if (baseUrl.isBlank()) return HostAuthResult.Error("Set a Host Server URL first")
        val body = JSONObject().put("orchestrator", orchestrator).put("subscription_profile", profile)
        return authRequest("POST", "$baseUrl/auth/start", token, body, certPin)
    }

    fun checkAuthStatus(
        baseUrl: String,
        token: String,
        orchestrator: String,
        profile: String,
        certPin: String = ""
    ): HostAuthResult {
        if (baseUrl.isBlank()) return HostAuthResult.Error("Set a Host Server URL first")
        val encOrch = java.net.URLEncoder.encode(orchestrator, "UTF-8")
        val encProf = java.net.URLEncoder.encode(profile, "UTF-8")
        val url = "$baseUrl/auth/status?orchestrator=$encOrch&profile=$encProf"
        return authRequest("GET", url, token, null, certPin)
    }

    fun saveApiKey(
        baseUrl: String,
        token: String,
        orchestrator: String,
        profile: String,
        apiKey: String,
        certPin: String = ""
    ): HostAuthResult {
        if (baseUrl.isBlank()) return HostAuthResult.Error("Set a Host Server URL first")
        val body = JSONObject()
            .put("orchestrator", orchestrator)
            .put("subscription_profile", profile)
            .put("api_key", apiKey)
        return authRequest("POST", "$baseUrl/auth/key", token, body, certPin)
    }

    private fun authRequest(
        method: String,
        urlStr: String,
        token: String,
        body: JSONObject?,
        certPin: String
    ): HostAuthResult = try {
        val conn = LanTlsTrust.openConnection(urlStr, pinnedSha256 = certPin).apply {
            requestMethod = method
            connectTimeout = 4000
            readTimeout = 8000
            setRequestProperty(API_VERSION_HEADER, API_VERSION.toString())
            if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = try {
                    JSONObject(raw).optString("error", "").trim()
                } catch (_: Exception) {
                    ""
                }
                HostAuthResult.Error(msg.ifEmpty { "Host returned HTTP $code" })
            } else {
                val json = JSONObject(raw)
                HostAuthResult.Ok(
                    HostAuthState(
                        orchestrator = json.optString("orchestrator", ""),
                        profile = json.optString("profile", "default"),
                        signedIn = json.optBoolean("signed_in", false),
                        loginRunning = json.optBoolean("login_running", false),
                        verificationUrl = json.optString("verification_url", ""),
                        userCode = json.optString("user_code", ""),
                        envVar = json.optString("env_var", "API_KEY"),
                        detail = json.optString("detail", "")
                    )
                )
            }
        } finally {
            conn.disconnect()
        }
    } catch (err: Exception) {
        HostAuthResult.Error("Host unreachable (${err.javaClass.simpleName})")
    }

    private fun request(
        method: String,
        urlStr: String,
        token: String,
        body: JSONObject?,
        certPin: String
    ): HostConfigResult {
        return try {
            val conn = LanTlsTrust.openConnection(urlStr, pinnedSha256 = certPin).apply {
                requestMethod = method
                connectTimeout = 3500
                readTimeout = 5000
                setRequestProperty(API_VERSION_HEADER, API_VERSION.toString())
                if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            try {
                if (body != null) {
                    conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
                }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val serverMsg = try {
                        JSONObject(raw).optString("error", "").trim()
                    } catch (_: Exception) {
                        ""
                    }
                    val detail = serverMsg.ifEmpty { "Host returned HTTP $code" }
                    return HostConfigResult.Error(detail)
                }
                val parsed = JSONObject(raw)
                val hostVer = parsed.optInt("api_version", API_VERSION)
                if (hostVer != API_VERSION) {
                    return HostConfigResult.Error(
                        "API version mismatch (TV app v$API_VERSION vs Host v$hostVer). " +
                            "Please update both the TV Voice app and Docker host image to the latest release."
                    )
                }
                HostConfigResult.Ok(parseState(parsed))
            } finally {
                conn.disconnect()
            }
        } catch (err: Exception) {
            HostConfigResult.Error("Host unreachable (${err.javaClass.simpleName})")
        }
    }

    private fun parseState(json: JSONObject): HostConfigState {
        val tools = ArrayList<HostToolSpec>()
        val rawTools = json.optJSONArray("tools") ?: JSONArray()
        for (i in 0 until rawTools.length()) {
            val t = rawTools.optJSONObject(i) ?: continue
            tools.add(
                HostToolSpec(
                    id = t.optString("id", ""),
                    displayName = t.optString("display_name", t.optString("id", "")),
                    subscriptionLabel = t.optString("subscription_label", ""),
                    installed = t.optBoolean("installed", false),
                    signedIn = t.optBoolean("signed_in", false),
                    apiKeyEnv = t.optString("api_key_env", "API_KEY"),
                    defaultModel = t.optString("default_model", ""),
                    models = jsonArrayToStrings(t.optJSONArray("models")),
                    efforts = jsonArrayToStrings(t.optJSONArray("efforts")),
                    profiles = jsonArrayToStrings(t.optJSONArray("profiles")).ifEmpty { listOf("default") }
                )
            )
        }
        val asrModels = ArrayList<HostAsrModelSpec>()
        val rawAsr = json.optJSONArray("asr_models") ?: JSONArray()
        for (i in 0 until rawAsr.length()) {
            val m = rawAsr.optJSONObject(i) ?: continue
            asrModels.add(
                HostAsrModelSpec(
                    id = m.optString("id", ""),
                    description = m.optString("description", ""),
                    cached = m.optBoolean("cached", false)
                )
            )
        }
        val cudaAvail = json.optBoolean("cuda_available", false)
        val parsedAccels = jsonArrayToStrings(json.optJSONArray("accelerators"))
            .ifEmpty { if (cudaAvail) listOf("cuda") else emptyList() }
        return HostConfigState(
            orchestrator = json.optString("orchestrator", "codex"),
            model = json.optString("model", ""),
            reasoningEffort = json.optString("reasoning_effort", "medium"),
            subscriptionProfile = json.optString("subscription_profile", "default"),
            asrDevice = json.optString("asr_device", ""),
            asrDevicePref = json.optString("asr_device_pref", "auto"),
            cudaAvailable = cudaAvail,
            accelerators = parsedAccels,
            asrModel = json.optString("asr_model", ""),
            asrStatus = json.optString("asr_status", "ready"),
            asrError = json.optString("asr_error", ""),
            asrModels = asrModels,
            tools = tools
        )
    }

    private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }
}
