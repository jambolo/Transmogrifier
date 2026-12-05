package io.github.jambolo.transmogrifier.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.jambolo.transmogrifier.llm.Effort
import io.github.jambolo.transmogrifier.llm.LlmException
import io.github.jambolo.transmogrifier.llm.LlmProvider
import io.github.jambolo.transmogrifier.llm.ModelInfo
import io.github.jambolo.transmogrifier.settings.Connection
import io.github.jambolo.transmogrifier.settings.ConnectionException
import io.github.jambolo.transmogrifier.settings.ConnectionProblem
import io.github.jambolo.transmogrifier.settings.Settings
import io.github.jambolo.transmogrifier.settings.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface KeyTest {
    data object Running : KeyTest

    data class Passed(val modelCount: Int) : KeyTest

    data class Failed(val error: LlmException) : KeyTest
}

data class SettingsUiState(
    val settings: Settings = Settings(),
    /** The last connection check, by connection ID. */
    val keyTests: Map<String, KeyTest> = emptyMap(),
    /** Models returned by the last successful check, by connection ID. */
    val models: Map<String, List<ModelInfo>> = emptyMap()
)

class SettingsViewModel(
    private val repository: SettingsRepository,
    private val connect: (Connection) -> LlmProvider
) : ViewModel() {
    private val keyTests = MutableStateFlow<Map<String, KeyTest>>(emptyMap())
    private val models = MutableStateFlow<Map<String, List<ModelInfo>>>(emptyMap())

    val state: StateFlow<SettingsUiState> = combine(
        repository.settings,
        keyTests,
        models,
        ::SettingsUiState
    )
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    fun saveKey(connection: String, key: String) {
        viewModelScope.launch {
            repository.setApiKey(connection, key.trim())
            keyTests.update { it - connection }
        }
    }

    fun clearKey(connection: String) {
        viewModelScope.launch {
            repository.setApiKey(connection, null)
            keyTests.update { it - connection }
        }
    }

    fun testConnection(id: String) {
        viewModelScope.launch {
            val connection = repository.settings.first().connection(id) ?: return@launch
            keyTests.update { it + (id to KeyTest.Running) }
            val result = try {
                val list = connect(connection).listModels()
                models.update { it + (id to list) }
                KeyTest.Passed(list.size)
            } catch (e: LlmException) {
                KeyTest.Failed(e)
            }
            keyTests.update { it + (id to result) }
        }
    }

    fun setModel(connection: String, model: String) {
        viewModelScope.launch { repository.editConnection(connection, model = model) }
    }

    /** Adds a server, then reports [onDone] with null, or with why it couldn't be added. */
    fun addServer(name: String, endpoint: String, onDone: (ConnectionProblem?) -> Unit) =
        changeConnection(onDone) { repository.addServer(name, endpoint) }

    /** Changes a server's name and address, then reports [onDone] as [addServer] does. */
    fun editServer(
        id: String,
        name: String,
        endpoint: String,
        onDone: (ConnectionProblem?) -> Unit
    ) = changeConnection(onDone) {
        repository.editConnection(id, name = name, endpoint = endpoint)
        // A different address may have different models.
        keyTests.update { it - id }
        models.update { it - id }
    }

    fun removeServer(id: String) {
        viewModelScope.launch {
            repository.removeServer(id)
            keyTests.update { it - id }
            models.update { it - id }
        }
    }

    fun setEffort(effort: Effort) = update { it.copy(effort = effort) }

    fun setMaxToolIterations(value: Int) = update { it.copy(maxToolIterations = value) }

    fun setMaxOutputTokens(value: Int) = update { it.copy(maxOutputTokens = value) }

    fun setAppInstructions(value: String) = update { it.copy(appInstructions = value) }

    fun setAllowAppNetwork(value: Boolean) = update { it.copy(allowAppNetwork = value) }

    private fun changeConnection(onDone: (ConnectionProblem?) -> Unit, block: suspend () -> Unit) {
        viewModelScope.launch {
            val problem = try {
                block()
                null
            } catch (e: ConnectionException) {
                e.problem
            }
            onDone(problem)
        }
    }

    private fun update(transform: (Settings) -> Settings) {
        viewModelScope.launch { repository.update(transform) }
    }
}
