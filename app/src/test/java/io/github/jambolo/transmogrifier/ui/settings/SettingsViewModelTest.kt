package io.github.jambolo.transmogrifier.ui.settings

import io.github.jambolo.transmogrifier.llm.LlmProvider
import io.github.jambolo.transmogrifier.llm.ModelInfo
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.llm.TurnEvent
import io.github.jambolo.transmogrifier.llm.TurnRequest
import io.github.jambolo.transmogrifier.settings.Connection
import io.github.jambolo.transmogrifier.settings.ConnectionProblem
import io.github.jambolo.transmogrifier.settings.FakeSettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val repository = FakeSettingsRepository()
    private val checked = mutableListOf<Connection>()

    private val provider = object : LlmProvider {
        override val id = ProviderId.OPENAI_COMPATIBLE

        override suspend fun listModels() = listOf(ModelInfo("gemma4", "gemma4"))

        override fun runTurn(request: TurnRequest): Flow<TurnEvent> = emptyFlow()
    }

    private fun viewModel() = SettingsViewModel(repository) {
        checked += it
        provider
    }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun firstKeySelectsItsConnection() = runTest {
        viewModel().saveKey("openai", "sk-test")
        assertEquals("openai", repository.settings.first().newAppConnection.id)
    }

    @Test
    fun laterKeyKeepsTheLastConnection() = runTest {
        val viewModel = viewModel()
        viewModel.saveKey("anthropic", "sk-ant-test")
        viewModel.saveKey("gemini", "AIza-test")
        assertEquals("anthropic", repository.settings.first().newAppConnection.id)
        assertEquals("AIza-test", repository.apiKey("gemini"))
        assertEquals("test", repository.settings.first().connection("gemini")!!.keyHint)
    }

    @Test
    fun serversAreAddedCheckedAndRemoved() = runTest {
        val viewModel = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.state.collect {}
        }
        var problem: ConnectionProblem? = ConnectionProblem.UNKNOWN
        viewModel.addServer("Ollama", "http://10.0.0.2:11434/v1/") { problem = it }
        assertNull(problem)
        val server = repository.settings.first().connections.last()
        assertEquals("http://10.0.0.2:11434/v1", server.endpoint)

        viewModel.addServer("ollama", "http://10.0.0.3/v1") { problem = it }
        assertEquals(ConnectionProblem.NAME_TAKEN, problem)
        viewModel.addServer("LM Studio", "10.0.0.3:1234") { problem = it }
        assertEquals(ConnectionProblem.BAD_ADDRESS, problem)

        viewModel.testConnection(server.id)
        assertEquals(KeyTest.Passed(1), viewModel.state.value.keyTests[server.id])
        assertEquals(server.endpoint, checked.single().endpoint)

        // A server without a model isn't ready for new apps.
        assertEquals("anthropic", repository.settings.first().newAppConnection.id)
        viewModel.setModel(server.id, "gemma4")
        assertEquals(true, repository.settings.first().connection(server.id)!!.isReady)

        viewModel.removeServer(server.id)
        assertNull(repository.settings.first().connection(server.id))
    }
}
