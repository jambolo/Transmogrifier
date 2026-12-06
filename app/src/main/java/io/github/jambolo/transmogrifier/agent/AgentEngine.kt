package io.github.jambolo.transmogrifier.agent

import io.github.jambolo.transmogrifier.llm.LlmException
import io.github.jambolo.transmogrifier.llm.LlmProvider
import io.github.jambolo.transmogrifier.llm.ProviderHistory
import io.github.jambolo.transmogrifier.llm.StopReason
import io.github.jambolo.transmogrifier.llm.ToolResult
import io.github.jambolo.transmogrifier.llm.TurnEvent
import io.github.jambolo.transmogrifier.llm.TurnInput
import io.github.jambolo.transmogrifier.llm.TurnRequest
import io.github.jambolo.transmogrifier.project.Conversation
import io.github.jambolo.transmogrifier.project.NoticeKind
import io.github.jambolo.transmogrifier.project.ProjectId
import io.github.jambolo.transmogrifier.project.ProjectStore
import io.github.jambolo.transmogrifier.project.TranscriptEntry
import io.github.jambolo.transmogrifier.settings.Connection
import io.github.jambolo.transmogrifier.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/**
 * The generation loop: streams a turn, runs the tool calls against the project's workspace, sends all results back
 * in one message, and repeats until the model ends its turn, a limit is hit, or the collector is cancelled.
 *
 * The conversation is saved before every turn with the input about to be sent as `pending`, so a stopped or failed
 * generation can resume, and the history only grows by complete turns.
 *
 * [connect] makes the adapter that reaches a connection.
 */
