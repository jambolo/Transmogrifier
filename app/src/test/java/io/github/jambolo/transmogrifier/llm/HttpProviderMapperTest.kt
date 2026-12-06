package io.github.jambolo.transmogrifier.llm

import io.github.jambolo.transmogrifier.agent.AgentPrompt
import io.github.jambolo.transmogrifier.llm.chatcompletions.ChatCompletionsRequests
import io.github.jambolo.transmogrifier.llm.chatcompletions.ChatCompletionsTurnMapper
import io.github.jambolo.transmogrifier.llm.gemini.GeminiRequests
import io.github.jambolo.transmogrifier.llm.gemini.GeminiTurnMapper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The adapters that call their service over HTTP, mapped from recorded-format SSE streams. */
class HttpProviderMapperTest {
    private fun sse(name: String): List<JsonObject> {
        val parser = SseParser()
        val text = javaClass.classLoader!!.getResource("fixtures/$name")!!.readText()
        val events = text.lines().mapNotNull(parser::line) + listOfNotNull(parser.finish())
        return events.mapNotNull(Http::parseObject)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun request(
        provider: ProviderId,
        history: List<JsonElement> = emptyList(),
        model: String = provider.defaultModel
    ) = TurnRequest(
        model = model,
        effort = Effort.HIGH,
        maxOutputTokens = 64_000,
        systemPrompt = AgentPrompt.SYSTEM,
        tools = AgentPrompt.TOOLS,
        history = ProviderHistory(provider, history),
        input = TurnInput(text = "A greeting page")
    )

    private val callInput = """{"path":"index.html","content":"<h1>Hi</h1>"}"""

    private fun expectedCall(id: String) = TurnEvent.ToolCall(id, "write_file", callInput)

    private fun failure(block: () -> Unit): LlmException {
        try {
            block()
        } catch (e: LlmException) {
            return e
        }
        fail("Expected an LlmException")
        throw AssertionError()
    }

    private val system = JsonPrimitive(AgentPrompt.SYSTEM).toString()

    @Test
    fun sseEventsAreAssembledFromLines() {
        val parser = SseParser()
        val lines = listOf(
            "event: a",
            "data: {\"x\":1}",
            "",
            ": comment",
            "data: one",
            "data:two",
            "",
            "data: end"
        )
        assertEquals(listOf("{\"x\":1}", "one\ntwo"), lines.mapNotNull(parser::line))
        // A stream that ends without a blank line still delivers its last event.
        assertEquals("end", parser.finish())
        assertNull(parser.finish())
    }

    @Test
    fun geminiRequestMatchesTheWireFormat() {
        val request = request(ProviderId.GEMINI)
            .copy(effort = Effort.MAX, maxOutputTokens = 128_000)
        val body = GeminiRequests.body(request)
        assertEquals(json("""{"parts":[{"text":$system}]}"""), body["systemInstruction"])
        assertEquals(
            Json.parseToJsonElement("""[{"role":"user","parts":[{"text":"A greeting page"}]}]"""),
            body["contents"]
        )
        val declarations = body.getValue("tools").jsonArray[0].jsonObject
            .getValue("functionDeclarations").jsonArray
        assertEquals(AgentPrompt.TOOLS.size, declarations.size)
        val first = declarations[0].jsonObject
        assertEquals("list_files", first.getValue("name").jsonPrimitive.content)
        assertEquals(AgentPrompt.TOOLS[0].inputSchema, first["parametersJsonSchema"])
        assertEquals(
            json("""{"maxOutputTokens":65536,"thinkingConfig":{"thinkingLevel":"high"}}"""),
            body["generationConfig"]
        )

        // Models before Gemini 3 reject thinking levels.
        val older = request.copy(model = "gemini-2.5-pro", maxOutputTokens = 8_000)
        assertEquals(
            json("""{"maxOutputTokens":8000}"""),
            GeminiRequests.body(older)["generationConfig"]
        )
    }

    @Test
    fun geminiToolTurn() {
        val request = request(ProviderId.GEMINI)
        val mapper = GeminiTurnMapper(request)
        val events = sse("gemini-tool-turn.sse").flatMap(mapper::onEvent) + mapper.finish()
        // The call has no ID of its own, so it is named by its place in the history.
        assertEquals(
            listOf(
                TurnEvent.TextDelta("I'll create"),
                TurnEvent.TextDelta(" the page."),
                TurnEvent.ToolCallStarted("call_1_1", "write_file"),
                TurnEvent.ToolInputDelta("call_1_1", callInput),
                expectedCall("call_1_1")
            ),
            events.dropLast(1)
        )
        val completed = events.last() as TurnEvent.Completed
        assertEquals(StopReason.TOOL_USE, completed.stopReason)
        assertEquals(Usage(100, 42, 800, 0), completed.usage)
        // Streamed text is joined; the part with a thought signature is kept exactly as sent.
        val model = json(
            """{"role":"model","parts":[{"text":"I'll create the page."},
            {"functionCall":{"name":"write_file","args":$callInput},"thoughtSignature":"sig-call"}]}"""
        )
        assertEquals(
            listOf(json("""{"role":"user","parts":[{"text":"A greeting page"}]}"""), model),
            completed.history.items
        )

        // The result repeats the call's name, in a content of its own ahead of any text.
        val input = TurnInput(listOf(ToolResult("call_1_1", "Wrote index.html", false)), "Thanks")
        val response = json(
            """{"role":"user","parts":[{"functionResponse":{"name":"write_file",
            "response":{"output":"Wrote index.html"}}}]}"""
        )
        assertEquals(
            listOf(response, json("""{"role":"user","parts":[{"text":"Thanks"}]}""")),
            GeminiRequests.inputContents(completed.history.items, input)
        )
    }

    @Test
    fun geminiResultsRepeatTheIdsOfTheirCalls() {
        val history = listOf(
            json("""{"role":"model","parts":[{"functionCall":{"name":"read_file","args":{}}}]}"""),
            json("""{"role":"user","parts":[{"text":"more"}]}"""),
            json(
                """{"role":"model","parts":[{"text":"Two reads."},
                {"functionCall":{"id":"fc-a","name":"read_file","args":{"path":"a.js"}}},
                {"functionCall":{"id":"fc-b","name":"list_files","args":{}}}]}"""
            )
        )
        // A result for a call that isn't in the model's last turn has nothing to answer.
        val input = TurnInput(
            listOf(
                ToolResult("fc-a", "text", false),
                ToolResult("fc-b", "text", true),
                ToolResult("call_0_0", "text", false)
            )
        )
        val expected = json(
            """{"role":"user","parts":[
            {"functionResponse":{"id":"fc-a","name":"read_file","response":{"output":"text"}}},
            {"functionResponse":{"id":"fc-b","name":"list_files","response":{"error":"text"}}}]}"""
        )
        assertEquals(listOf(expected), GeminiRequests.inputContents(history, input))
    }

    @Test
    fun geminiKeepsSignedPartsApart() {
        val mapper = GeminiTurnMapper(request(ProviderId.GEMINI))
        val events = listOf(
            """[{"text":"Considering","thought":true}]""",
            """[{"text":" it.","thought":true},{"text":"Done"}]""",
            """[{"text":".","thoughtSignature":"sig"}]""",
            """[{"text":" Bye"}]"""
        ).flatMap { parts ->
            mapper.onEvent(json("""{"candidates":[{"content":{"role":"model","parts":$parts}}]}"""))
        }
        mapper.onEvent(json("""{"candidates":[{"finishReason":"STOP"}]}"""))
        // Thought summaries aren't shown.
        assertEquals(listOf("Done", ".", " Bye").map { TurnEvent.TextDelta(it) }, events)
        val completed = mapper.finish().single() as TurnEvent.Completed
        assertEquals(StopReason.END_TURN, completed.stopReason)
        val parts = Json.parseToJsonElement(
            """[{"text":"Considering it.","thought":true},{"text":"Done"},
            {"text":".","thoughtSignature":"sig"},{"text":" Bye"}]"""
        )
        assertEquals(parts, completed.history.items[1].jsonObject["parts"])
    }

    @Test
    fun geminiStopReasons() {
        fun finish(chunk: String?): TurnEvent.Completed {
            val mapper = GeminiTurnMapper(request(ProviderId.GEMINI))
            chunk?.let { mapper.onEvent(json(it)) }
            return mapper.finish().last() as TurnEvent.Completed
        }
        val call = """{"functionCall":{"name":"list_files","args":{}}}"""
        val truncated =
            finish("""{"candidates":[{"content":{"parts":[$call]},"finishReason":"MAX_TOKENS"}]}""")
        assertEquals(StopReason.MAX_TOKENS, truncated.stopReason)
        // A turn without output adds no empty content.
        val refused = finish("""{"candidates":[{"finishReason":"SAFETY"}]}""")
        assertEquals(StopReason.REFUSAL, refused.stopReason)
        assertEquals(1, refused.history.items.size)
        // A refused prompt leaves the history unchanged.
        val blocked = finish("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        assertEquals(StopReason.REFUSAL, blocked.stopReason)
        assertTrue(blocked.history.items.isEmpty())
        val malformed = finish("""{"candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL"}]}""")
        assertEquals(StopReason.OTHER, malformed.stopReason)
        assertTrue(failure { finish(null) }.retryable)
    }

    @Test
    fun geminiStreamErrorsAreClassified() {
        fun error(error: String) = failure {
            GeminiTurnMapper(request(ProviderId.GEMINI)).onEvent(json("""{"error":$error}"""))
        }
        val busy = error("""{"code":503,"message":"The model is overloaded."}""")
        assertTrue(busy is LlmException.Server && busy.overloaded)
        assertEquals("The model is overloaded.", busy.message)
        assertTrue(error("""{"code":429,"message":"Quota"}""") is LlmException.RateLimited)
        // A bad key is a 400 whose details name the reason.
        val details = """"details":[{"reason":"API_KEY_INVALID"}]"""
        val badKey = error("""{"code":400,"message":"Bad key",$details}""")
        assertTrue(badKey is LlmException.InvalidKey)
        assertTrue(error("""{"code":400,"message":"Bad request"}""") is LlmException.Rejected)
        val bad = GeminiRequests.httpError(400, """{"error":{"message":"Bad key",$details}}""")
        assertTrue(bad is LlmException.InvalidKey)
    }

    @Test
    fun geminiListsOnlyTextModels() {
        fun model(name: String, vararg methods: String): String {
            val list = methods.joinToString(",") { "\"$it\"" }
            return """{"name":"$name","displayName":"${name.uppercase()}",
                "supportedGenerationMethods":[$list]}"""
        }
        val models = listOf(
            model("models/gemini-3.8-flash", "generateContent", "countTokens"),
            model("models/gemini-4-carbon", "generateContent"),
            model("models/gemini-4-neon-image", "generateContent"),
            model("models/gemini-3.8-live", "bidiGenerateContent"),
            model("models/gemini-embedding-2", "embedContent"),
            model("models/gemma-4-27b-it", "generateContent")
        )
        val text = GeminiRequests.textModels(json("""{"models":[${models.joinToString(",")}]}"""))
        assertEquals(listOf("gemini-4-carbon", "gemini-3.8-flash"), text.map { it.id })
        assertEquals("MODELS/GEMINI-4-CARBON", text[0].displayName)
    }

    @Test
    fun chatCompletionsRequestMatchesTheWireFormat() {
        val request = request(
            ProviderId.OPENAI_COMPATIBLE,
            listOf(json("""{"role":"user","content":"Earlier"}""")),
            model = "qwen3-coder"
        )
        val body = ChatCompletionsRequests.body(request)
        // Only what every server accepts is sent.
        assertEquals(listOf("model", "messages", "tools", "stream"), body.keys.toList())
        assertEquals("qwen3-coder", body.getValue("model").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), body["stream"])
        val messages = Json.parseToJsonElement(
            """[{"role":"system","content":$system},{"role":"user","content":"Earlier"},
            {"role":"user","content":"A greeting page"}]"""
        )
        assertEquals(messages, body["messages"])
        val tools = body.getValue("tools").jsonArray
        assertEquals(AgentPrompt.TOOLS.size, tools.size)
        assertEquals("function", tools[0].jsonObject.getValue("type").jsonPrimitive.content)
        val function = tools[0].jsonObject.getValue("function").jsonObject
        assertEquals("list_files", function.getValue("name").jsonPrimitive.content)
        assertEquals(AgentPrompt.TOOLS[0].inputSchema, function["parameters"])
    }

    @Test
    fun chatCompletionsToolTurn() {
        val mapper = ChatCompletionsTurnMapper(request(ProviderId.OPENAI_COMPATIBLE))
        val events =
            sse("chat-completions-tool-turn.sse").flatMap(mapper::onEvent) + mapper.finish()
        assertEquals(
            listOf(
                TurnEvent.TextDelta("I'll create"),
                TurnEvent.TextDelta(" the page."),
                TurnEvent.ToolCallStarted("call_1", "write_file"),
                TurnEvent.ToolInputDelta("call_1", """{"path":"index.html","""),
                TurnEvent.ToolInputDelta("call_1", """"content":"<h1>Hi</h1>"}"""),
                expectedCall("call_1")
            ),
            events.dropLast(1)
        )
        val completed = events.last() as TurnEvent.Completed
        assertEquals(StopReason.TOOL_USE, completed.stopReason)
        assertEquals(Usage(100, 30, 800, 0), completed.usage)
        val arguments = JsonPrimitive(callInput).toString()
        val assistant = json(
            """{"role":"assistant","content":"I'll create the page.","tool_calls":[{"id":"call_1",
            "type":"function","function":{"name":"write_file","arguments":$arguments}}]}"""
        )
        assertEquals(
            listOf(json("""{"role":"user","content":"A greeting page"}"""), assistant),
            completed.history.items
        )
    }

    @Test
    fun chatCompletionsToolResultsComeBeforeText() {
        val input = TurnInput(
            listOf(
                ToolResult("call_1", "Wrote index.html", false),
                ToolResult("call_2", "No such file", true)
            ),
            "Thanks"
        )
        assertEquals(
            listOf(
                json("""{"role":"tool","tool_call_id":"call_1","content":"Wrote index.html"}"""),
                json("""{"role":"tool","tool_call_id":"call_2","content":"Error: No such file"}"""),
                json("""{"role":"user","content":"Thanks"}""")
            ),
            ChatCompletionsRequests.inputMessages(input)
        )
        assertTrue(ChatCompletionsRequests.inputMessages(TurnInput(resume = true)).isEmpty())
    }

    @Test
    fun chatCompletionsToleratesServersThatBendTheFormat() {
        val request = request(
            ProviderId.OPENAI_COMPATIBLE,
            listOf(json("""{"role":"user","content":"Earlier"}"""))
        )
        val mapper = ChatCompletionsTurnMapper(request)
        fun chunk(calls: String, finish: String = "null") = json(
            """{"choices":[{"index":0,"delta":{"tool_calls":$calls},"finish_reason":$finish}]}"""
        )
        // No IDs, every call at index 0 or none, whole arguments as an object, and "stop" for a
        // tool turn.
        val events = listOf(
            chunk(
                """[{"function":{"name":"read_file","arguments":{"path":"a.js"}}},
                {"function":{"name":"list_files","arguments":""}}]"""
            ),
            chunk(
                """[{"index":0,"id":"x1","function":{"name":"read_file",
                "arguments":"{\"path\":"}}]"""
            ),
            chunk(
                """[{"index":0,"id":"x2","function":{"name":"delete_file",
                "arguments":"{\"path\""}}]""",
                "\"stop\""
            )
        ).flatMap(mapper::onEvent)
        assertEquals(
            listOf(
                TurnEvent.ToolCallStarted("call_1_0", "read_file"),
                TurnEvent.ToolInputDelta("call_1_0", """{"path":"a.js"}"""),
                TurnEvent.ToolCallStarted("call_1_1", "list_files")
            ),
            events.take(3)
        )
        val finished = mapper.finish()
        val completed = finished.last() as TurnEvent.Completed
        assertEquals(StopReason.TOOL_USE, completed.stopReason)
        assertEquals(
            listOf(
                TurnEvent.ToolCall("call_1_0", "read_file", """{"path":"a.js"}{"path":"""),
                TurnEvent.ToolCall("call_1_1", "list_files", "{}"),
                TurnEvent.ToolCall("x2", "delete_file", """{"path"""")
            ),
            finished.dropLast(1)
        )
        // Arguments a server couldn't parse on replay are stored as an empty object.
        val stored = completed.history.items[2].jsonObject
        assertEquals(JsonNull, stored["content"])
        val arguments = stored.getValue("tool_calls").jsonArray.map {
            val function = it.jsonObject.getValue("function").jsonObject
            function.getValue("arguments").jsonPrimitive.content
        }
        assertEquals(listOf("{}", "{}", "{}"), arguments)
    }

    @Test
    fun chatCompletionsStopReasonsAndFailures() {
        val request = request(ProviderId.OPENAI_COMPATIBLE)
        fun finish(reason: String): TurnEvent.Completed {
            val mapper = ChatCompletionsTurnMapper(request)
            mapper.onEvent(
                json("""{"choices":[{"delta":{"content":"Hi"},"finish_reason":"$reason"}]}""")
            )
            return mapper.finish().last() as TurnEvent.Completed
        }
        assertEquals(StopReason.END_TURN, finish("stop").stopReason)
        assertEquals(StopReason.MAX_TOKENS, finish("length").stopReason)
        assertEquals(StopReason.REFUSAL, finish("content_filter").stopReason)
        assertEquals(StopReason.OTHER, finish("eos").stopReason)
        assertEquals(
            json("""{"role":"assistant","content":"Hi"}"""),
            finish("stop").history.items[1]
        )

        // A stream that stops without a finish reason was cut off.
        val cut = ChatCompletionsTurnMapper(request)
        cut.onEvent(json("""{"choices":[{"delta":{"content":"Hi"}}]}"""))
        assertTrue(failure { cut.finish() }.retryable)

        fun error(chunk: String) = failure {
            ChatCompletionsTurnMapper(request).onEvent(json(chunk))
        }
        val busy = error("""{"error":{"code":502,"message":"Upstream failed"}}""")
        assertTrue(busy is LlmException.Server && !busy.overloaded)
        assertEquals("Upstream failed", busy.message)
        val slow = error("""{"error":{"code":"429","message":"Slow down"}}""")
        assertTrue(slow is LlmException.RateLimited)
        val plain = error("""{"error":"model not found"}""")
        assertTrue(plain is LlmException.Rejected)
        assertEquals("model not found", plain.message)
    }

    @Test
    fun chatCompletionsListsEveryModel() {
        val page = json(
            """{"data":[{"id":"qwen3-coder:30b"},{"id":"gemma4"},{"object":"model"}]}"""
        )
        val models = ChatCompletionsRequests.models(page)
        assertEquals(listOf("gemma4", "qwen3-coder:30b"), models.map { it.id })
        assertTrue(ChatCompletionsRequests.models(json("""{"models":[]}""")).isEmpty())
    }

    @Test
    fun httpStatusesMapToFailures() {
        assertTrue(ChatCompletionsRequests.httpError(401, "") is LlmException.InvalidKey)
        assertTrue(ChatCompletionsRequests.httpError(403, "") is LlmException.PermissionDenied)
        val limited =
            ChatCompletionsRequests.httpError(429, """{"error":{"message":"Slow down"}}""")
        assertTrue(limited is LlmException.RateLimited)
        assertEquals("Slow down", limited.message)
        assertEquals(429, limited.statusCode)
        assertTrue((ChatCompletionsRequests.httpError(503, "") as LlmException.Server).overloaded)
        val rejected = ChatCompletionsRequests.httpError(404, """{"detail":"Not found"}""")
        assertTrue(rejected is LlmException.Rejected)
        assertEquals("Not found", rejected.detail)
    }
}
