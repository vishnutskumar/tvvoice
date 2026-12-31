package local.tvvoice

import android.os.SystemClock
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

internal enum class LlmWireProtocol {
    ANTHROPIC,
    GEMINI,
    OPENAI_COMPAT
}

/** Single Source of Truth descriptor for every supported BYOK LLM provider. */
internal data class LlmProviderSpec(
    val id: String,
    val displayName: String,
    val protocol: LlmWireProtocol,
    val defaultModel: String,
    val defaultBaseUrl: String,
    val requiresApiKey: Boolean = true,
    val supportsVision: Boolean = true
)

internal object LlmProviderCatalog {
    const val DEFAULT_ID = "anthropic"

    val PROVIDERS: List<LlmProviderSpec> = listOf(
        LlmProviderSpec(
            id = "anthropic",
            displayName = "Anthropic (Claude)",
            protocol = LlmWireProtocol.ANTHROPIC,
            defaultModel = "claude-sonnet-4-5",
            defaultBaseUrl = "https://api.anthropic.com/v1/messages"
        ),
        LlmProviderSpec(
            id = "openai",
            displayName = "OpenAI",
            protocol = LlmWireProtocol.OPENAI_COMPAT,
            defaultModel = "gpt-4.1-mini",
            defaultBaseUrl = "https://api.openai.com/v1/chat/completions"
        ),
        LlmProviderSpec(
            id = "gemini",
            displayName = "Google Gemini",
            protocol = LlmWireProtocol.GEMINI,
            defaultModel = "gemini-2.5-flash",
            defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta"
        ),
        LlmProviderSpec(
            id = "openrouter",
            displayName = "OpenRouter (All Models)",
            protocol = LlmWireProtocol.OPENAI_COMPAT,
            defaultModel = "anthropic/claude-sonnet-4.5",
            defaultBaseUrl = "https://openrouter.ai/api/v1/chat/completions"
        ),
        LlmProviderSpec(
            id = "groq",
            displayName = "Groq",
            protocol = LlmWireProtocol.OPENAI_COMPAT,
            defaultModel = "meta-llama/llama-4-scout-17b-16e-instruct",
            defaultBaseUrl = "https://api.groq.com/openai/v1/chat/completions"
        ),
        LlmProviderSpec(
            id = "xai",
            displayName = "xAI (Grok)",
            protocol = LlmWireProtocol.OPENAI_COMPAT,
            defaultModel = "grok-3-mini",
            defaultBaseUrl = "https://api.x.ai/v1/chat/completions",
            supportsVision = false
        ),
        LlmProviderSpec(
            id = "deepseek",
            displayName = "DeepSeek",
            protocol = LlmWireProtocol.OPENAI_COMPAT,
            defaultModel = "deepseek-chat",
            defaultBaseUrl = "https://api.deepseek.com/v1/chat/completions",
            supportsVision = false
        ),
        LlmProviderSpec(
            id = "mistral",
            displayName = "Mistral",
            protocol = LlmWireProtocol.OPENAI_COMPAT,
            defaultModel = "mistral-small-latest",
            defaultBaseUrl = "https://api.mistral.ai/v1/chat/completions"
        ),
        LlmProviderSpec(
            id = "ollama",
            displayName = "Ollama / Custom OpenAI",
            protocol = LlmWireProtocol.OPENAI_COMPAT,
            defaultModel = "qwen2.5:7b",
            defaultBaseUrl = "https://192.168.1.10:11434/v1/chat/completions",
            requiresApiKey = false,
            supportsVision = false
        )
    )

    fun byId(id: String): LlmProviderSpec = PROVIDERS.firstOrNull { it.id == id } ?: PROVIDERS.first()

