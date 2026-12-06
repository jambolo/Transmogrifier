package io.github.jambolo.transmogrifier.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.jambolo.transmogrifier.R
import io.github.jambolo.transmogrifier.settings.Connection

/**
 * Chooses one of [connections], shown only when there is more than one, and a model. Choosing a connection resets the
 * model to that connection's model for new apps.
 */
@Composable
fun ServiceFields(
    connections: List<Connection>,
    selected: Connection,
    model: String,
    onSelect: (Connection) -> Unit,
    onModel: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (connections.size > 1) {
            Text(stringResource(R.string.ai_service), style = MaterialTheme.typography.labelLarge)
            Column(Modifier.selectableGroup()) {
                for (connection in connections) {
                    val isSelected = connection.id == selected.id
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = {
                                    onSelect(connection)
                                    onModel(connection.effectiveModel)
                                }
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = isSelected, onClick = null)
                        Text(connectionLabel(connection), Modifier.padding(start = 12.dp))
                    }
                }
            }
        }
        OutlinedTextField(
            value = model,
            onValueChange = onModel,
            label = { Text(stringResource(R.string.model)) },
            singleLine = true,
            isError = model.isBlank(),
            modifier = Modifier.fillMaxWidth()
        )
    }
}
