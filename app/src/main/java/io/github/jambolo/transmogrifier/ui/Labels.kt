package io.github.jambolo.transmogrifier.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.jambolo.transmogrifier.R
import io.github.jambolo.transmogrifier.llm.Effort
import io.github.jambolo.transmogrifier.llm.ProviderId
import io.github.jambolo.transmogrifier.settings.Connection

@Composable
fun providerLabel(provider: ProviderId): String = stringResource(
    when (provider) {
        ProviderId.ANTHROPIC -> R.string.provider_anthropic
        ProviderId.OPENAI -> R.string.provider_openai
        ProviderId.GEMINI -> R.string.provider_gemini
        ProviderId.OPENAI_COMPATIBLE -> R.string.provider_openai_compatible
    }
)

/** The company that issues the provider's API keys and bills for them. */
@Composable
fun providerKeySource(provider: ProviderId): String = stringResource(
    when (provider) {
        ProviderId.ANTHROPIC -> R.string.key_source_anthropic
        ProviderId.OPENAI -> R.string.key_source_openai
        ProviderId.GEMINI -> R.string.key_source_gemini
        ProviderId.OPENAI_COMPATIBLE -> R.string.key_source_server
    }
)

/** A built-in connection is named after its provider; a server by the user. */
@Composable
fun connectionLabel(connection: Connection): String =
    connection.name.ifEmpty { providerLabel(connection.protocol) }

/** The name of the service a project uses: its connection's, when it is set up here, or its provider's. */
@Composable
fun serviceLabel(provider: ProviderId, connection: Connection?): String =
    connection?.let { connectionLabel(it) } ?: providerLabel(provider)

@Composable
fun effortLabel(effort: Effort): String = stringResource(
    when (effort) {
        Effort.LOW -> R.string.effort_low
        Effort.MEDIUM -> R.string.effort_medium
        Effort.HIGH -> R.string.effort_high
        Effort.XHIGH -> R.string.effort_xhigh
        Effort.MAX -> R.string.effort_max
    }
)

/** Activity-log line for a tool call, in progress ([running]) or finished. */
@Composable
fun toolLabel(name: String, path: String?, running: Boolean): String {
    // A file tool's path streams in after its name.
    val awaitingPath = running && path == null && name != "list_files"
    if (awaitingPath) return stringResource(R.string.tool_preparing)
    val target = path.orEmpty()
    return when (name) {
        "list_files" ->
            stringResource(if (running) R.string.tool_listing else R.string.tool_listed)

        "read_file" ->
            stringResource(if (running) R.string.tool_reading else R.string.tool_read, target)

        "write_file" ->
            stringResource(if (running) R.string.tool_writing else R.string.tool_wrote, target)

        "edit_file" ->
            stringResource(if (running) R.string.tool_editing else R.string.tool_edited, target)

        "delete_file" ->
            stringResource(if (running) R.string.tool_deleting else R.string.tool_deleted, target)

        else -> listOfNotNull(name, path).joinToString(" ")
    }
}
