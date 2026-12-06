package io.github.jambolo.transmogrifier.llm

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The supported wire formats. A project records the one its conversation is stored in; which service speaks it, and
 * where, is a `Connection` in the user's settings. Adding one takes a constant here, an [LlmProvider] adapter in its
 * own `llm` subpackage, its arm in `AppContainer.adapter`, and labels in `ui/Labels.kt`; the compiler flags any that
 * are missing.
 *
 * [defaultModel] is the model for new apps when the user hasn't chosen one; empty where only the user can know it.
 * A provider that [usesEndpoint] is reached at an address the user saves: it needs no API key, and the user can save
 * any number of connections to it. A provider that isn't [enabled] keeps its adapter code but isn't offered in the
 * app or used for generation.
 */
@Serializable
enum class ProviderId(
    val defaultModel: String,
    val usesEndpoint: Boolean = false,
    val enabled: Boolean = true
) {
    ANTHROPIC("claude-opus-5-5"),
    OPENAI("gpt-6.1-sol"),
    GEMINI("gemini-4-carbon"),

    /** Any server that speaks the Chat Completions format, hosted or local, at an address the user saves. */
    OPENAI_COMPATIBLE("", usesEndpoint = true)
}

data class ModelInfo(val id: String, val displayName: String)

@Serializable
enum class Effort { LOW, MEDIUM, HIGH, XHIGH, MAX }

/** Provider-neutral tool definition; each provider maps it to its own wire format. */
data class ToolDefinition(val name: String, val description: String, val inputSchema: JsonObject)

/**
 * Conversation history in the provider's own wire format. Opaque outside the provider and only ever appended to:
 * Claude requires thinking blocks to round-trip unchanged.
 */
@Serializable
data class ProviderHistory(val provider: ProviderId, val items: List<JsonElement> = emptyList())

/**
 * The next user turn: results for every tool call of the previous assistant turn (which must come first), then
 * optional text. [resume] adds nothing: it continues a turn the provider paused ([StopReason.PAUSED]).
 */
@Serializable
data class TurnInput(
    val toolResults: List<ToolResult> = emptyList(),
    val text: String? = null,
    val resume: Boolean = false
) {
    init {
        require(toolResults.isNotEmpty() || text != null || resume) { "Empty turn input" }
    }
}

@Serializable
data class ToolResult(val callId: String, val content: String, val isError: Boolean)

data class TurnRequest(
    val model: String,
    val effort: Effort,
    val maxOutputTokens: Int,
    val systemPrompt: String,
    val tools: List<ToolDefinition>,
    val history: ProviderHistory,
    val input: TurnInput
)

/** [PAUSED]: a long server-side tool loop (web search) stopped early; resend the history to continue it. */
enum class StopReason { END_TURN, TOOL_USE, MAX_TOKENS, REFUSAL, PAUSED, OTHER }

data class Usage(
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadInputTokens: Long = 0,
    val cacheCreationInputTokens: Long = 0
)

sealed interface TurnEvent {
    data class TextDelta(val text: String) : TurnEvent

    /** A tool call began streaming; its input follows as [ToolInputDelta]s. */
    data class ToolCallStarted(val callId: String, val name: String) : TurnEvent

    data class ToolInputDelta(val callId: String, val partialJson: String) : TurnEvent

    /** A complete tool call. Emitted after the turn's output has finished streaming, before [Completed]. */
    data class ToolCall(val callId: String, val name: String, val inputJson: String) : TurnEvent

    /** [history] is the request history with this turn's input and the model's output appended. */
    data class Completed(
        val stopReason: StopReason,
        val usage: Usage,
        val history: ProviderHistory
    ) : TurnEvent
}

/**
 * Provider failures in a provider-neutral form, so the engine can decide whether to retry and the UI can explain them.
 * [statusCode] is the HTTP status when the service answered; [detail] is the service's own explanation, which
 * becomes the message when present.
 */
sealed class LlmException(
    message: String,
    cause: Throwable?,
    val statusCode: Int? = null,
    val detail: String? = null
) : Exception(detail ?: message, cause) {
    class MissingKey : LlmException("No API key saved", null)

    /** The service didn't recognize the key (401). */
    class InvalidKey(cause: Throwable, statusCode: Int? = null, detail: String? = null) :
        LlmException(cause.message ?: "Invalid API key", cause, statusCode, detail)

    /** The key is valid but isn't allowed to make this request (403). */
    class PermissionDenied(cause: Throwable, statusCode: Int? = null, detail: String? = null) :
        LlmException(cause.message ?: "Permission denied", cause, statusCode, detail)

    class RateLimited(cause: Throwable, statusCode: Int? = null, detail: String? = null) :
        LlmException(cause.message ?: "Rate limited", cause, statusCode, detail)

    /** [overloaded] when the service is too busy to answer rather than failing. */
    class Server(
        cause: Throwable,
        statusCode: Int? = null,
        detail: String? = null,
        val overloaded: Boolean = false
    ) : LlmException(cause.message ?: "Server error", cause, statusCode, detail)

    class Network(cause: Throwable) : LlmException(cause.message ?: "Network error", cause) {
        val failure: NetworkFailure = generateSequence(cause) { it.cause }
            .firstNotNullOfOrNull(::networkFailure) ?: NetworkFailure.OTHER
    }

    /** The request itself was rejected (400, 404, ...); retrying unchanged will not help. */
    class Rejected(cause: Throwable, statusCode: Int? = null, detail: String? = null) :
        LlmException(cause.message ?: "Request rejected", cause, statusCode, detail)

    val retryable: Boolean get() = this is RateLimited || this is Server || this is Network
}

enum class NetworkFailure { HOST_NOT_FOUND, TIMED_OUT, CONNECTION_REFUSED, INSECURE, OTHER }

private fun networkFailure(e: Throwable): NetworkFailure? = when (e) {
    is UnknownHostException -> NetworkFailure.HOST_NOT_FOUND
    is InterruptedIOException -> NetworkFailure.TIMED_OUT
    is ConnectException, is NoRouteToHostException -> NetworkFailure.CONNECTION_REFUSED
    is SSLException -> NetworkFailure.INSECURE
    else -> null
}

interface LlmProvider {
    val id: ProviderId

    /** @throws LlmException */
    suspend fun listModels(): List<ModelInfo>

    /** Streams one turn. Fails with [LlmException]; no history is produced for a failed turn. */
    fun runTurn(request: TurnRequest): Flow<TurnEvent>
}
