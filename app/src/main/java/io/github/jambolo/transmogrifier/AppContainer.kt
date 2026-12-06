package io.github.jambolo.transmogrifier

import android.content.Context
import io.github.jambolo.transmogrifier.agent.AgentEngine
import io.github.jambolo.transmogrifier.agent.GenerationEngine
import io.github.jambolo.transmogrifier.llm.LlmProvider
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.llm.anthropic.AnthropicProvider
import io.github.jambolo.transmogrifier.llm.chatcompletions.ChatCompletionsProvider
import io.github.jambolo.transmogrifier.llm.gemini.GeminiProvider
import io.github.jambolo.transmogrifier.llm.openai.OpenAiProvider
import io.github.jambolo.transmogrifier.project.FileProjectStore
import io.github.jambolo.transmogrifier.project.ProjectStore
import io.github.jambolo.transmogrifier.settings.Connection
import io.github.jambolo.transmogrifier.settings.DataStoreSettingsRepository
import io.github.jambolo.transmogrifier.settings.KeystoreCipher
import io.github.jambolo.transmogrifier.settings.SettingsRepository
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Manual dependency graph, created once in [TransmogrifierApplication]. */
class AppContainer(context: Context) {
    val settingsRepository: SettingsRepository =
        DataStoreSettingsRepository(File(context.filesDir, "settings.json"), KeystoreCipher())

    val projectStore: ProjectStore = FileProjectStore(projectsRoot(context))

    // Adapters keep their HTTP clients, so one is made per connection and address. Keys are read on every request.
    private val adapters = ConcurrentHashMap<Pair<String, String?>, LlmProvider>()

    /** The adapter that reaches [connection]. */
    fun connect(connection: Connection): LlmProvider =
        adapters.getOrPut(connection.id to connection.endpoint) { adapter(connection) }

    private fun adapter(connection: Connection): LlmProvider {
        val key: suspend () -> String? = { settingsRepository.apiKey(connection.id) }
        return when (connection.protocol) {
            ProviderId.ANTHROPIC -> AnthropicProvider(key)
            ProviderId.OPENAI -> OpenAiProvider(key)
            ProviderId.GEMINI -> GeminiProvider(key)
            ProviderId.OPENAI_COMPATIBLE -> ChatCompletionsProvider(connection.endpoint, key)
        }
    }

    val generationEngine: GenerationEngine =
        AgentEngine(projectStore, settingsRepository, ::connect)

    companion object {
        fun projectsRoot(context: Context) = File(context.filesDir, "projects")
    }
}
