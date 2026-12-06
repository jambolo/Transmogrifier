package io.github.jambolo.transmogrifier.settings

import io.github.jambolo.transmogrifier.llm.Effort
import io.github.jambolo.transmogrifier.llm.ProviderId
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

/**
 * One AI service the user can make apps with: a provider, and what it takes to reach it. Claude, ChatGPT, and Gemini
 * have one built-in connection each, with a fixed [id]; a provider that [ProviderId.usesEndpoint] can have any number,
 * which the user adds.
 */
@Serializable
data class Connection(
    val id: String,
    /** The user's name for a server; empty for a built-in connection, which is named after its provider. */
    val name: String = "",
    val protocol: ProviderId,
    /** The base address that request paths are appended to, for a provider that [ProviderId.usesEndpoint]. */
    val endpoint: String? = null,
    /** The user's choice of model for new apps; empty to use [ProviderId.defaultModel]. */
    val model: String = "",
    /** Last four characters of the saved key, for display. Keys never leave `settings` and `llm`. */
    val keyHint: String? = null
) {
    /** Whether this is the one fixed connection of its provider, which a project needn't name. */
    val isBuiltIn: Boolean get() = BUILT_IN.any { it.second == id }

    /** The ID a project records for the connection: none for a built-in one, which the provider identifies. */
    val reference: String? get() = id.takeUnless { isBuiltIn }

    /** The model for new apps: the user's choice, or the provider's default. */
    val effectiveModel: String get() = model.ifEmpty { protocol.defaultModel }

    /** Whether new apps can use the connection: it has a key, or an address and a model. */
    val isReady: Boolean
        get() = if (protocol.usesEndpoint) {
            endpoint != null && effectiveModel.isNotEmpty()
        } else {
            keyHint != null
        }

    companion object {
        /**
         * The providers with one fixed connection each, and that connection's ID. The IDs also name the saved keys, and
         * other implementations share them, so they must never change.
         */
        val BUILT_IN = listOf(
            ProviderId.ANTHROPIC to "anthropic",
            ProviderId.OPENAI to "openai",
            ProviderId.GEMINI to "gemini"
        )

        const val MAX_NAME_LENGTH = 60

        fun builtIn(protocol: ProviderId): Connection =
            Connection(BUILT_IN.first { it.first == protocol }.second, protocol = protocol)
    }
}

/** Why a change to a connection was refused; the UI explains each. */
enum class ConnectionProblem {
    NAME_MISSING,
    NAME_TOO_LONG,
    NAME_TAKEN,
    BAD_ADDRESS,

    /** A built-in connection's name and address can't be changed, and it can't be removed. */
    FIXED,
    UNKNOWN
}

class ConnectionException(val problem: ConnectionProblem) : IllegalArgumentException(problem.name)

