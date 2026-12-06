package io.github.jambolo.transmogrifier.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jambolo.transmogrifier.AppContainer
import io.github.jambolo.transmogrifier.R
import io.github.jambolo.transmogrifier.llm.Effort
import io.github.jambolo.transmogrifier.llm.LlmException
import io.github.jambolo.transmogrifier.llm.ModelInfo
import io.github.jambolo.transmogrifier.llm.NetworkFailure
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.settings.Connection
import io.github.jambolo.transmogrifier.settings.ConnectionProblem
import io.github.jambolo.transmogrifier.settings.Settings
import io.github.jambolo.transmogrifier.ui.connectionLabel
import io.github.jambolo.transmogrifier.ui.effortLabel
import io.github.jambolo.transmogrifier.ui.providerKeySource
import io.github.jambolo.transmogrifier.ui.theme.Citrus
import io.github.jambolo.transmogrifier.ui.theme.Ink
import io.github.jambolo.transmogrifier.ui.theme.TransmogrifierTheme

@Composable
fun SettingsRoute(container: AppContainer, onBack: () -> Unit) {
    val viewModel = viewModel {
        SettingsViewModel(container.settingsRepository, container::connect)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    SettingsScreen(
        state,
        onBack = onBack,
        connectionActions = ConnectionActions(
            onSaveKey = viewModel::saveKey,
            onClearKey = viewModel::clearKey,
            onTest = viewModel::testConnection,
            onModel = viewModel::setModel,
            onAddServer = viewModel::addServer,
            onEditServer = viewModel::editServer,
            onRemoveServer = viewModel::removeServer
        ),
        onEffort = viewModel::setEffort,
        onMaxToolIterations = viewModel::setMaxToolIterations,
        onMaxOutputTokens = viewModel::setMaxOutputTokens,
        onAppInstructions = viewModel::setAppInstructions,
        onAllowAppNetwork = viewModel::setAllowAppNetwork
    )
}

/** What the user can do to the connections, by connection ID. A change reports null, or why it was refused. */
class ConnectionActions(
    val onSaveKey: (String, String) -> Unit = { _, _ -> },
    val onClearKey: (String) -> Unit = {},
    val onTest: (String) -> Unit = {},
    val onModel: (String, String) -> Unit = { _, _ -> },
    val onAddServer: (String, String, (ConnectionProblem?) -> Unit) -> Unit = { _, _, _ -> },
    val onEditServer: (String, String, String, (ConnectionProblem?) -> Unit) -> Unit =
        { _, _, _, _ -> },
    val onRemoveServer: (String) -> Unit = {}
)

/** A well-known server the user can add, with its usual address. */
private data class ServerPreset(val name: String, val endpoint: String)

private val HOSTED_PRESETS = listOf(
    ServerPreset("OpenRouter", "https://openrouter.ai/api/v1"),
    ServerPreset("Groq", "https://api.groq.com/openai/v1"),
    ServerPreset("Together AI", "https://api.together.xyz/v1"),
    ServerPreset("Fireworks AI", "https://api.fireworks.ai/inference/v1"),
    ServerPreset("Mistral", "https://api.mistral.ai/v1"),
    ServerPreset("DeepSeek", "https://api.deepseek.com/v1"),
    ServerPreset("xAI", "https://api.x.ai/v1"),
    ServerPreset("Cerebras", "https://api.cerebras.ai/v1")
)

// The usual ports; on a phone the server is usually on another computer, whose address replaces localhost.
private val LOCAL_PRESETS = listOf(
    ServerPreset("Ollama", "http://localhost:11434/v1"),
    ServerPreset("LM Studio", "http://localhost:1234/v1"),
    ServerPreset("llama.cpp", "http://localhost:8080/v1"),
    ServerPreset("vLLM", "http://localhost:8000/v1"),
    ServerPreset("Jan", "http://localhost:1337/v1")
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    state: SettingsUiState,
    onBack: () -> Unit,
    connectionActions: ConnectionActions,
    onEffort: (Effort) -> Unit,
    onMaxToolIterations: (Int) -> Unit,
    onMaxOutputTokens: (Int) -> Unit,
    onAppInstructions: (String) -> Unit,
    onAllowAppNetwork: (Boolean) -> Unit
) {
    val settings = state.settings
    var advanced by rememberSaveable { mutableStateOf(false) }
    var addingServer by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (settings.readyConnections.isEmpty()) {
                Surface(
                    color = Citrus,
                    contentColor = Ink,
                    shape = MaterialTheme.shapes.large
                ) {
                    Column(
                        Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            stringResource(R.string.brand_tagline),
                            style = MaterialTheme.typography.headlineMedium
                        )
                        Text(stringResource(R.string.brand_welcome))
                    }
                }
            }
            SectionTitle(stringResource(R.string.api_keys))
            Text(
                stringResource(R.string.setup_disclosure),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            for (connection in settings.usableConnections) {
                ConnectionCard(
                    connection,
                    test = state.keyTests[connection.id],
                    models = state.models[connection.id].orEmpty(),
                    actions = connectionActions
                )
            }
            if (ProviderId.OPENAI_COMPATIBLE.enabled) {
                OutlinedButton(
                    onClick = { addingServer = true },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.add_server)) }
            }
            Text(
                stringResource(R.string.service_per_app),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedButton(
                onClick = { advanced = !advanced },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    stringResource(
                        if (advanced) {
                            R.string.hide_advanced_settings
                        } else {
                            R.string.advanced_settings
                        }
                    )
                )
            }
            if (advanced) {
                AdvancedSettings(
                    settings,
                    onEffort,
                    onMaxToolIterations,
                    onMaxOutputTokens,
                    onAppInstructions,
                    onAllowAppNetwork
                )
            }
        }
    }
    if (addingServer) {
        ServerDialog(
            title = stringResource(R.string.add_server),
            initialName = "",
            initialEndpoint = "",
            showPresets = true,
            onConfirm = { name, endpoint, onDone ->
                connectionActions.onAddServer(name, endpoint) { problem ->
                    if (problem == null) addingServer = false
                    onDone(problem)
                }
            },
            onDismiss = { addingServer = false }
        )
    }
}

