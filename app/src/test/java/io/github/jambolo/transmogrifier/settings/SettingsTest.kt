package io.github.jambolo.transmogrifier.settings

import io.github.jambolo.transmogrifier.llm.Effort
import io.github.jambolo.transmogrifier.llm.ProviderId
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    @Test
    fun settingsFromBeforeConnectionsKeepTheirKeysAndModels() {
        // What version 1.1 wrote.
        val old = Json.decodeFromString(
            StoredSettings.serializer(),
            """{"defaultProvider":"OPENAI","defaultModels":{"OPENAI":"gpt-6-astra"},
            "effort":"LOW","encryptedKeys":{"ANTHROPIC":"enc-a","OPENAI":"enc-o"},
            "keyHints":{"ANTHROPIC":"aaaa","OPENAI":"oooo"}}"""
        )
        val migrated = old.migrated()
        assertEquals(mapOf("anthropic" to "enc-a", "openai" to "enc-o"), migrated.keys)
        val settings = migrated.toSettings()
        assertEquals("openai", settings.newAppConnection.id)
        assertEquals("gpt-6-astra", settings.newAppConnection.effectiveModel)
        assertEquals("aaaa", settings.connection("anthropic")!!.keyHint)
        assertEquals(ProviderId.GEMINI.defaultModel, settings.connection("gemini")!!.effectiveModel)
        assertEquals(Effort.LOW, settings.effort)
        // Migrating again changes nothing.
        assertEquals(migrated, migrated.migrated())
    }

    @Test
    fun projectsFindTheirConnection() {
        val settings = Settings()
            .addingServer("Ollama", "http://10.0.0.2:11434/v1", id = "local")
            .addingServer("Groq", "https://api.groq.com/openai/v1", id = "groq")
        // A built-in connection needs no ID.
        assertEquals("gemini", settings.connectionFor(ProviderId.GEMINI, null)!!.id)
        // A name on a project whose provider has one connection is ignored.
        assertEquals("gemini", settings.connectionFor(ProviderId.GEMINI, "local")!!.id)
        assertEquals("groq", settings.connectionFor(ProviderId.OPENAI_COMPATIBLE, "groq")!!.id)
        // With several servers, a project must say which.
        assertNull(settings.connectionFor(ProviderId.OPENAI_COMPATIBLE, null))
        assertNull(settings.connectionFor(ProviderId.OPENAI_COMPATIBLE, "gone"))
        assertEquals("groq", settings.connection("groq")!!.reference)
        assertNull(settings.connection("openai")!!.reference)
    }

    @Test
    fun builtInConnectionsCantBeRenamedOrRemoved() {
        val settings = Settings()
        val renamed = assertThrows(ConnectionException::class.java) {
            settings.editingConnection("anthropic", name = "Mine")
        }
        assertEquals(ConnectionProblem.FIXED, renamed.problem)
        val removed = assertThrows(ConnectionException::class.java) {
            settings.removingServer("openai")
        }
        assertEquals(ConnectionProblem.FIXED, removed.problem)
        // Normalizing restores a missing built-in connection.
        val restored = settings.copy(connections = settings.connections.drop(1)).normalized()
        assertEquals(listOf("anthropic", "openai", "gemini"), restored.connections.map { it.id })
    }

    @Test
    fun newAppsStartWithAReadyConnection() {
        val settings = Settings()
            .addingServer("LM Studio", "http://10.0.0.2:1234/v1/", id = "local")
            .copy(lastConnection = "local")
            .normalized()
        // No model yet, so the server isn't ready.
        assertEquals("anthropic", settings.newAppConnection.id)
        val ready = settings.editingConnection("local", model = "qwen3-coder")
            .copy(lastConnection = "local")
            .normalized()
        assertEquals("local", ready.newAppConnection.id)
        assertEquals("http://10.0.0.2:1234/v1", ready.newAppConnection.endpoint)
        assertTrue(ready.newAppConnection.isReady)
    }
}