data class Settings(
    /** The built-in connections of enabled providers, then the user's servers in the order they were added. */
    val connections: List<Connection> = defaultConnections(),
    /** The connection the last new app used, which the next one starts with. */
    val lastConnection: String = "",
    val effort: Effort = Effort.HIGH,
    val maxToolIterations: Int = 30,
    val maxOutputTokens: Int = 64_000,
    /** The user's standing instructions for every app; blank for none. */
    val appInstructions: String = "",
    /** Whether a running app may make https requests to other sites. */
    val allowAppNetwork: Boolean = false
) {
    /** The connections the app offers: those of enabled providers. */
    val usableConnections: List<Connection> get() = connections.filter { it.protocol.enabled }

    val readyConnections: List<Connection> get() = usableConnections.filter { it.isReady }

    fun connection(id: String): Connection? = usableConnections.find { it.id == id }

    /**
     * The connection a project uses. A project names its connection only when its provider can have several; one that
     * names none uses the provider's only connection. A name on a project whose provider has a single connection is
     * ignored, as the sharing specification requires. Null when the connection was removed, the project came from an
     * install with other connections, or the provider is disabled.
     */
    fun connectionFor(provider: ProviderId, connection: String?): Connection? {
        val candidates = usableConnections.filter { it.protocol == provider }
        val id = connection?.takeIf { provider.usesEndpoint }
        return if (id != null) {
            candidates.find { it.id == id }
        } else {
            candidates.singleOrNull()
        }
    }

    /** The connection a new app starts with: the last one used. */
    val newAppConnection: Connection
        get() = connection(lastConnection) ?: usableConnections.first()

    /**
     * Every built-in connection of an enabled provider exists exactly once and comes first; the rest are servers with
     * their own IDs. New apps never start with a service the user can't use when there is one they can.
     */
    fun normalized(): Settings {
        val builtIn = Connection.BUILT_IN.filter { it.first.enabled }.map { (protocol, id) ->
            val found = connections.find { it.id == id }
            Connection.builtIn(protocol).copy(
                model = found?.model.orEmpty(),
                keyHint = found?.keyHint
            )
        }
        val seen = builtIn.map { it.id }.toMutableSet()
        val servers = connections.filter {
            it.protocol.usesEndpoint && it.id.isNotEmpty() && seen.add(it.id)
        }
        val all = (builtIn + servers).map {
            it.copy(name = it.name.trim(), model = it.model.trim())
        }
        val normalized = copy(connections = all)
        val last = normalized.connection(lastConnection)?.takeIf { it.isReady }
            ?: normalized.readyConnections.firstOrNull()
            ?: normalized.usableConnections.first()
        return normalized.copy(lastConnection = last.id)
    }

    /**
     * Adds a server at [endpoint], the base address that request paths are appended to, such as
     * `http://192.168.1.20:11434/v1`. The new connection is the last in [connections].
     *
     * @throws ConnectionException if the name or address is unusable.
     */
    fun addingServer(
        name: String,
        endpoint: String,
        id: String = UUID.randomUUID().toString()
    ): Settings {
        val connection = Connection(
            id,
            checkedName(null, name),
            ProviderId.OPENAI_COMPATIBLE,
            checkedEndpoint(endpoint)
        )
        return copy(connections = connections + connection).normalized()
    }

    /**
     * Changes a connection's model, or a server's name or address; a null argument is left as it is.
     *
     * @throws ConnectionException if the change is unusable.
     */
    fun editingConnection(
        id: String,
        name: String? = null,
        endpoint: String? = null,
        model: String? = null
    ): Settings {
        val connection = connection(id) ?: throw ConnectionException(ConnectionProblem.UNKNOWN)
        if ((name != null || endpoint != null) && connection.isBuiltIn) {
            throw ConnectionException(ConnectionProblem.FIXED)
        }
        val changed = connection.copy(
            name = name?.let { checkedName(id, it) } ?: connection.name,
            endpoint = endpoint?.let(::checkedEndpoint) ?: connection.endpoint,
            model = model ?: connection.model
        )
        return copy(connections = connections.map { if (it.id == id) changed else it }).normalized()
    }

    /**
     * Forgets a server. Apps made with it keep its ID and need another connection.
     *
     * @throws ConnectionException for a built-in connection.
     */
    fun removingServer(id: String): Settings {
        val connection = connection(id) ?: throw ConnectionException(ConnectionProblem.UNKNOWN)
        if (connection.isBuiltIn) throw ConnectionException(ConnectionProblem.FIXED)
        return copy(connections = connections.filter { it.id != id }).normalized()
    }

    /** Records the last four characters of the key saved for connection [id], or that none is saved. */
    fun withKeyHint(id: String, key: String?): Settings = copy(
        connections = connections.map {
            if (it.id == id) it.copy(keyHint = key?.takeLast(4)) else it
        }
    ).normalized()

    /** A server's name, trimmed, if it is usable and no other connection than [id] has it. */
    private fun checkedName(id: String?, name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw ConnectionException(ConnectionProblem.NAME_MISSING)
        if (trimmed.length > Connection.MAX_NAME_LENGTH) {
            throw ConnectionException(ConnectionProblem.NAME_TOO_LONG)
        }
        val taken = connections.any {
            it.id != id && it.name.equals(trimmed, ignoreCase = true)
        }
        if (taken) throw ConnectionException(ConnectionProblem.NAME_TAKEN)
        return trimmed
    }

    companion object {
        const val MAX_APP_INSTRUCTIONS_LENGTH = 4_000

        fun defaultConnections(): List<Connection> =
            Connection.BUILT_IN.filter { it.first.enabled }.map { Connection.builtIn(it.first) }

        /** A server address without its trailing slash, if it is a web address. */
        private fun checkedEndpoint(endpoint: String): String {
            val trimmed = endpoint.trim()
            val uri = try {
                URI(trimmed)
            } catch (_: URISyntaxException) {
                null
            }
            if (uri?.scheme?.lowercase() !in setOf("http", "https") || uri?.host.isNullOrEmpty()) {
                throw ConnectionException(ConnectionProblem.BAD_ADDRESS)
            }
            return trimmed.trimEnd('/')
        }
    }
}

/**
 * The user's settings and API keys. Keys are saved per connection ID and never leave `settings` and `llm`; changes to
 * connections go through their own methods, which throw [ConnectionException] when a change is unusable.
 */
interface SettingsRepository {
    val settings: Flow<Settings>

    /** Changes everything except the connections, which have their own methods. */
    suspend fun update(transform: (Settings) -> Settings)

    /** Adds a server and returns its connection. */
    suspend fun addServer(name: String, endpoint: String): Connection

    suspend fun editConnection(
        id: String,
        name: String? = null,
        endpoint: String? = null,
        model: String? = null
    )

    /** Forgets a server and its key. */
    suspend fun removeServer(id: String)

    /** Saves [key] for the connection, or removes the saved key when it is null. */
    suspend fun setApiKey(connection: String, key: String?)

    suspend fun apiKey(connection: String): String?
}

class FakeSettingsRepository(initial: Settings = Settings()) : SettingsRepository {
    private val state = MutableStateFlow(initial.normalized())
    private val keys = MutableStateFlow<Map<String, String>>(emptyMap())

    override val settings: Flow<Settings> = state

    override suspend fun update(transform: (Settings) -> Settings) = state.update {
        transform(it).copy(connections = it.connections).normalized()
    }

    override suspend fun addServer(name: String, endpoint: String): Connection {
        var added: Connection? = null
        state.update { settings ->
            settings.addingServer(name, endpoint).also { added = it.connections.last() }
        }
        return added!!
    }

    override suspend fun editConnection(
        id: String,
        name: String?,
        endpoint: String?,
        model: String?
    ) = state.update { it.editingConnection(id, name, endpoint, model) }

    override suspend fun removeServer(id: String) {
        state.update { it.removingServer(id) }
        keys.update { it - id }
    }

    override suspend fun setApiKey(connection: String, key: String?) {
        keys.update { if (key == null) it - connection else it + (connection to key) }
        state.update { it.withKeyHint(connection, key) }
    }

    override suspend fun apiKey(connection: String): String? = keys.value[connection]
}