    fun create(config: VoiceBackendConfig.Standalone, apiKey: String): LlmProvider {
        val spec = byId(config.llmProviderId)
        val model = config.llmModel.ifBlank { spec.defaultModel }
        val baseUrl = config.llmEndpoint.ifBlank { spec.defaultBaseUrl }
        return when (spec.protocol) {
            LlmWireProtocol.ANTHROPIC -> AnthropicMessagesProvider(spec, apiKey, model, baseUrl)
            LlmWireProtocol.GEMINI -> GeminiGenerateContentProvider(spec, apiKey, model, baseUrl)
            LlmWireProtocol.OPENAI_COMPAT -> OpenAiCompatibleProvider(spec, apiKey, model, baseUrl)
        }
    }
}

internal data class LlmToolSpec(val name: String, val description: String, val parametersSchema: JSONObject)

internal data class LlmToolCall(val id: String, val name: String, val arguments: JSONObject)

internal data class LlmMessage(
    val role: String, // "user" | "assistant" | "tool"
    val text: String = "",
    val imageBase64Jpeg: String? = null,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null
)

internal data class LlmTurnResponse(val text: String, val toolCalls: List<LlmToolCall>)

internal data class ProviderHealthResult(val ok: Boolean, val message: String)

/** Universal DIP contract for any BYOK LLM provider (Anthropic, Gemini, OpenAI-compatible). */
internal interface LlmProvider {
    val spec: LlmProviderSpec

    @Throws(IOException::class)
    fun complete(
        staticSystemPrompt: String,
        tools: List<LlmToolSpec>,
        messages: List<LlmMessage>,
        onConnection: ((HttpURLConnection?) -> Unit)? = null
    ): LlmTurnResponse

    fun probeHealth(): ProviderHealthResult
}

internal class AnthropicMessagesProvider(
    override val spec: LlmProviderSpec,
    private val apiKey: String,
    private val model: String,
    private val endpoint: String
) : LlmProvider {
    @Throws(IOException::class)
    override fun complete(
        staticSystemPrompt: String,
        tools: List<LlmToolSpec>,
        messages: List<LlmMessage>,
        onConnection: ((HttpURLConnection?) -> Unit)?
    ): LlmTurnResponse {
        if (apiKey.isBlank()) throw IOException("Set your Anthropic API key in TV Voice Settings")

        // Static-first prompt caching: mark immutable system prompt + tool definitions as ephemeral cache blocks.
        val systemBlocks = JSONArray().put(
            JSONObject()
                .put("type", "text")
                .put("text", staticSystemPrompt)
                .put("cache_control", JSONObject().put("type", "ephemeral"))
        )
        val toolDefs = JSONArray()
        for (i in tools.indices) {
            val t = tools[i]
            val obj = JSONObject()
                .put("name", t.name)
                .put("description", t.description)
                .put("input_schema", t.parametersSchema)
            if (i == tools.lastIndex) {
                obj.put("cache_control", JSONObject().put("type", "ephemeral"))
            }
            toolDefs.put(obj)
        }

        val apiMessages = JSONArray()
        for (msg in messages) {
            when (msg.role) {
                "user" -> {
                    val content = JSONArray()
                    if (!msg.imageBase64Jpeg.isNullOrEmpty() && spec.supportsVision) {
                        content.put(
                            JSONObject()
                                .put("type", "image")
                                .put(
                                    "source",
                                    JSONObject()
                                        .put("type", "base64")
                                        .put("media_type", "image/jpeg")
                                        .put("data", msg.imageBase64Jpeg)
                                )
                        )
                    }
                    content.put(JSONObject().put("type", "text").put("text", msg.text))
                    apiMessages.put(JSONObject().put("role", "user").put("content", content))
                }

                "assistant" -> {
                    val content = JSONArray()
                    if (msg.text.isNotBlank()) {
                        content.put(JSONObject().put("type", "text").put("text", msg.text))
                    }
                    for (tc in msg.toolCalls) {
                        content.put(
                            JSONObject()
                                .put("type", "tool_use")
                                .put("id", tc.id)
                                .put("name", tc.name)
                                .put("input", tc.arguments)
                        )
                    }
                    apiMessages.put(JSONObject().put("role", "assistant").put("content", content))
                }

                "tool" -> {
                    val block = JSONObject()
                        .put("type", "tool_result")
                        .put("tool_use_id", msg.toolCallId ?: "tool_0")
                        .put("content", msg.text)
                    apiMessages.put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", JSONArray().put(block))
                    )
                }
            }
        }

        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 512)
            .put("temperature", 0.0)
            .put("system", systemBlocks)
            .put("tools", toolDefs)
            .put("messages", apiMessages)

        val resp = postJson(
            endpoint = endpoint,
            body = body,
            headers = mapOf(
                "x-api-key" to apiKey,
                "anthropic-version" to "2023-06-01"
            ),
            onConnection = onConnection
        )
        val content = resp.optJSONArray("content") ?: JSONArray()
        val textParts = ArrayList<String>()
        val calls = ArrayList<LlmToolCall>()
        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "text" -> block.optString("text", "").takeIf { it.isNotBlank() }?.let { textParts.add(it) }

                "tool_use" -> calls.add(
                    LlmToolCall(
                        id = block.optString("id", "call_$i"),
                        name = block.optString("name", ""),
                        arguments = block.optJSONObject("input") ?: JSONObject()
                    )
                )
            }
        }
        return LlmTurnResponse(textParts.joinToString("\n").trim(), calls)
    }

    override fun probeHealth(): ProviderHealthResult {
        if (apiKey.isBlank()) return ProviderHealthResult(false, "Set API key first")
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 8)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
            postJson(
                endpoint = endpoint,
                body = body,
                headers = mapOf("x-api-key" to apiKey, "anthropic-version" to "2023-06-01"),
                timeoutMs = 6000
            )
            ProviderHealthResult(true, "Connected · ${SystemClock.elapsedRealtime() - t0} ms · $model")
        } catch (err: Exception) {
            ProviderHealthResult(false, err.message ?: err.javaClass.simpleName)
        }
    }
}