class AgentEngine(
    private val store: ProjectStore,
    private val settingsRepository: SettingsRepository,
    private val connect: (Connection) -> LlmProvider,
    private val retryDelaysSeconds: List<Int> = listOf(2, 5, 15),
    private val systemPrompt: String = AgentPrompt.SYSTEM
) : GenerationEngine {
    override fun generate(
        projectId: ProjectId,
        prompt: String?,
        fixErrors: Boolean
    ): Flow<GenerationEvent> = flow {
        val project = store.project(projectId).first() ?: return@flow
        val settings = settingsRepository.settings.first()
        val connection = settings.connectionFor(project.provider, project.connection)
        val provider = connection?.let(connect) ?: run {
            // The project's connection was removed or saved on another install, or its provider is disabled.
            prompt?.let { store.appendTranscript(projectId, TranscriptEntry.Prompt(it, fixErrors)) }
            store.appendTranscript(
                projectId,
                TranscriptEntry.Notice(NoticeKind.PROVIDER_UNAVAILABLE)
            )
            return@flow
        }
        val stored = store.conversation(projectId)
        var conversation = when {
            stored == null -> Conversation.started(ProviderHistory(project.provider))

            // Started under another major version of the sharing specification, so with another system prompt or
            // tools: its history can't be sent, and only its unsent text carries over.
            stored.specMajorVersion != Conversation.SPEC_MAJOR_VERSION -> {
                // The user didn't ask for this reset, so the notice says why.
                store.resetConversation(projectId, OTHER_VERSION_RESET)
                Conversation.started(
                    ProviderHistory(project.provider),
                    pending = stored.pending?.text?.let { TurnInput(text = it) }
                )
            }

            // A conversation from another provider can't be continued in this provider's format.
            stored.history.provider != project.provider ->
                Conversation.started(ProviderHistory(project.provider))

            else -> stored
        }

        val promptEntry = prompt?.let { TranscriptEntry.Prompt(it, fixErrors) }
        if (promptEntry != null) store.appendTranscript(projectId, promptEntry)
        val text = prompt?.let { if (fixErrors) fixErrorsPrompt(it) else it }
        val pending = conversation.pending
        var input = when {
            pending == null -> text?.let { TurnInput(text = it) } ?: return@flow
            text == null -> pending
            // A new prompt replaces unsent text but must still carry unsent tool results.
            else -> TurnInput(pending.toolResults, text)
        }
        val instructions = settings.appInstructions.trim()
        val network = settings.allowAppNetwork
        val workspace = store.workspace(projectId)
        val executor = ToolExecutor(workspace)

        // Results for tool calls being executed when the collector is cancelled.
        var runningCalls = emptyList<TurnEvent.ToolCall>()
        val finishedResults = mutableListOf<ToolResult>()
        try {
            for (iteration in 1..settings.maxToolIterations) {
                conversation = conversation.copy(pending = input)
                store.saveConversation(projectId, conversation)
                // Changed instructions ride on the next user text so the system prompt, and with it the cached
                // prefix and Claude's thinking blocks, never changes.
                val inputText = input.text
                // The network setting is announced the same way; the system prompt describes the default (off).
                val sent = if (inputText != null) {
                    var announced = inputText
                    // The system prompt describes no device, so every conversation is told of the phone, as is one
                    // that another implementation told of another device. Added first, so it sits next to the text.
                    if (conversation.formFactor != Conversation.PHONE) {
                        announced = withPhoneFormFactor(announced)
                    }
                    if (instructions != conversation.instructions) {
                        announced = withInstructions(instructions, announced)
                    }
                    if (network != conversation.network) announced = withNetwork(network, announced)
                    // So is the app's name, which also covers renames and existing conversations.
                    if (project.name != conversation.appName) {
                        announced = withAppName(project.name, announced)
                    }
                    input.copy(text = announced)
                } else {
                    input
                }
                val request = TurnRequest(
                    project.model,
                    settings.effort,
                    settings.maxOutputTokens,
                    systemPrompt,
                    AgentPrompt.TOOLS,
                    conversation.history,
                    sent
                )
                val turn = runTurnWithRetries(provider, request)
                // A turn refused before any output leaves the history, and so the instructions, unchanged.
                val appended = turn.completed.history.items.size > conversation.history.items.size
                val delivered = inputText != null && appended
                // A copy, so fields this version doesn't know stay with the conversation.
                conversation = conversation.copy(
                    history = turn.completed.history,
                    pending = null,
                    instructions = if (delivered) instructions else conversation.instructions,
                    network = if (delivered) network else conversation.network,
                    appName = if (delivered) project.name else conversation.appName,
                    formFactor = if (delivered) Conversation.PHONE else conversation.formFactor
                )
                store.saveConversation(projectId, conversation)
                if (turn.text.isNotBlank()) {
                    store.appendTranscript(projectId, TranscriptEntry.Reply(turn.text.trim()))
                }
                val usage = turn.completed.usage
                store.appendTranscript(
                    projectId,
                    TranscriptEntry.Usage(
                        usage.inputTokens,
                        usage.outputTokens,
                        usage.cacheReadInputTokens
                    )
                )
                emit(GenerationEvent.TurnPersisted)

                val stop = turn.completed.stopReason
                if (stop == StopReason.PAUSED && turn.toolCalls.isEmpty()) {
                    input = TurnInput(resume = true)
                    continue
                }
                if (turn.toolCalls.isEmpty()) {
                    when (stop) {
                        StopReason.MAX_TOKENS -> notice(projectId, NoticeKind.TRUNCATED)
                        StopReason.REFUSAL -> notice(projectId, NoticeKind.REFUSED)
                        else -> Unit
                    }
                    return@flow
                }
                // Never run tools from a truncated or refused turn: their input may be cut off.
                val results = if (stop == StopReason.MAX_TOKENS || stop == StopReason.REFUSAL) {
                    turn.toolCalls.map {
                        ToolResult(it.callId, notRunReason(stop), isError = true)
                    }
                } else {
                    runningCalls = turn.toolCalls
                    finishedResults.clear()
                    turn.toolCalls.map { call ->
                        emit(GenerationEvent.ToolRunning(call.name, pathOf(call)))
                        executor.execute(call).also { result ->
                            finishedResults += result
                            store.appendTranscript(
                                projectId,
                                TranscriptEntry.Tool(
                                    call.name,
                                    pathOf(call),
                                    result.content.takeIf {
                                        result.isError
                                    }
                                )
                            )
                            emit(GenerationEvent.TurnPersisted)
                        }
                    }.also { runningCalls = emptyList() }
                }
                input = TurnInput(results)
                if (stop == StopReason.REFUSAL) {
                    store.saveConversation(projectId, conversation.copy(pending = input))
                    notice(projectId, NoticeKind.REFUSED)
                    return@flow
                }
            }
            store.saveConversation(projectId, conversation.copy(pending = input))
            notice(projectId, NoticeKind.ITERATION_LIMIT)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                if (runningCalls.isNotEmpty()) {
                    val done = finishedResults.associateBy { it.callId }
                    val results = runningCalls.map {
                        done[it.callId]
                            ?: ToolResult(
                                it.callId,
                                "Stopped by the user before this ran.",
                                isError = true
                            )
                    }
                    store.saveConversation(
                        projectId,
                        conversation.copy(pending = TurnInput(results))
                    )
                }
                notice(projectId, NoticeKind.STOPPED)
            }
            throw e
        } catch (e: LlmException) {
            val kind = if (
                e is LlmException.MissingKey ||
                e is LlmException.InvalidKey ||
                e is LlmException.PermissionDenied
            ) {
                NoticeKind.AUTH_FAILED
            } else {
                NoticeKind.FAILED
            }
            store.appendTranscript(projectId, TranscriptEntry.Notice(kind, e.message))
        }
    }

    private class CompletedTurn(
        val text: String,
        val toolCalls: List<TurnEvent.ToolCall>,
        val completed: TurnEvent.Completed
    )

    /** Streams one turn, retrying retryable failures with backoff. */
    private suspend fun FlowCollector<GenerationEvent>.runTurnWithRetries(
        provider: LlmProvider,
        request: TurnRequest
    ): CompletedTurn {
        var attempt = 0
        while (true) {
            val text = StringBuilder()
            val toolCalls = mutableListOf<TurnEvent.ToolCall>()
            val toolNames = mutableMapOf<String, String>()
            val partialInputs = mutableMapOf<String, StringBuilder>()
            var completed: TurnEvent.Completed? = null
            try {
                provider.runTurn(request).collect { event ->
                    when (event) {
                        is TurnEvent.TextDelta -> {
                            text.append(event.text)
                            emit(GenerationEvent.TextDelta(event.text))
                        }

                        is TurnEvent.ToolCallStarted -> {
                            toolNames[event.callId] = event.name
                            emit(GenerationEvent.ToolRunning(event.name, null))
                        }

                        is TurnEvent.ToolInputDelta -> {
                            // Show the path as soon as it has streamed, ahead of a long file body.
                            val partial = partialInputs.getOrPut(event.callId) { StringBuilder() }
                            val hadPath =
                                ToolExecutor.pathFromPartialInput(partial.toString()) != null
                            partial.append(event.partialJson)
                            val path = ToolExecutor.pathFromPartialInput(partial.toString())
                            val name = toolNames[event.callId]
                            if (!hadPath && path != null && name != null) {
                                emit(GenerationEvent.ToolRunning(name, path))
                            }
                        }

                        is TurnEvent.ToolCall -> toolCalls += event

                        is TurnEvent.Completed -> completed = event
                    }
                }
                val done = completed
                    ?: throw LlmException.Server(IllegalStateException("The response ended early"))
                return CompletedTurn(text.toString(), toolCalls, done)
            } catch (e: LlmException) {
                if (!e.retryable || attempt >= retryDelaysSeconds.size) throw e
                val delaySeconds = retryDelaysSeconds[attempt++]
                emit(GenerationEvent.Retrying(attempt, delaySeconds, e.message.orEmpty()))
                delay(delaySeconds * 1_000L)
            }
        }
    }

    private suspend fun notice(projectId: ProjectId, kind: NoticeKind) =
        store.appendTranscript(projectId, TranscriptEntry.Notice(kind))

    private fun pathOf(call: TurnEvent.ToolCall) = ToolExecutor.pathFromPartialInput(call.inputJson)

    private fun notRunReason(stop: StopReason) = when (stop) {
        StopReason.MAX_TOKENS ->
            "Not run: your output hit the token limit, so this input may be cut off. Write smaller pieces."
        else -> "Not run: the turn was declined."
    }

    private fun fixErrorsPrompt(log: String) =
        "Running the app produced these errors in the browser console. Fix their causes.\n\n$log"

    private fun withAppName(name: String, text: String) =
        "The user named this app \"$name\", replacing any earlier name. Use exactly this name " +
            "wherever the app shows its name, such as the page title and main heading, and " +
            "don't make up another.\n\n$text"

    private companion object {
        /** Shown to the user, and stored in the transcript, which other implementations may also show. */
        const val OTHER_VERSION_RESET =
            "It was started by an earlier or later version of Transmogrifier, which this one can't continue."
    }

    private fun withPhoneFormFactor(text: String) =
        "This app runs on a phone, replacing any earlier note about the device it runs on. " +
            "Design for a touch screen held in portrait: touch-friendly controls at least 44 px " +
            "tall, no hover-only interactions, and layouts that fit the narrow screen width.\n\n$text"

    private fun withNetwork(allowed: Boolean, text: String) = if (allowed) {
        "The user turned on network access for their apps, overriding the system prompt: " +
            "the app may now fetch data over https (fetch, XMLHttpRequest, WebSocket) and " +
            "show images and media from any https URL. Remote scripts, stylesheets, fonts, " +
            "plain http, and form posts are still blocked. The remote server must allow " +
            "cross-origin requests (CORS).\n\n$text"
    } else {
        "The user turned network access for their apps off again. The system prompt applies: " +
            "no network requests.\n\n$text"
    }

    private fun withInstructions(instructions: String, text: String) = if (instructions.isEmpty()) {
        "The user removed their instructions for all of their apps. Earlier ones no longer apply.\n\n$text"
    } else {
        "The user's instructions for all of their apps, replacing any earlier ones:\n" +
            "<instructions>\n$instructions\n</instructions>\n\n$text"
    }
}
