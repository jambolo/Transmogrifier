package io.github.jambolo.transmogrifier.llm.gemini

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
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** Google Gemini through the streaming `generateContent` API, called directly over HTTP. */
class GeminiProvider(
    private val apiKey: suspend () -> String?,
    private val client: OkHttpClient = Http.client,
    private val baseUrl: String = BASE_URL
) : LlmProvider {
    override val id = ProviderId.GEMINI

    override suspend fun listModels(): List<ModelInfo> {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("models")
            .addQueryParameter("pageSize", "1000")
            .build()
        val (status, body) = client.fetch(
            Request.Builder().url(url).header(KEY_HEADER, key()).build()
        )
        if (status !in 200..299) throw GeminiRequests.httpError(status, body)
        return GeminiRequests.textModels(Http.parseObject(body) ?: JsonObject(emptyMap()))
    }

    override fun runTurn(request: TurnRequest): Flow<TurnEvent> = flow {
        val url = baseUrl.toHttpUrl().newBuilder()
            .addPathSegment("models")
            .addPathSegment("${request.model}:streamGenerateContent")
            .addQueryParameter("alt", "sse")
            .build()
        val http = Request.Builder()
            .url(url)
            .header(KEY_HEADER, key())
            .post(Http.jsonBody(GeminiRequests.body(request)))
            .build()
        val mapper = GeminiTurnMapper(request)
        client.streamEvents(http, GeminiRequests::httpError) { chunk ->
            mapper.onEvent(chunk).forEach { emit(it) }
        }
        mapper.finish().forEach { emit(it) }
    }.flowOn(Dispatchers.IO)

    private suspend fun key(): String = apiKey() ?: throw LlmException.MissingKey()

    private companion object {
        const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val KEY_HEADER = "x-goog-api-key"
    }
}
