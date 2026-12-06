package io.github.jambolo.transmogrifier.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import io.github.jambolo.transmogrifier.llm.Effort
import io.github.jambolo.transmogrifier.llm.ProviderId
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** On-disk form of [Settings]; API keys are stored only as [SecretCipher] output, by connection ID. */
@Serializable
internal data class StoredSettings(
    /** Null in settings saved before connections, which [migrated] converts. */
    val connections: List<Connection>? = null,
    val lastConnection: String = "",
    val effort: Effort = Effort.HIGH,
    val maxToolIterations: Int = 30,
    val maxOutputTokens: Int = 64_000,
    val appInstructions: String = "",
    val allowAppNetwork: Boolean = false,
    val keys: Map<String, String> = emptyMap(),
    // Before connections: one provider for new apps, and a model, key, and hint per provider.
    val defaultProvider: ProviderId? = null,
    val defaultModels: Map<ProviderId, String> = emptyMap(),
    val encryptedKeys: Map<ProviderId, String> = emptyMap(),
    val keyHints: Map<ProviderId, String> = emptyMap()
) {
    /** These settings in the current form: each provider's key, hint, and model move to its built-in connection. */
    fun migrated(): StoredSettings {
        if (connections != null) return this
        val builtIn = Connection.BUILT_IN.toMap()
        return StoredSettings(
            connections = Connection.BUILT_IN.map { (protocol, _) ->
                Connection.builtIn(protocol).copy(
                    model = defaultModels[protocol].orEmpty(),
                    keyHint = keyHints[protocol]
                )
            },
            lastConnection = defaultProvider?.let { builtIn[it] }.orEmpty(),
            effort = effort,
            maxToolIterations = maxToolIterations,
            maxOutputTokens = maxOutputTokens,
            appInstructions = appInstructions,
            allowAppNetwork = allowAppNetwork,
            keys = encryptedKeys.mapNotNull { (provider, key) ->
                builtIn[provider]?.let { it to key }
            }.toMap()
        )
    }

    fun toSettings() = Settings(
        connections ?: Settings.defaultConnections(),
        lastConnection,
        effort,
        maxToolIterations,
        maxOutputTokens,
        appInstructions,
        allowAppNetwork
    ).normalized()

    /** These settings with [settings] in place of everything but the keys. */
    fun with(settings: Settings) = copy(
        connections = settings.connections,
        lastConnection = settings.lastConnection,
        effort = settings.effort,
        maxToolIterations = settings.maxToolIterations,
        maxOutputTokens = settings.maxOutputTokens,
        appInstructions = settings.appInstructions,
        allowAppNetwork = settings.allowAppNetwork
    )
}

private object StoredSettingsSerializer : Serializer<StoredSettings> {
    private val json = Json { ignoreUnknownKeys = true }

    override val defaultValue = StoredSettings()

    override suspend fun readFrom(input: InputStream): StoredSettings = try {
        json.decodeFromString(StoredSettings.serializer(), input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable settings", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Unreadable settings", e)
    }

    override suspend fun writeTo(t: StoredSettings, output: OutputStream) =
        output.write(json.encodeToString(StoredSettings.serializer(), t).encodeToByteArray())
}

class DataStoreSettingsRepository internal constructor(
    private val store: DataStore<StoredSettings>,
    private val cipher: SecretCipher
) : SettingsRepository {
    constructor(file: File, cipher: SecretCipher) : this(
        DataStoreFactory.create(StoredSettingsSerializer, produceFile = { file }),
        cipher
    )

    override val settings: Flow<Settings> = store.data.map { it.migrated().toSettings() }

    override suspend fun update(transform: (Settings) -> Settings) {
        edit { settings ->
            transform(settings).copy(connections = settings.connections).normalized()
        }
    }

    override suspend fun addServer(name: String, endpoint: String): Connection {
        var added: Connection? = null
        edit { settings ->
            settings.addingServer(name, endpoint).also { added = it.connections.last() }
        }
        return added!!
    }

    override suspend fun editConnection(
        id: String,
        name: String?,
        endpoint: String?,
        model: String?
    ) = edit { it.editingConnection(id, name, endpoint, model) }

    override suspend fun removeServer(id: String) {
        store.updateData { stored ->
            val current = stored.migrated()
            current.with(current.toSettings().removingServer(id)).copy(keys = current.keys - id)
        }
    }

    override suspend fun setApiKey(connection: String, key: String?) {
        val encrypted = key?.let(cipher::encrypt)
        store.updateData { stored ->
            val current = stored.migrated()
            val settings = current.toSettings()
            if (settings.connection(connection) == null) {
                throw ConnectionException(ConnectionProblem.UNKNOWN)
            }
            current.with(settings.withKeyHint(connection, key)).copy(
                keys = if (encrypted == null) {
                    current.keys - connection
                } else {
                    current.keys + (connection to encrypted)
                }
            )
        }
    }

    override suspend fun apiKey(connection: String): String? {
        val encrypted = store.data.first().migrated().keys[connection] ?: return null
        return try {
            cipher.decrypt(encrypted)
        } catch (_: GeneralSecurityException) {
            // The Keystore key is gone (e.g. lock screen reset); the user has to enter the key again.
            setApiKey(connection, null)
            null
        }
    }

    private suspend fun edit(transform: (Settings) -> Settings) {
        store.updateData { stored ->
            val current = stored.migrated()
            current.with(transform(current.toSettings()))
        }
    }
}