@Composable
private fun AdvancedSettings(
    settings: Settings,
    onEffort: (Effort) -> Unit,
    onMaxToolIterations: (Int) -> Unit,
    onMaxOutputTokens: (Int) -> Unit,
    onAppInstructions: (String) -> Unit,
    onAllowAppNetwork: (Boolean) -> Unit
) {
    Text(
        stringResource(R.string.advanced_help),
        style = MaterialTheme.typography.bodyMedium
    )
    SectionTitle(stringResource(R.string.effort))
    HelpText(stringResource(R.string.effort_help))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (effort in Effort.entries) {
            FilterChip(
                selected = settings.effort == effort,
                onClick = { onEffort(effort) },
                label = { Text(effortLabel(effort)) }
            )
        }
    }

    SectionTitle(stringResource(R.string.limits))
    HelpText(stringResource(R.string.limits_help))
    NumberField(
        stringResource(R.string.max_tool_iterations),
        settings.maxToolIterations,
        1..200,
        onMaxToolIterations
    )
    NumberField(
        stringResource(R.string.max_output_tokens),
        settings.maxOutputTokens,
        1_024..128_000,
        onMaxOutputTokens
    )

    SectionTitle(stringResource(R.string.app_instructions))
    HelpText(stringResource(R.string.app_instructions_help))
    InstructionsField(settings.appInstructions, onAppInstructions)

    SectionTitle(stringResource(R.string.app_network))
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(
                value = settings.allowAppNetwork,
                role = Role.Checkbox,
                onValueChange = onAllowAppNetwork
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = settings.allowAppNetwork, onCheckedChange = null)
        Text(
            stringResource(R.string.app_network_label),
            Modifier.padding(start = 12.dp),
            style = MaterialTheme.typography.bodyMedium
        )
    }
    HelpText(stringResource(R.string.app_network_help))
}