internal class GeminiGenerateContentProvider(
    override val spec: LlmProviderSpec,
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String
) : LlmProvider {
    @Throws(IOException::class)
    override fun complete(
        staticSystemPrompt: String,
        tools: List<LlmToolSpec>,
        messages: List<LlmMessage>,
        onConnection: ((HttpURLConnection?) -> Unit)?
    ): LlmTurnResponse {
        if (apiKey.isBlank()) throw IOException("Set your Gemini API key in TV Voice Settings")

        val decls = JSONArray()
        for (t in tools) {
            decls.put(
                JSONObject()
                    .put("name", t.name)
                    .put("description", t.description)
                    .put("parameters", t.parametersSchema)
            )
        }
        val contents = JSONArray()
        for (msg in messages) {
            when (msg.role) {
                "user" -> {
                    val parts = JSONArray()
                    if (!msg.imageBase64Jpeg.isNullOrEmpty() && spec.supportsVision) {
                        parts.put(
                            JSONObject().put(
                                "inline_data",
                                JSONObject()
                                    .put("mime_type", "image/jpeg")
                                    .put("data", msg.imageBase64Jpeg)
                            )
                        )
                    }
                    parts.put(JSONObject().put("text", msg.text))
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }

                "assistant" -> {
                    val parts = JSONArray()
                    if (msg.text.isNotBlank()) parts.put(JSONObject().put("text", msg.text))
                    for (tc in msg.toolCalls) {
                        parts.put(
                            JSONObject().put(
                                "functionCall",
                                JSONObject().put("name", tc.name).put("args", tc.arguments)
                            )
                        )
                    }
                    contents.put(JSONObject().put("role", "model").put("parts", parts))
                }

                "tool" -> {
                    val respObj = try {
                        JSONObject(msg.text)
                    } catch (_: Exception) {
                        JSONObject().put("result", msg.text)
                    }
                    val parts = JSONArray().put(
                        JSONObject().put(
                            "functionResponse",
                            JSONObject()
                                .put("name", msg.toolName ?: "tool")
                                .put("response", respObj)
                        )
                    )
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }
            }
        }

        val body = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", staticSystemPrompt)))
            )
            .put("tools", JSONArray().put(JSONObject().put("function_declarations", decls)))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("temperature", 0.0).put("maxOutputTokens", 512))

        val url = "${baseUrl.trimEnd('/')}/models/$model:generateContent?key=$apiKey"
        val resp = postJson(endpoint = url, body = body, headers = emptyMap(), onConnection = onConnection)
        val parts = resp.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: JSONArray()
        val texts = ArrayList<String>()
        val calls = ArrayList<LlmToolCall>()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            p.optString("text", "").takeIf { it.isNotBlank() }?.let { texts.add(it) }
            p.optJSONObject("functionCall")?.let { fc ->
                calls.add(
                    LlmToolCall(
                        id = "gemini_call_$i",
                        name = fc.optString("name", ""),
                        arguments = fc.optJSONObject("args") ?: JSONObject()
                    )
                )
            }
        }
        return LlmTurnResponse(texts.joinToString("\n").trim(), calls)
    }

    override fun probeHealth(): ProviderHealthResult {
        if (apiKey.isBlank()) return ProviderHealthResult(false, "Set API key first")
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val url = "${baseUrl.trimEnd('/')}/models/$model?key=$apiKey"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
            }
            try {
                val code = conn.responseCode
                if (code in 200..299) {
                    ProviderHealthResult(true, "Connected · ${SystemClock.elapsedRealtime() - t0} ms · $model")
                } else {
                    ProviderHealthResult(false, "Provider returned HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        } catch (err: Exception) {
            ProviderHealthResult(false, err.message ?: err.javaClass.simpleName)
        }
    }
}

