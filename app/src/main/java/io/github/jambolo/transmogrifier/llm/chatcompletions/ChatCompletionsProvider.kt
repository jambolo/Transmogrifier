package io.github.jambolo.transmogrifier.llm.chatcompletions

import io.github.jambolo.transmogrifier.llm.Http
import io.github.jambolo.transmogrifier.llm.Http.fetch
import io.github.jambolo.transmogrifier.llm.Http.streamEvents
import io.github.jambolo.transmogrifier.llm.LlmException
import io.github.jambolo.transmogrifier.llm.LlmProvider
import io.github.jambolo.transmogrifier.llm.ModelInfo
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.llm.TurnEvent
import io.github.jambolo.transmogrifier.llm.TurnRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Any server that speaks the streaming Chat Completions format: hosted OpenAI-compatible services and local model
 * servers. [endpoint] is the base address the user saved, which `/models` and `/chat/completions` are appended to;
 * the API key is optional and sent as a bearer token when one is saved.
 */
class ChatCompletionsProvider(
    private val endpoint: String?,
    private val apiKey: suspend () -> String?,
    private val client: OkHttpClient = Http.client
) : LlmProvider {
    override val id = ProviderId.OPENAI_COMPATIBLE

    override suspend fun listModels(): List<ModelInfo> {
        val (status, body) = client.fetch(authorized(Request.Builder().url(url("models"))).build())
        if (status !in 200..299) throw ChatCompletionsRequests.httpError(status, body)
        return ChatCompletionsRequests.models(Http.parseObject(body) ?: JsonObject(emptyMap()))
    }

    override fun runTurn(request: TurnRequest): Flow<TurnEvent> = flow {
        if (request.model.isBlank()) {
            throw LlmException.Rejected(IllegalStateException("No model chosen"))
        }
        val http = authorized(Request.Builder().url(url("chat/completions")))
            .post(Http.jsonBody(ChatCompletionsRequests.body(request)))
            .build()
        val mapper = ChatCompletionsTurnMapper(request)
        client.streamEvents(http, ChatCompletionsRequests::httpError) { chunk ->
            mapper.onEvent(chunk).forEach { emit(it) }
        }
        mapper.finish().forEach { emit(it) }
    }.flowOn(Dispatchers.IO)

    private fun url(path: String): HttpUrl {
        val base = endpoint
            ?: throw LlmException.Rejected(IllegalStateException("No server address saved"))
        return "${base.trimEnd('/')}/$path".toHttpUrlOrNull()
            ?: throw LlmException.Rejected(
                IllegalStateException("The server address isn't a web address")
            )
    }

    /** Adds the key when one is saved; servers that need none ignore its absence. */
    private suspend fun authorized(builder: Request.Builder): Request.Builder {
        apiKey()?.let { builder.header("Authorization", "Bearer $it") }
        return builder
    }
}