@Composable
private fun InstructionsField(value: String, onValue: (String) -> Unit) {
    val max = Settings.MAX_APP_INSTRUCTIONS_LENGTH
    var text by rememberSaveable { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it.take(max)
            onValue(text)
        },
        label = { Text(stringResource(R.string.app_instructions)) },
        supportingText = { Text(stringResource(R.string.character_count, text.length, max)) },
        minLines = 3,
        maxLines = 10,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun HelpText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun ConnectionCard(
    connection: Connection,
    test: KeyTest?,
    models: List<ModelInfo>,
    actions: ConnectionActions
) {
    val id = connection.id
    val server = connection.protocol.usesEndpoint
    val label = connectionLabel(connection)
    val hint = connection.keyHint
    // Deliberately not rememberSaveable: a saved draft would put the key in the saved-state Bundle.
    val draft = remember { TextFieldState() }
    var visible by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(
                        when {
                            connection.isReady -> R.string.service_ready
                            server && connection.endpoint != null -> R.string.service_needs_model
                            else -> R.string.service_not_set_up
                        }
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (connection.isReady) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            if (server) {
                Text(
                    connection.endpoint.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                if (server) {
                    stringResource(R.string.server_help)
                } else {
                    stringResource(R.string.api_key_help, providerKeySource(connection.protocol))
                },
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                when {
                    hint != null -> stringResource(R.string.key_saved, hint)
                    server -> stringResource(R.string.key_missing_server)
                    else -> stringResource(R.string.key_missing)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedSecureTextField(
                state = draft,
                label = {
                    val text = if (hint == null) R.string.api_key else R.string.replace_key
                    Text(stringResource(text))
                },
                textObfuscationMode = if (visible) {
                    TextObfuscationMode.Visible
                } else {
                    TextObfuscationMode.Hidden
                },
                trailingIcon = {
                    TextButton(onClick = { visible = !visible }) {
                        Text(stringResource(if (visible) R.string.hide else R.string.show))
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        actions.onSaveKey(id, draft.text.toString())
                        draft.clearText()
                    },
                    enabled = draft.text.isNotBlank()
                ) { Text(stringResource(R.string.save)) }
                // A server may need no key, so it can be checked without one.
                OutlinedButton(
                    onClick = { actions.onTest(id) },
                    enabled = (hint != null || server) && test != KeyTest.Running
                ) {
                    Text(stringResource(R.string.test))
                }
                if (hint != null) {
                    TextButton(onClick = { actions.onClearKey(id) }) {
                        Text(stringResource(R.string.clear_key))
                    }
                }
                if (server) {
                    TextButton(onClick = { editing = true }) {
                        Text(stringResource(R.string.edit_server))
                    }
                    TextButton(onClick = { removing = true }) {
                        Text(stringResource(R.string.remove_server))
                    }
                }
            }
            TestResult(connection, label, test)
            if (hint != null || server) {
                ModelField(
                    id,
                    connection.effectiveModel,
                    models,
                    server,
                    onModel = { actions.onModel(id, it) }
                )
            }
        }
    }
    if (editing) {
        ServerDialog(
            title = stringResource(R.string.edit_server_title, label),
            initialName = connection.name,
            initialEndpoint = connection.endpoint.orEmpty(),
            showPresets = false,
            onConfirm = { name, endpoint, onDone ->
                actions.onEditServer(id, name, endpoint) { problem ->
                    if (problem == null) editing = false
                    onDone(problem)
                }
            },
            onDismiss = { editing = false }
        )
    }
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text(stringResource(R.string.remove_server_title, label)) },
            text = { Text(stringResource(R.string.remove_server_body)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = false
                    actions.onRemoveServer(id)
                }) { Text(stringResource(R.string.remove_server)) }
            },
            dismissButton = {
                TextButton(onClick = { removing = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun TestResult(connection: Connection, label: String, test: KeyTest?) {
    when (test) {
        null -> Unit

        KeyTest.Running -> Text(
            stringResource(R.string.key_testing),
            style = MaterialTheme.typography.bodyMedium
        )

        is KeyTest.Passed -> Text(
            pluralStringResource(
                if (connection.protocol.usesEndpoint) {
                    R.plurals.server_test_passed
                } else {
                    R.plurals.key_test_passed
                },
                test.modelCount,
                test.modelCount
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary
        )

        is KeyTest.Failed -> {
            Text(
                keyErrorMessage(connection, label, test.error),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
            keyErrorDetail(test.error)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun keyErrorMessage(connection: Connection, label: String, error: LlmException): String =
    when (error) {
        is LlmException.MissingKey -> stringResource(R.string.key_error_missing)
        is LlmException.InvalidKey -> stringResource(R.string.key_error_invalid, label)
        is LlmException.PermissionDenied -> stringResource(
            R.string.key_error_permission,
            label,
            providerKeySource(connection.protocol)
        )
        is LlmException.RateLimited -> stringResource(R.string.key_error_rate_limited, label)
        is LlmException.Server -> stringResource(
            if (error.overloaded) R.string.key_error_overloaded else R.string.key_error_server,
            label
        )
        is LlmException.Rejected -> stringResource(R.string.key_error_rejected, label)
        is LlmException.Network -> stringResource(
            when (error.failure) {
                NetworkFailure.HOST_NOT_FOUND -> R.string.key_error_host_not_found
                NetworkFailure.TIMED_OUT -> R.string.key_error_timed_out
                NetworkFailure.CONNECTION_REFUSED -> R.string.key_error_connection_refused
                NetworkFailure.INSECURE -> R.string.key_error_insecure
                NetworkFailure.OTHER -> R.string.key_error_network
            },
            label
        )
    }

/** The service's own explanation and status, or the underlying cause of an unclassified network failure. */
@Composable
private fun keyErrorDetail(error: LlmException): String? {
    val status = error.statusCode
    val detail = error.detail
    return when {
        error is LlmException.Network ->
            error.message.takeIf { error.failure == NetworkFailure.OTHER }
        status != null && detail != null ->
            stringResource(R.string.key_error_detail, status, detail)
        status != null -> stringResource(R.string.key_error_code, status)
        else -> detail
    }
}

@Composable
private fun ModelField(
    connectionId: String,
    model: String,
    models: List<ModelInfo>,
    server: Boolean,
    onModel: (String) -> Unit
) {
    var text by rememberSaveable(connectionId) { mutableStateOf(model) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            if (it.isNotBlank()) onModel(it.trim())
        },
        label = { Text(stringResource(R.string.default_model)) },
        supportingText = if (models.isEmpty()) {
            {
                Text(stringResource(if (server) R.string.model_needed else R.string.model_help))
            }
        } else {
            null
        },
        singleLine = true,
        isError = text.isBlank(),
        modifier = Modifier.fillMaxWidth()
    )
    if (models.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (info in models) {
                FilterChip(
                    selected = text == info.id,
                    onClick = {
                        text = info.id
                        onModel(info.id)
                    },
                    label = { Text(info.displayName) }
                )
            }
        }
    }
}

/**
 * Asks for a server's name and address. [onConfirm] gets a callback that reports null when the change was made, or
 * why it was refused, which the dialog then shows.
 */
@Composable
private fun ServerDialog(
    title: String,
    initialName: String,
    initialEndpoint: String,
    showPresets: Boolean,
    onConfirm: (String, String, (ConnectionProblem?) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    var endpoint by rememberSaveable { mutableStateOf(initialEndpoint) }
    var problem by remember { mutableStateOf<ConnectionProblem?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (showPresets) {
                    HelpText(stringResource(R.string.add_server_help))
                    for ((heading, presets) in listOf(
                        R.string.hosted_presets to HOSTED_PRESETS,
                        R.string.local_presets to LOCAL_PRESETS
                    )) {
                        Text(stringResource(heading), style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (preset in presets) {
                                SuggestionChip(
                                    onClick = {
                                        name = preset.name
                                        endpoint = preset.endpoint
                                        problem = null
                                    },
                                    label = { Text(preset.name) }
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        problem = null
                    },
                    label = { Text(stringResource(R.string.server_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = {
                        endpoint = it
                        problem = null
                    },
                    label = { Text(stringResource(R.string.server_address)) },
                    supportingText = { Text(stringResource(R.string.server_address_help)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                problem?.let {
                    Text(
                        connectionProblemMessage(it),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name, endpoint) { problem = it } },
                enabled = name.isNotBlank() && endpoint.isNotBlank()
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun connectionProblemMessage(problem: ConnectionProblem): String = when (problem) {
    ConnectionProblem.NAME_MISSING -> stringResource(R.string.server_name_missing)
    ConnectionProblem.NAME_TOO_LONG ->
        pluralStringResource(
            R.plurals.server_name_too_long,
            Connection.MAX_NAME_LENGTH,
            Connection.MAX_NAME_LENGTH
        )
    ConnectionProblem.NAME_TAKEN -> stringResource(R.string.server_name_taken)
    ConnectionProblem.BAD_ADDRESS -> stringResource(R.string.server_address_invalid)
    ConnectionProblem.FIXED, ConnectionProblem.UNKNOWN ->
        stringResource(R.string.server_change_failed)
}

@Composable
private fun NumberField(label: String, value: Int, range: IntRange, onValue: (Int) -> Unit) {
    var text by rememberSaveable { mutableStateOf(value.toString()) }
    val valid = text.toIntOrNull()?.let { it in range } == true
    OutlinedTextField(
        value = text,
        onValueChange = { input ->
            text = input.filter(Char::isDigit)
            text.toIntOrNull()?.takeIf { it in range }?.let(onValue)
        },
        label = { Text(label) },
        supportingText = { Text(stringResource(R.string.range, range.first, range.last)) },
        isError = !valid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth()
    )
}

@Preview(showBackground = true, heightDp = 1600)
@Composable
private fun SettingsScreenPreview() {
    val settings = Settings()
        .withKeyHint("anthropic", "sk-ant-x9Qa")
        .addingServer("Ollama", "http://192.168.1.20:11434/v1", id = "local")
    TransmogrifierTheme {
        SettingsScreen(
            SettingsUiState(
                settings = settings,
                keyTests = mapOf("anthropic" to KeyTest.Passed(3)),
                models = mapOf(
                    "anthropic" to listOf(
                        ModelInfo("claude-opus-5-5", "Claude Opus 5.5"),
                        ModelInfo("claude-sonnet-5-5", "Claude Sonnet 5.5")
                    )
                )
            ),
            onBack = {},
            connectionActions = ConnectionActions(),
            onEffort = {},
            onMaxToolIterations = {},
            onMaxOutputTokens = {},
            onAppInstructions = {},
            onAllowAppNetwork = {}
        )
    }
}
