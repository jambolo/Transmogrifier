package io.github.jambolo.transmogrifier.llm.chatcompletions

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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Request building and stream mapping for Chat Completions, kept free of networking so it can be tested. */
internal object ChatCompletionsRequests {
    /** Every model the server lists, by ID. */
    fun models(page: JsonObject): List<ModelInfo> = page["data"].list
        .mapNotNull { it.obj?.get("id").string }
        .sorted()
        .map { ModelInfo(it, it) }

    /**
     * The request body. Only fields every server accepts are sent: no effort, output limit, or usage options, which
     * some servers reject. The system prompt leads the messages and isn't stored in the history.
     */
    fun body(request: TurnRequest): JsonObject = buildJsonObject {
        put("model", request.model)
        val system = buildJsonObject {
            put("role", "system")
            put("content", request.systemPrompt)
        }
        put(
            "messages",
            JsonArray(listOf(system) + request.history.items + inputMessages(request.input))
        )
        put("tools", JsonArray(request.tools.map(::tool)))
        put("stream", true)
    }

    private fun tool(definition: ToolDefinition) = buildJsonObject {
        put("type", "function")
        putJsonObject("function") {
            put("name", definition.name)
            put("description", definition.description)
            put("parameters", definition.inputSchema)
        }
    }

    /** Input messages in wire format: tool results first, then the user's text. */
    fun inputMessages(input: TurnInput): List<JsonObject> = input.toolResults.map { result ->
        buildJsonObject {
            put("role", "tool")
            put("tool_call_id", result.callId)
            // Tool messages have no error flag.
            put("content", if (result.isError) "Error: ${result.content}" else result.content)
        }
    } + listOfNotNull(
        input.text?.let { text ->
            buildJsonObject {
                put("role", "user")
                put("content", text)
            }
        }
    )

    fun usage(usage: JsonObject): Usage {
        val prompt = (usage["prompt_tokens"] as? JsonPrimitive)?.longOrNull ?: 0L
        val details = usage["prompt_tokens_details"].obj
        val cached = (details?.get("cached_tokens") as? JsonPrimitive)?.longOrNull ?: 0L
        return Usage(
            // Cached tokens are counted inside prompt_tokens; Usage excludes them, as Claude does.
            inputTokens = (prompt - cached).coerceAtLeast(0),
            outputTokens = (usage["completion_tokens"] as? JsonPrimitive)?.longOrNull ?: 0L,
            cacheReadInputTokens = cached
        )
    }

    /** The server's explanation: `error.message`, or a bare string under `error` or `detail`. */
    private fun detail(json: JsonObject?): String? = Http.errorField(json, "message")
        ?: json?.get("error").string
        ?: json?.get("detail").string

    fun httpError(status: Int, body: String): LlmException =
        Http.statusError(status, body, detail(Http.parseObject(body)))

    /** An error sent as a chunk after a 200. `code` is an HTTP status on the services that send one. */
    fun streamError(chunk: JsonObject): LlmException {
        val code = chunk["error"].obj?.get("code") as? JsonPrimitive
        val status = code?.intOrNull ?: code?.content?.toIntOrNull()
        val detail = detail(chunk)
        val cause = IllegalStateException(detail ?: "The response failed")
        return when {
            status == 429 -> LlmException.RateLimited(cause, status, detail)
            status != null && status >= 500 ->
                LlmException.Server(cause, status, detail, overloaded = status == 503)
            else -> LlmException.Rejected(cause, status, detail)
        }
    }

    /**
     * A tool call as kept in the history. Servers parse the arguments of every replayed call, so arguments that
     * aren't a JSON object (cut off, or malformed) are stored as `{}`; the model still gets the tool's error.
     */
    fun storedCall(call: TurnEvent.ToolCall): JsonObject {
        val valid = try {
            Json.parseToJsonElement(call.inputJson) is JsonObject
        } catch (_: SerializationException) {
            false
        }
        return buildJsonObject {
            put("id", call.callId)
            put("type", "function")
            putJsonObject("function") {
                put("name", call.name)
                put("arguments", if (valid) call.inputJson else "{}")
            }
        }
    }
}

