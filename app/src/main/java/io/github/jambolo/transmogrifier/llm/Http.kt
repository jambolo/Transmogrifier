package io.github.jambolo.transmogrifier.llm

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * HTTP plumbing for the adapters that call their service directly rather than through an SDK: the client,
 * server-sent events, JSON helpers, and error mapping.
 */
internal object Http {
    /** Retries happen in the engine, where they can be shown to the user, so the client makes one attempt. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(600, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val jsonType = "application/json".toMediaType()

    fun jsonBody(body: JsonObject): RequestBody = body.toString().toRequestBody(jsonType)

    /** [text] as a JSON object, or null when it is something else. */
    fun parseObject(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

    /** A string field of the error object in an error body: `error.<name>`, or `<name>` at the top level. */
    fun errorField(body: JsonObject?, name: String): String? {
        val error = body?.get("error") as? JsonObject ?: body
        return error?.get(name).string
    }

    /** The exception for a non-success [status]; [invalidKey] when the body says the key is bad whatever the status. */
    fun statusError(
        status: Int,
        body: String,
        detail: String?,
        invalidKey: Boolean = false
    ): LlmException {
        val cause = IllegalStateException("$status: ${body.take(300)}")
        return when {
            invalidKey || status == 401 -> LlmException.InvalidKey(cause, status, detail)
            status == 403 -> LlmException.PermissionDenied(cause, status, detail)
            status == 429 -> LlmException.RateLimited(cause, status, detail)
            status >= 500 -> LlmException.Server(cause, status, detail, overloaded = status == 503)
            else -> LlmException.Rejected(cause, status, detail)
        }
    }

    /** Sends a request whose answer isn't streamed, returning its status and body. */
    suspend fun OkHttpClient.fetch(request: Request): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            try {
                newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
            } catch (e: IOException) {
                throw LlmException.Network(e)
            }
        }

    /**
     * Sends [request] and passes the JSON payload of each server-sent event to [onEvent]; payloads that aren't JSON
     * objects, such as `[DONE]`, are skipped. A non-success status fails with [httpError] of the status and body.
     * Cancellation cancels the call, which is how Stop interrupts a turn in progress. Call from an IO context.
     */
    suspend fun OkHttpClient.streamEvents(
        request: Request,
        httpError: (Int, String) -> LlmException,
        onEvent: suspend (JsonObject) -> Unit
    ) {
        val call = newCall(request)
        try {
            coroutineScope {
                // Reading the body blocks, so cancelling the call is how a cancelled collector stops it.
                val closer = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        call.cancel()
                    }
                }
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) {
                            throw httpError(response.code, response.body?.string().orEmpty())
                        }
                        val source = response.body?.source() ?: return@use
                        val parser = SseParser()
                        while (true) {
                            ensureActive()
                            val line = source.readUtf8Line()
                            val data = if (line == null) parser.finish() else parser.line(line)
                            data?.let(::parseObject)?.let { onEvent(it) }
                            if (line == null) break
                        }
                    }
                } finally {
                    closer.cancel()
                }
            }
        } catch (e: IOException) {
            // Cancelling the call surfaces as an I/O error; report it as the cancellation it is.
            currentCoroutineContext().ensureActive()
            throw LlmException.Network(e)
        }
    }
}

/** Assembles server-sent events from lines; only the data of each event is kept. */
internal class SseParser {
    private val data = mutableListOf<String>()

    /** Takes one line without its line break, and returns the event's data when [line] ends an event. */
    fun line(line: String): String? {
        if (line.isEmpty()) return finish()
        // Other fields (event, id, retry) and comments say nothing these adapters need.
        if (line.startsWith("data:")) data += line.removePrefix("data:").removePrefix(" ")
        return null
    }

    /** The data of an event the stream ended without closing, if any. */
    fun finish(): String? {
        if (data.isEmpty()) return null
        return data.joinToString("\n").also { data.clear() }
    }
}

/** The string value of a JSON element, or null when it isn't a string. */
internal val JsonElement?.string: String?
    get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal val JsonElement?.obj: JsonObject? get() = this as? JsonObject

/** The elements of a JSON array, or none when it isn't an array. */
internal val JsonElement?.list: List<JsonElement> get() = (this as? JsonArray).orEmpty()
