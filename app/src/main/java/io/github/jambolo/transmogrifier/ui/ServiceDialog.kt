package io.github.jambolo.transmogrifier.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.jambolo.transmogrifier.R
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.settings.Connection
import io.github.jambolo.transmogrifier.settings.Settings

/**
 * Moves an app named [name] to another of the ready connections, or another model. It starts with the app's own
 * connection and [model] when that connection is ready, and warns that a different provider resets the conversation.
 * With no service ready, it offers [onOpenSettings] instead.
 */
@Composable
fun ServiceDialog(
    name: String,
    provider: ProviderId,
    connection: String?,
    model: String,
    settings: Settings,
    onConfirm: (Connection, String) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val ready = settings.readyConnections
    val current = settings.connectionFor(provider, connection)?.takeIf { it in ready }
    var selectedId by rememberSaveable {
        mutableStateOf((current ?: ready.firstOrNull())?.id)
    }
    val selected = ready.find { it.id == selectedId }
    var chosenModel by rememberSaveable {
        mutableStateOf(if (current != null) model else selected?.effectiveModel.orEmpty())
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.change_service_title, name)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (selected == null) {
                    Text(stringResource(R.string.change_service_none))
                } else {
                    Text(stringResource(R.string.change_service_body))
                    ServiceFields(
                        ready,
                        selected,
                        chosenModel,
                        onSelect = { selectedId = it.id },
                        onModel = { chosenModel = it }
                    )
                    if (selected.protocol != provider) {
                        Text(
                            stringResource(R.string.change_service_resets),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (selected == null) {
                TextButton(onClick = onOpenSettings) {
                    Text(stringResource(R.string.open_settings))
                }
            } else {
                TextButton(
                    onClick = { onConfirm(selected, chosenModel.trim()) },
                    enabled = chosenModel.isNotBlank()
                ) { Text(stringResource(R.string.save)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}
