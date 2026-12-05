package io.github.jambolo.transmogrifier.llm.gemini

import io.github.jambolo.transmogrifier.llm.Effort
import io.github.jambolo.transmogrifier.llm.Http
import io.github.jambolo.transmogrifier.llm.LlmException
import io.github.jambolo.transmogrifier.llm.ModelInfo
import io.github.jambolo.transmogrifier.llm.StopReason
import io.github.jambolo.transmogrifier.llm.ToolDefinition
import io.github.jambolo.transmogrifier.llm.TurnEvent
import io.github.jambolo.transmogrifier.llm.TurnInput
import io.github.jambolo.transmogrifier.llm.TurnRequest
import io.github.jambolo.transmogrifier.llm.Usage
import io.github.jambolo.transmogrifier.llm.list
import io.github.jambolo.transmogrifier.llm.obj
import io.github.jambolo.transmogrifier.llm.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Request building and stream mapping for `generateContent`, kept free of networking so it can be tested. */
internal object GeminiRequests {
    /** The most output any Gemini model accepts a request for. */
    const val MAX_OUTPUT_TOKENS = 65_536

    // The list also holds image, speech, and embedding models, which can't build an app.
    private val otherPurposeModels = Regex("image|tts|audio|live|embedding|robotics|computer-use")

    // Thinking levels are only accepted from Gemini 3 on.
    private val majorVersion = Regex("^gemini-(\\d+)")

    /** The Gemini models that generate text, newest first. */
    fun textModels(page: JsonObject): List<ModelInfo> = page["models"].list
        .mapNotNull { it.obj }
        .filter { model ->
            model["supportedGenerationMethods"].list.any { it.string == "generateContent" }
        }
        .mapNotNull { model ->
            val id = model["name"].string?.takeIf { it.startsWith("models/") }
                ?.removePrefix("models/")
                ?: return@mapNotNull null
            if (!id.startsWith("gemini-") || otherPurposeModels.containsMatchIn(id)) {
                return@mapNotNull null
            }
            ModelInfo(id, model["displayName"].string ?: id)
        }
        .sortedByDescending { it.id }

    /** The request body. The history is replayed whole and unchanged, so thought signatures round-trip. */
    fun body(request: TurnRequest): JsonObject = buildJsonObject {
        putJsonObject("systemInstruction") {
            putJsonArray("parts") { addJsonObject { put("text", request.systemPrompt) } }
        }
        put(
            "contents",
            JsonArray(
                request.history.items + inputContents(request.history.items, request.input)
            )
        )
        putJsonArray("tools") {
            addJsonObject { put("functionDeclarations", JsonArray(request.tools.map(::tool))) }
        }
        putJsonObject("generationConfig") {
            put("maxOutputTokens", minOf(request.maxOutputTokens, MAX_OUTPUT_TOKENS))
            val major = majorVersion.find(request.model)?.groupValues?.get(1)?.toIntOrNull()
            if (major != null && major >= 3) {
                putJsonObject("thinkingConfig") {
                    put("thinkingLevel", thinkingLevel(request.effort))
                }
            }
        }
    }

    private fun thinkingLevel(effort: Effort) = when (effort) {
        Effort.LOW -> "low"
        Effort.MEDIUM -> "medium"
        // The most every model accepts.
        Effort.HIGH, Effort.XHIGH, Effort.MAX -> "high"
    }

    private fun tool(definition: ToolDefinition) = buildJsonObject {
        put("name", definition.name)
        put("description", definition.description)
        put("parametersJsonSchema", definition.inputSchema)
    }

    /**
     * The ID a function call is known by outside this package: the one Gemini gave it, or one made from its position
     * in the history when it has none.
     */
    fun callId(call: JsonObject, contentIndex: Int, partIndex: Int): String =
        call["id"].string?.takeIf { it.isNotEmpty() } ?: "call_${contentIndex}_$partIndex"

    /**
     * Input contents in wire format: function responses first, then the user's text in a content of its own. A
     * response must repeat its call's name and ID, which are looked up in the model's last turn.
     */
    fun inputContents(history: List<JsonElement>, input: TurnInput): List<JsonObject> {
        val lastModelTurn = history.indexOfLast { it.obj?.get("role").string == "model" }
        val calls = if (lastModelTurn < 0) {
            emptyList()
        } else {
            history[lastModelTurn].obj?.get("parts").list.mapIndexedNotNull { partIndex, part ->
                val call = part.obj?.get("functionCall").obj ?: return@mapIndexedNotNull null
                callId(call, lastModelTurn, partIndex) to call
            }
        }
        val responses = input.toolResults.mapNotNull { result ->
            val call = calls.find { it.first == result.callId }?.second ?: return@mapNotNull null
            buildJsonObject {
                putJsonObject("functionResponse") {
                    call["id"]?.takeIf { it !is JsonNull }?.let { put("id", it) }
                    put("name", call["name"] ?: JsonNull)
                    putJsonObject("response") {
                        put(if (result.isError) "error" else "output", result.content)
                    }
                }
            }
        }
        return listOfNotNull(
            responses.takeIf { it.isNotEmpty() }?.let { userContent(JsonArray(it)) },
            input.text?.let { text ->
                userContent(JsonArray(listOf(buildJsonObject { put("text", text) })))
            }
        )
    }

    private fun userContent(parts: JsonArray) = buildJsonObject {
        put("role", "user")
        put("parts", parts)
    }

