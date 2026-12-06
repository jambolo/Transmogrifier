package io.github.jambolo.transmogrifier.agent

import io.github.jambolo.transmogrifier.llm.LlmException
import io.github.jambolo.transmogrifier.llm.LlmProvider
import io.github.jambolo.transmogrifier.llm.ModelInfo
import io.github.jambolo.transmogrifier.llm.ProviderHistory
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.llm.StopReason
import io.github.jambolo.transmogrifier.llm.ToolResult
import io.github.jambolo.transmogrifier.llm.TurnEvent
import io.github.jambolo.transmogrifier.llm.TurnInput
import io.github.jambolo.transmogrifier.llm.TurnRequest
import io.github.jambolo.transmogrifier.llm.Usage
import io.github.jambolo.transmogrifier.project.Conversation
import io.github.jambolo.transmogrifier.project.FileProjectStore
import io.github.jambolo.transmogrifier.project.NoticeKind
import io.github.jambolo.transmogrifier.project.ProjectId
import io.github.jambolo.transmogrifier.project.TranscriptEntry
import io.github.jambolo.transmogrifier.settings.Connection
import io.github.jambolo.transmogrifier.settings.FakeSettingsRepository
import io.github.jambolo.transmogrifier.settings.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentEngineTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val store by lazy { FileProjectStore(temp.root) }
    private val requests = mutableListOf<TurnRequest>()
    private val connected = mutableListOf<Connection>()

    /** A provider driven by a script: each turn's events are computed from the request. */
    private inner class ScriptedProvider(val script: suspend (TurnRequest) -> List<TurnEvent>) :
        LlmProvider {
        override val id = ProviderId.ANTHROPIC

        override suspend fun listModels() = listOf(ModelInfo("m", "M"))

        override fun runTurn(request: TurnRequest): Flow<TurnEvent> = flow {
            requests += request
            script(request).forEach { emit(it) }
        }
    }

    private fun completed(request: TurnRequest, stop: StopReason) = TurnEvent.Completed(
        stop,
        Usage(100, 10, 80),
        request.history.copy(
            items =
            request.history.items + JsonPrimitive("in") + JsonPrimitive("out")
        )
    )

    private fun write(id: String, path: String) =
        TurnEvent.ToolCall(id, "write_file", """{"path":"$path","content":"x"}""")

    private suspend fun TestScope.engine(
        provider: LlmProvider,
        settings: Settings = Settings(),
        settingsRepository: FakeSettingsRepository = FakeSettingsRepository(settings)
    ): Pair<AgentEngine, ProjectId> {
        val engine = AgentEngine(
            store,
            settingsRepository,
            { connection ->
                connected += connection
                provider
            },
            listOf(1, 1)
        )
        return engine to store.create("App", ProviderId.ANTHROPIC, "m").id
    }

    @Test
    fun runsToolsAndLoopsUntilEndTurn() = runTest {
        val (engine, id) = engine(
            ScriptedProvider { request ->
                if (request.input.text != null) {
                    listOf(
                        TurnEvent.TextDelta("Building."),
                        write("1", "index.html"),
                        write("2", "js/app.js"),
                        completed(request, StopReason.TOOL_USE)
                    )
                } else {
                    listOf(TurnEvent.TextDelta("Done."), completed(request, StopReason.END_TURN))
                }
            }
        )
        val events = engine.generate(id, "A counter").toList()

        assertEquals(
            TurnInput(
                listOf(
                    ToolResult("1", "Wrote index.html", false),
                    ToolResult("2", "Wrote js/app.js", false)
                )
            ),
            requests[1].input
        )
        assertEquals(
            listOf(
                TranscriptEntry.Prompt("A counter"),
                TranscriptEntry.Reply("Building."),
                TranscriptEntry.Usage(100, 10, 80),
                TranscriptEntry.Tool("write_file", "index.html"),
                TranscriptEntry.Tool("write_file", "js/app.js"),
                TranscriptEntry.Reply("Done."),
                TranscriptEntry.Usage(100, 10, 80)
            ),
            store.transcript(id).first()
        )
        assertTrue(GenerationEvent.ToolRunning("write_file", "js/app.js") in events)
        val conversation = store.conversation(id)!!
        assertNull(conversation.pending)
        assertEquals(4, conversation.history.items.size)
        assertEquals(2, store.workspace(id).listFiles().size)
    }

    @Test
    fun iterationLimitKeepsPendingResultsForResume() = runTest {
        val provider = ScriptedProvider { request ->
            listOf(
                TurnEvent.ToolCall("c${requests.size}", "list_files", "{}"),
                completed(request, StopReason.TOOL_USE)
            )
        }
        val (engine, id) = engine(provider, Settings(maxToolIterations = 2))
        engine.generate(id, "Go").toList()

        assertEquals(
            TranscriptEntry.Notice(NoticeKind.ITERATION_LIMIT),
            store.transcript(id).first().last()
        )
        val pending = store.conversation(id)!!.pending!!
        assertEquals(listOf("c2"), pending.toolResults.map { it.callId })

        engine.generate(id, null).toList()
        assertEquals(pending, requests[2].input)
    }

    @Test
    fun stopKeepsInputAndResumes() = runTest {
        var hang = true
        val streaming = CompletableDeferred<Unit>()
        val (engine, id) = engine(
            ScriptedProvider { request ->
                if (hang) {
                    streaming.complete(Unit)
                    awaitCancellation()
                }
                listOf(completed(request, StopReason.END_TURN))
            }
        )
        val job = launch { engine.generate(id, "Go").toList() }
        // The store does real IO, so wait for the turn to start rather than for the test scheduler.
        streaming.await()
        job.cancel()
        job.join()

        assertEquals(
            TranscriptEntry.Notice(NoticeKind.STOPPED),
            store.transcript(id).first().last()
        )
        assertEquals(TurnInput(text = "Go"), store.conversation(id)!!.pending)

        hang = false
        engine.generate(id, "Go on").toList()
        assertTrue(requests.last().input.text!!.endsWith("\n\nGo on"))
        assertNull(store.conversation(id)!!.pending)
    }

    @Test
    fun resetConversationStartsAgainWithTheAppName() = runTest {
        val (engine, id) = engine(ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) })
        engine.generate(id, "A counter").toList()
        engine.generate(id, "Make it blue").toList()
        store.resetConversation(id)
        engine.generate(id, "Add a reset").toList()

        assertEquals(listOf(0, 2, 0), requests.map { it.history.items.size })
        val texts = requests.map { it.input.text!! }
        // The name rides on the first text of each conversation.
        assertTrue(texts[0].startsWith("The user named this app \"App\""))
        assertEquals("Make it blue", texts[1])
        assertTrue(texts[2].startsWith("The user named this app \"App\""))
    }

    @Test
    fun instructionsAreSentOnceAndAgainWhenChanged() = runTest {
        val settings = FakeSettingsRepository(Settings(appInstructions = " Use large text. "))
        val (engine, id) = engine(
            ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) },
            settingsRepository = settings
        )
        engine.generate(id, "A counter").toList()
        engine.generate(id, "Make it blue").toList()
        settings.update { it.copy(appInstructions = "") }
        engine.generate(id, "Add a reset").toList()

        val texts = requests.map { it.input.text!! }
        assertTrue(texts[0].contains("<instructions>\nUse large text.\n</instructions>"))
        assertTrue(texts[0].endsWith("\n\nA counter"))
        assertEquals("Make it blue", texts[1])
        assertTrue(texts[2].startsWith("The user removed their instructions"))
        assertTrue(texts[2].endsWith("\n\nAdd a reset"))
        assertTrue(requests.all { it.systemPrompt == AgentPrompt.SYSTEM })
        assertEquals("", store.conversation(id)!!.instructions)
        assertEquals(TranscriptEntry.Prompt("A counter"), store.transcript(id).first().first())
    }

    @Test
    fun networkSettingIsAnnouncedWhenItChanges() = runTest {
        val settings = FakeSettingsRepository(Settings())
        val (engine, id) = engine(
            ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) },
            settingsRepository = settings
        )
        engine.generate(id, "A counter").toList()
        settings.update { it.copy(allowAppNetwork = true) }
        engine.generate(id, "Show live scores").toList()
        engine.generate(id, "Make it blue").toList()
        settings.update { it.copy(allowAppNetwork = false) }
        engine.generate(id, "Add a reset").toList()

        val texts = requests.map { it.input.text!! }
        assertTrue(texts[0].endsWith("\n\nA counter"))
        assertTrue(texts[1].startsWith("The user turned on network access"))
        assertTrue(texts[1].endsWith("\n\nShow live scores"))
        assertEquals("Make it blue", texts[2])
        assertTrue(texts[3].startsWith("The user turned network access for their apps off"))
        assertTrue(requests.all { it.systemPrompt == AgentPrompt.SYSTEM })
    }

    @Test
    fun phoneIsAnnouncedOnceToANewConversation() = runTest {
        val (engine, id) = engine(ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) })
        engine.generate(id, "A counter").toList()
        engine.generate(id, "Make it blue").toList()

        val texts = requests.map { it.input.text!! }
        // The app's name comes first and the device next to the user's text.
        assertTrue(texts[0].startsWith("The user named this app \"App\""))
        assertTrue(texts[0].contains("\n\nThis app runs on a phone"))
        assertTrue(texts[0].endsWith("\n\nA counter"))
        assertEquals("Make it blue", texts[1])
        assertEquals(Conversation.PHONE, store.conversation(id)!!.formFactor)
    }

    @Test
    fun phoneIsAnnouncedToAConversationFromAnotherFormFactor() = runTest {
        val (engine, id) = engine(ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) })
        val unknown = buildJsonObject { put("notes", "kept") }
        // As imported from a desktop implementation's backup.
        store.saveConversation(
            id,
            Conversation(
                ProviderHistory(ProviderId.ANTHROPIC),
                appName = "App",
                formFactor = "desktop",
                specMajorVersion = Conversation.SPEC_MAJOR_VERSION,
                unknownFields = unknown
            )
        )
        engine.generate(id, "Make it bigger").toList()
        engine.generate(id, "Make it blue").toList()

        val texts = requests.map { it.input.text!! }
        assertTrue(texts[0].startsWith("This app runs on a phone"))
        assertTrue(texts[0].endsWith("\n\nMake it bigger"))
        assertEquals("Make it blue", texts[1])
        val conversation = store.conversation(id)!!
        assertEquals(Conversation.PHONE, conversation.formFactor)
        assertEquals(unknown, conversation.unknownFields)
    }

    @Test
    fun conversationFromAnotherMajorVersionStartsAgainWithItsUnsentText() = runTest {
        val (engine, id) = engine(ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) })
        // As imported from an implementation of a later major version, with another system prompt.
        store.saveConversation(
            id,
            Conversation(
                ProviderHistory(ProviderId.ANTHROPIC, listOf(JsonPrimitive("old"))),
                TurnInput(listOf(ToolResult("c1", "Wrote index.html", false)), "Unsent"),
                appName = "App",
                formFactor = Conversation.PHONE,
                specMajorVersion = Conversation.SPEC_MAJOR_VERSION + 1,
                unknownFields = buildJsonObject { put("notes", "dropped") }
            )
        )
        engine.generate(id, null).toList()

        val request = requests.single()
        assertEquals(0, request.history.items.size)
        assertEquals(emptyList<ToolResult>(), request.input.toolResults)
        // The new conversation announces the app's name and device again.
        val text = request.input.text!!
        assertTrue(text.startsWith("The user named this app \"App\""))
        assertTrue(text.contains("\n\nThis app runs on a phone"))
        assertTrue(text.endsWith("\n\nUnsent"))
        // The user didn't ask for the reset, so the notice says why.
        val notice = store.transcript(id).first().first() as TranscriptEntry.Notice
        assertEquals(NoticeKind.CONVERSATION_RESET, notice.kind)
        assertTrue(notice.detail!!.contains("version of Transmogrifier"))
        val conversation = store.conversation(id)!!
        assertEquals(Conversation.SPEC_MAJOR_VERSION, conversation.specMajorVersion)
        assertEquals(buildJsonObject { }, conversation.unknownFields)
    }

    @Test
    fun conversationFromAnEarlierMajorVersionIsResetToo() = runTest {
        val (engine, id) = engine(ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) })
        // Saved before this major version: the field is absent or 1, and the history used the phone prompt.
        store.saveConversation(
            id,
            Conversation(
                ProviderHistory(ProviderId.ANTHROPIC, listOf(JsonPrimitive("old"))),
                appName = "App",
                formFactor = Conversation.PHONE
            )
        )
        engine.generate(id, "Make it blue").toList()

        assertEquals(0, requests.single().history.items.size)
        val notice = store.transcript(id).first().first() as TranscriptEntry.Notice
        assertEquals(NoticeKind.CONVERSATION_RESET, notice.kind)
        assertEquals(Conversation.SPEC_MAJOR_VERSION, store.conversation(id)!!.specMajorVersion)
    }

    @Test
    fun appNameIsSentOnceAndAgainAfterRename() = runTest {
        val (engine, id) = engine(ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) })
        engine.generate(id, "A counter").toList()
        engine.generate(id, "Make it blue").toList()
        store.rename(id, "Tally")
        engine.generate(id, "Add a reset").toList()

        val texts = requests.map { it.input.text!! }
        assertTrue(texts[0].startsWith("The user named this app \"App\""))
        assertTrue(texts[0].endsWith("\n\nA counter"))
        assertEquals("Make it blue", texts[1])
        assertTrue(texts[2].startsWith("The user named this app \"Tally\""))
        assertTrue(texts[2].endsWith("\n\nAdd a reset"))
        assertTrue(requests.all { it.systemPrompt == AgentPrompt.SYSTEM })
        assertEquals("Tally", store.conversation(id)!!.appName)
        assertEquals(TranscriptEntry.Prompt("A counter"), store.transcript(id).first().first())
    }

    @Test
    fun truncatedToolCallsAreNotRun() = runTest {
        val (engine, id) = engine(
            ScriptedProvider { request ->
                if (request.input.text != null) {
                    listOf(write("1", "index.html"), completed(request, StopReason.MAX_TOKENS))
                } else {
                    listOf(completed(request, StopReason.END_TURN))
                }
            }
        )
        engine.generate(id, "Go").toList()
        assertTrue(store.workspace(id).listFiles().isEmpty())
        assertTrue(requests[1].input.toolResults.single().isError)
    }

    @Test
    fun retriesRetryableErrorsVisibly() = runTest {
        var failures = 1
        val (engine, id) = engine(
            ScriptedProvider { request ->
                if (failures-- > 0) throw LlmException.RateLimited(RuntimeException("slow down"))
                listOf(completed(request, StopReason.END_TURN))
            }
        )
        val events = engine.generate(id, "Go").toList()
        assertEquals(GenerationEvent.Retrying(1, 1, "slow down"), events.first())
        assertEquals(TranscriptEntry.Usage(100, 10, 80), store.transcript(id).first().last())
    }

    @Test
    fun authFailureIsReported() = runTest {
        val (engine, id) = engine(ScriptedProvider { throw LlmException.MissingKey() })
        engine.generate(id, "Go").toList()
        val notice = store.transcript(id).first().last() as TranscriptEntry.Notice
        assertEquals(NoticeKind.AUTH_FAILED, notice.kind)
        assertEquals(TurnInput(text = "Go"), store.conversation(id)!!.pending)
    }

    @Test
    fun projectUsesItsOwnConnection() = runTest {
        val settings = Settings().addingServer("Ollama", "http://10.0.0.2:11434/v1", id = "local")
            .addingServer("Groq", "https://api.groq.com/openai/v1", id = "groq")
        val (engine, _) = engine(
            ScriptedProvider { listOf(completed(it, StopReason.END_TURN)) },
            settings
        )
        val id = store.create("Local", ProviderId.OPENAI_COMPATIBLE, "qwen3", "groq").id
        engine.generate(id, "Go").toList()
        assertEquals(listOf("groq"), connected.map { it.id })
        assertEquals("qwen3", requests.single().model)
    }

    @Test
    fun projectWithoutItsConnectionIsReported() = runTest {
        val (engine, _) = engine(ScriptedProvider { error("Must not run") })
        // A server saved on another install, or since removed.
        val id = store.create("Old", ProviderId.OPENAI_COMPATIBLE, "m", "gone").id
        engine.generate(id, "Go").toList()
        assertEquals(emptyList<Connection>(), connected)
        assertEquals(
            listOf(
                TranscriptEntry.Prompt("Go"),
                TranscriptEntry.Notice(NoticeKind.PROVIDER_UNAVAILABLE)
            ),
            store.transcript(id).first()
        )
    }
}