/** Maps one streamed completion to [TurnEvent]s and assembles the assistant message. */
internal class ChatCompletionsTurnMapper(private val request: TurnRequest) {
    /** One tool call, assembled from its streamed fragments. [wireId] is the ID the server sent, if any. */
    private class Call(val index: Int, var wireId: String?, val callId: String) {
        var name = ""
        val arguments = StringBuilder()
        var started = false
    }

    private val text = StringBuilder()
    private val calls = mutableListOf<Call>()
    private var finishReason: String? = null
    private var usage = Usage(0, 0)

    fun onEvent(chunk: JsonObject): List<TurnEvent> {
        chunk["error"]?.takeIf { it !is JsonNull }?.let {
            throw ChatCompletionsRequests.streamError(chunk)
        }
        chunk["usage"].obj?.let { usage = ChatCompletionsRequests.usage(it) }
        val choice = chunk["choices"].list.firstOrNull().obj
        val delta = choice?.get("delta").obj
        val events = mutableListOf<TurnEvent>()
        delta?.get("content").string?.takeIf { it.isNotEmpty() }?.let {
            text.append(it)
            events += TurnEvent.TextDelta(it)
        }
        delta?.get("tool_calls").list.forEachIndexed { position, fragment ->
            fragment.obj?.let { onToolCall(it, position, events) }
        }
        choice?.get("finish_reason").string?.let { finishReason = it }
        return events
    }

    private fun onToolCall(fragment: JsonObject, position: Int, events: MutableList<TurnEvent>) {
        val index = (fragment["index"] as? JsonPrimitive)?.intOrNull ?: position
        val id = fragment["id"].string?.takeIf { it.isNotEmpty() }
        val function = fragment["function"].obj
        // Some servers give every call index 0, so a different ID also starts a new call.
        val current = calls.indexOfLast { it.index == index }.takeIf { at ->
            at >= 0 && (id == null || calls[at].wireId == null || calls[at].wireId == id)
        }
        val call = if (current != null) {
            calls[current]
        } else {
            // Some servers send no IDs; one is made up so the result can name its call.
            val madeUp = "call_${request.history.items.size}_${calls.size}"
            Call(index, null, id ?: madeUp).also { calls += it }
        }
        if (call.wireId == null) call.wireId = id
        if (call.name.isEmpty()) call.name = function?.get("name").string.orEmpty()
        // Arguments are a JSON string, sent in pieces; some servers send the whole object instead.
        val arguments = when (val value = function?.get("arguments")) {
            is JsonObject -> value.toString()
            else -> value.string.orEmpty()
        }
        call.arguments.append(arguments)
        if (call.name.isEmpty()) return
        val partialJson = if (call.started) {
            arguments
        } else {
            call.started = true
            events += TurnEvent.ToolCallStarted(call.callId, call.name)
            call.arguments.toString()
        }
        if (partialJson.isNotEmpty()) events += TurnEvent.ToolInputDelta(call.callId, partialJson)
    }

    /** The turn's tool calls, then [TurnEvent.Completed]. */
    fun finish(): List<TurnEvent> {
        val reason = finishReason
            ?: throw LlmException.Server(IllegalStateException("The response ended early"))
        val toolCalls = calls.filter { it.name.isNotEmpty() }.map {
            TurnEvent.ToolCall(
                it.callId,
                it.name,
                it.arguments.toString().ifBlank { "{}" }
            )
        }
        val stopReason = when {
            reason == "length" -> StopReason.MAX_TOKENS
            reason == "content_filter" -> StopReason.REFUSAL
            // Some servers report "stop" for a turn that calls tools.
            toolCalls.isNotEmpty() -> StopReason.TOOL_USE
            reason == "stop" -> StopReason.END_TURN
            else -> StopReason.OTHER
        }
        val message = buildJsonObject {
            put("role", "assistant")
            if (toolCalls.isNotEmpty() && text.isEmpty()) {
                put("content", JsonNull)
            } else {
                put("content", text.toString())
            }
            if (toolCalls.isNotEmpty()) {
                put("tool_calls", JsonArray(toolCalls.map(ChatCompletionsRequests::storedCall)))
            }
        }
        val items: List<JsonElement> = request.history.items +
            ChatCompletionsRequests.inputMessages(request.input) + message
        val history = request.history.copy(items = items)
        return toolCalls + TurnEvent.Completed(stopReason, usage, history)
    }
}