    fun usage(metadata: JsonObject): Usage {
        fun count(name: String) = (metadata[name] as? JsonPrimitive)?.longOrNull ?: 0L
        val cached = count("cachedContentTokenCount")
        return Usage(
            // Cached tokens are counted inside promptTokenCount; Usage excludes them, as Claude does.
            inputTokens = (count("promptTokenCount") - cached).coerceAtLeast(0),
            outputTokens = count("candidatesTokenCount") + count("thoughtsTokenCount"),
            cacheReadInputTokens = cached
        )
    }

    /** Gemini answers a bad key with a 400 whose details name the reason. */
    private fun invalidKey(error: JsonObject?) =
        error?.get("details").list.any { it.obj?.get("reason").string == "API_KEY_INVALID" }

    fun httpError(status: Int, body: String): LlmException {
        val json = Http.parseObject(body)
        return Http.statusError(
            status,
            body,
            Http.errorField(json, "message"),
            invalidKey(json?.get("error").obj)
        )
    }

    /** An error sent as a chunk after a 200. */
    fun streamError(error: JsonObject): LlmException {
        val code = (error["code"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0
        val message = error["message"].string
        return Http.statusError(code, message ?: "The response failed", message, invalidKey(error))
    }

    /** A function call's arguments as JSON text. */
    fun arguments(call: JsonObject): String =
        call["args"]?.takeIf { it !is JsonNull }?.toString() ?: "{}"
}

/** Maps one streamed response to [TurnEvent]s and assembles the model's content from its parts. */
internal class GeminiTurnMapper(private val request: TurnRequest) {
    private val input = GeminiRequests.inputContents(request.history.items, request.input)
    private val parts = mutableListOf<JsonObject>()
    private var finishReason: String? = null
    private var blocked = false
    private var usage = Usage(0, 0)

    /** Where the model's content will sit in the history. */
    private val contentIndex get() = request.history.items.size + input.size

    fun onEvent(chunk: JsonObject): List<TurnEvent> {
        chunk["error"].obj?.let { throw GeminiRequests.streamError(it) }
        chunk["usageMetadata"].obj?.let { usage = GeminiRequests.usage(it) }
        // The prompt itself was refused; no candidate follows.
        if (chunk["promptFeedback"].obj?.get("blockReason").string != null) blocked = true
        val candidate = chunk["candidates"].list.firstOrNull().obj
        val events = mutableListOf<TurnEvent>()
        candidate?.get("content").obj?.get("parts").list.forEach { part ->
            part.obj?.let { onPart(it, events) }
        }
        candidate?.get("finishReason").string?.let { finishReason = it }
        return events
    }

    private fun onPart(part: JsonObject, events: MutableList<TurnEvent>) {
        part["functionCall"].obj?.let { call ->
            val callId = GeminiRequests.callId(call, contentIndex, parts.size)
            events += TurnEvent.ToolCallStarted(callId, call["name"].string.orEmpty())
            // The arguments arrive whole.
            events += TurnEvent.ToolInputDelta(callId, GeminiRequests.arguments(call))
        }
        val text = part["text"].string
        if (text == null) {
            parts += part
            return
        }
        val thought = isThought(part)
        if (!thought && text.isNotEmpty()) events += TurnEvent.TextDelta(text)
        val last = parts.lastOrNull()
        val joinable = last != null && plainText(last) && isThought(last) == thought
        when {
            !plainText(part) -> parts += part

            last != null && joinable -> {
                val joined = last["text"].string.orEmpty() + text
                parts[parts.lastIndex] = JsonObject(last + ("text" to JsonPrimitive(joined)))
            }

            text.isNotEmpty() -> parts += part
        }
    }

    /**
     * Whether a part is nothing but text, so that the next piece of the same text can be joined to it. A part with a
     * thought signature is never joined to another: the signature belongs to that part as it was sent.
     */
    private fun isThought(part: JsonObject) = part["thought"] == JsonPrimitive(true)

    private fun plainText(part: JsonObject) =
        part["text"].string != null && part.keys.all { it == "text" || it == "thought" }

    /** The turn's tool calls, then [TurnEvent.Completed]. */
    fun finish(): List<TurnEvent> {
        if (finishReason == null && !blocked) {
            throw LlmException.Server(IllegalStateException("The response ended early"))
        }
        val index = contentIndex
        val toolCalls = parts.mapIndexedNotNull { partIndex, part ->
            val call = part["functionCall"].obj ?: return@mapIndexedNotNull null
            val name = call["name"].string ?: return@mapIndexedNotNull null
            TurnEvent.ToolCall(
                GeminiRequests.callId(call, index, partIndex),
                name,
                GeminiRequests.arguments(call)
            )
        }
        val stopReason = when {
            blocked -> StopReason.REFUSAL
            finishReason == "MAX_TOKENS" -> StopReason.MAX_TOKENS
            finishReason in REFUSALS -> StopReason.REFUSAL
            // A turn that calls functions also finishes with STOP.
            toolCalls.isNotEmpty() -> StopReason.TOOL_USE
            finishReason == "STOP" -> StopReason.END_TURN
            else -> StopReason.OTHER
        }
        // A prompt refused before any output leaves the history unchanged.
        val items = if (blocked && parts.isEmpty()) {
            request.history.items
        } else {
            // A content must have parts, so a turn without output adds none.
            val model = if (parts.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    buildJsonObject {
                        put("role", "model")
                        put("parts", JsonArray(parts.toList()))
                    }
                )
            }
            request.history.items + input + model
        }
        val history = request.history.copy(items = items)
        return toolCalls + TurnEvent.Completed(stopReason, usage, history)
    }

    private companion object {
        val REFUSALS = setOf(
            "SAFETY",
            "RECITATION",
            "LANGUAGE",
            "BLOCKLIST",
            "PROHIBITED_CONTENT",
            "SPII"
        )
    }
}