/**
 * Single adapter covering OpenAI, OpenRouter, Groq, xAI, DeepSeek, Mistral, Ollama, vLLM, and LM Studio.
 */
internal class OpenAiCompatibleProvider(
    override val spec: LlmProviderSpec,
    private val apiKey: String,
    private val model: String,
    private val endpoint: String
) : LlmProvider {
    @Throws(IOException::class)
    override fun complete(
        staticSystemPrompt: String,
        tools: List<LlmToolSpec>,
        messages: List<LlmMessage>,
        onConnection: ((HttpURLConnection?) -> Unit)?
    ): LlmTurnResponse {
        if (spec.requiresApiKey && apiKey.isBlank()) {
            throw IOException("Set your ${spec.displayName} API key in TV Voice Settings")
        }

        val apiMessages = JSONArray().put(
            JSONObject().put("role", "system").put("content", staticSystemPrompt)
        )
        for (msg in messages) {
            when (msg.role) {
                "user" -> {
                    if (!msg.imageBase64Jpeg.isNullOrEmpty() && spec.supportsVision) {
                        val content = JSONArray()
                            .put(JSONObject().put("type", "text").put("text", msg.text))
                            .put(
                                JSONObject()
                                    .put("type", "image_url")
                                    .put(
                                        "image_url",
                                        JSONObject().put("url", "data:image/jpeg;base64,${msg.imageBase64Jpeg}")
                                    )
                            )
                        apiMessages.put(JSONObject().put("role", "user").put("content", content))
                    } else {
                        apiMessages.put(JSONObject().put("role", "user").put("content", msg.text))
                    }
                }

                "assistant" -> {
                    val obj = JSONObject().put("role", "assistant")
                    obj.put("content", if (msg.text.isNotBlank()) msg.text else JSONObject.NULL)
                    if (msg.toolCalls.isNotEmpty()) {
                        val tcs = JSONArray()
                        for (tc in msg.toolCalls) {
                            tcs.put(
                                JSONObject()
                                    .put("id", tc.id)
                                    .put("type", "function")
                                    .put(
                                        "function",
                                        JSONObject()
                                            .put("name", tc.name)
                                            .put("arguments", tc.arguments.toString())
                                    )
                            )
                        }
                        obj.put("tool_calls", tcs)
                    }
                    apiMessages.put(obj)
                }

                "tool" -> {
                    apiMessages.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", msg.toolCallId ?: "call_0")
                            .put("content", msg.text)
                    )
                }
            }
        }

        val toolDefs = JSONArray()
        for (t in tools) {
            toolDefs.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("parameters", t.parametersSchema)
                    )
            )
        }

        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.0)
            .put("max_tokens", 512)
            .put("messages", apiMessages)
            .put("tools", toolDefs)
            .put("tool_choice", "auto")

        val headers = HashMap<String, String>()
        if (apiKey.isNotBlank()) headers["Authorization"] = "Bearer $apiKey"
        if (spec.id == "openrouter") {
            headers["HTTP-Referer"] = "https://github.com/tvvoice"
            headers["X-Title"] = "TV Voice"
        }
        val resp = postJson(endpoint = endpoint, body = body, headers = headers, onConnection = onConnection)
        val msgObj = resp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: return LlmTurnResponse("", emptyList())
        val text = msgObj.optString("content", "").takeUnless { it == "null" }.orEmpty().trim()
        val calls = ArrayList<LlmToolCall>()
        val rawCalls = msgObj.optJSONArray("tool_calls")
        if (rawCalls != null) {
            for (i in 0 until rawCalls.length()) {
                val item = rawCalls.optJSONObject(i) ?: continue
                val fn = item.optJSONObject("function") ?: continue
                val argStr = fn.optString("arguments", "{}")
                val args = try {
                    JSONObject(argStr)
                } catch (_: Exception) {
                    JSONObject()
                }
                calls.add(
                    LlmToolCall(
                        id = item.optString("id", "call_$i"),
                        name = fn.optString("name", ""),
                        arguments = args
                    )
                )
            }
        }
        return LlmTurnResponse(text, calls)
    }

    override fun probeHealth(): ProviderHealthResult {
        if (spec.requiresApiKey && apiKey.isBlank()) {
            return ProviderHealthResult(false, "Set API key first")
        }
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val headers = HashMap<String, String>()
            if (apiKey.isNotBlank()) headers["Authorization"] = "Bearer $apiKey"
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 8)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
            postJson(endpoint = endpoint, body = body, headers = headers, timeoutMs = 7000)
            ProviderHealthResult(true, "Connected · ${SystemClock.elapsedRealtime() - t0} ms · $model")
        } catch (err: Exception) {
            ProviderHealthResult(false, err.message ?: err.javaClass.simpleName)
        }
    }
}

@Throws(IOException::class)
private fun postJson(
    endpoint: String,
    body: JSONObject,
    headers: Map<String, String>,
    timeoutMs: Int = 22000,
    onConnection: ((HttpURLConnection?) -> Unit)? = null
): JSONObject {
    val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
    val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        connectTimeout = minOf(timeoutMs, 8000)
        readTimeout = timeoutMs
        setRequestProperty("Content-Type", "application/json")
        for ((k, v) in headers) setRequestProperty(k, v)
    }
    onConnection?.invoke(conn)
    try {
        conn.outputStream.use { it.write(bytes) }
        val code = conn.responseCode
        val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            val detail = try {
                JSONObject(raw).optJSONObject("error")?.optString("message", "").orEmpty()
            } catch (_: Exception) {
                ""
            }
            val suffix = if (detail.isNotBlank()) ": ${detail.take(80)}" else ""
            throw IOException("HTTP $code$suffix")
        }
        return JSONObject(raw)
    } finally {
        onConnection?.invoke(null)
        conn.disconnect()
    }
}
