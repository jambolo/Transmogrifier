package io.github.jambolo.transmogrifier.project

import io.github.jambolo.transmogrifier.llm.ProviderHistory
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.llm.TurnInput
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileProjectStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private var now = 1_000L
    private fun store() = FileProjectStore(temp.root, clock = { now++ })

    @Test
    fun persistsAcrossInstances() = runTest {
        val first = store()
        val project = first.create("Tip calculator", ProviderId.ANTHROPIC, "claude-opus-5-5")
        first.appendTranscript(project.id, TranscriptEntry.Prompt("Make it"))
        first.appendTranscript(project.id, TranscriptEntry.Notice(NoticeKind.STOPPED))
        val conversation = Conversation(
            ProviderHistory(ProviderId.ANTHROPIC, listOf(JsonPrimitive("turn"))),
            TurnInput(text = "again")
        )
        first.saveConversation(project.id, conversation)
        first.rename(project.id, "Tips")
        first.workspace(project.id).write("index.html", "<p>hi</p>")

        val second = store()
        assertEquals(listOf("Tips"), second.projects().first().map { it.name })
        assertEquals(
            listOf(TranscriptEntry.Prompt("Make it"), TranscriptEntry.Notice(NoticeKind.STOPPED)),
            second.transcript(project.id).first()
        )
        assertEquals(conversation, second.conversation(project.id))
        assertEquals(1, second.workspace(project.id).listFiles().size)
    }

    @Test
    fun specMajorVersionIsWrittenAndAnAbsentOneIsOne() = runTest {
        val store = store()
        val id = store.create("App", ProviderId.ANTHROPIC, "m").id
        store.saveConversation(id, Conversation.started(ProviderHistory(ProviderId.ANTHROPIC)))

        val file = temp.root.resolve("${id.value}/conversation.json")
        val written = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals(JsonPrimitive(Conversation.SPEC_MAJOR_VERSION), written["specMajorVersion"])
        // Not yet told of any device.
        assertNull(written["formFactor"])

        file.writeText("""{"history":{"provider":"ANTHROPIC","items":[]}}""")
        val read = store().conversation(id)!!
        assertEquals(1, read.specMajorVersion)
        assertNull(read.formFactor)
    }

    @Test
    fun keepsFieldsThisVersionDoesNotKnow() = runTest {
        val store = store()
        val unknown = buildJsonObject { put("color", "blue") }
        val id = store.create("App", ProviderId.ANTHROPIC, "m", unknownFields = unknown).id
        store.rename(id, "Tips")

        val text = temp.root.resolve("${id.value}/project.json").readText()
        assertEquals(JsonPrimitive("blue"), Json.parseToJsonElement(text).jsonObject["color"])
        assertEquals(unknown, store().project(id).first()!!.unknownFields)
    }

    @Test
    fun historyIsAppendOnly() = runTest {
        val store = store()
        val id = store.create("App", ProviderId.ANTHROPIC, "m").id
        val one = ProviderHistory(ProviderId.ANTHROPIC, listOf(JsonPrimitive("a")))
        store.saveConversation(id, Conversation(one))
        store.saveConversation(id, Conversation(one.copy(items = one.items + JsonPrimitive("b"))))
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking {
                store.saveConversation(
                    id,
                    Conversation(one.copy(items = listOf(JsonPrimitive("x"))))
                )
            }
        }
        // A different provider starts a new conversation.
        store.saveConversation(id, Conversation(ProviderHistory(ProviderId.OPENAI)))
        assertEquals(ProviderId.OPENAI, store.conversation(id)!!.history.provider)
    }

    @Test
    fun resetForgetsOnlyTheConversation() = runTest {
        val store = store()
        val id = store.create("App", ProviderId.ANTHROPIC, "m").id
        store.workspace(id).write("index.html", "<p>hi</p>")
        store.appendTranscript(id, TranscriptEntry.Prompt("Make it"))
        val history = ProviderHistory(ProviderId.ANTHROPIC, listOf(JsonPrimitive("a")))
        store.saveConversation(id, Conversation(history, appName = "App"))

        store.resetConversation(id)

        assertNull(store().conversation(id))
        assertEquals(
            listOf(
                TranscriptEntry.Prompt("Make it"),
                TranscriptEntry.Notice(NoticeKind.CONVERSATION_RESET)
            ),
            store().transcript(id).first()
        )
        assertEquals(1, store.workspace(id).listFiles().size)
        // A new conversation starts from nothing, so it needn't extend the old one.
        store.saveConversation(id, Conversation(history.copy(items = listOf(JsonPrimitive("b")))))
        // Resetting a project without a conversation still records the reset.
        store.resetConversation(id)
        assertNull(store.conversation(id))
    }

    @Test
    fun changingServiceKeepsTheConversationOfTheSameProvider() = runTest {
        val store = store()
        val id = store.create("App", ProviderId.OPENAI_COMPATIBLE, "qwen3", "local").id
        val history = ProviderHistory(ProviderId.OPENAI_COMPATIBLE, listOf(JsonPrimitive("a")))
        store.saveConversation(id, Conversation(history))

        store.setService(id, ProviderId.OPENAI_COMPATIBLE, "gemma4", "groq")
        val moved = store().project(id).first()!!
        assertEquals(Triple(ProviderId.OPENAI_COMPATIBLE, "gemma4", "groq"), moved.service())
        assertEquals(history, store.conversation(id)!!.history)
        assertEquals(emptyList<TranscriptEntry>(), store.transcript(id).first())

        // Another provider's format can't continue it.
        store.setService(id, ProviderId.ANTHROPIC, "claude-opus-5-5", null)
        val built = store().project(id).first()!!
        assertEquals(Triple(ProviderId.ANTHROPIC, "claude-opus-5-5", null), built.service())
        assertNull(store.conversation(id))
        assertEquals(
            listOf(TranscriptEntry.Notice(NoticeKind.CONVERSATION_RESET)),
            store.transcript(id).first()
        )
    }

    private fun Project.service() = Triple(provider, model, connection)

    @Test
    fun deleteRemovesEverything() = runTest {
        val store = store()
        val keep = store.create("Keep", ProviderId.OPENAI, "m")
        val gone = store.create("Gone", ProviderId.OPENAI, "m")
        store.delete(gone.id)
        assertEquals(listOf(keep.id), store().projects().first().map { it.id })
        assertNull(store.project(gone.id).first())
        assertTrue(runCatching { store.workspace(gone.id) }.isFailure)
    }
}
