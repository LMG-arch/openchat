package openchat.client.android.data

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Server and account index. This is deliberately *metadata only*: it answers
 * "which servers / accounts exist" so the switcher can render while signed
 * out. It never holds message, profile or draft content, which is account
 * scoped by [AccountScopedStore].
 */
class Registry(
    private val backing: KeyValueStore,
    private val appPrefix: String = "openchat.",
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val serverSerializer = ListSerializer(ServerProfile.serializer())
    private val accountSerializer = ListSerializer(AccountSummary.serializer())

    fun servers(): List<ServerProfile> = read(SERVERS_KEY, serverSerializer)

    fun addServer(profile: ServerProfile): List<ServerProfile> {
        val next = servers().filterNot { it.serverId == profile.serverId } + profile
        write(SERVERS_KEY, serverSerializer, next)
        return next
    }

    fun removeServer(serverId: String) {
        write(SERVERS_KEY, serverSerializer, servers().filterNot { it.serverId == serverId })
    }

    fun accounts(): List<AccountSummary> = read(ACCOUNTS_KEY, accountSerializer)

    fun addAccount(account: AccountSummary): List<AccountSummary> {
        val next = accounts().filterNot { it.key == account.key } + account
        write(ACCOUNTS_KEY, accountSerializer, next)
        return next
    }

    fun removeAccount(key: ServerAccountKey) {
        write(ACCOUNTS_KEY, accountSerializer, accounts().filterNot { it.key == key })
    }

    fun find(key: ServerAccountKey): AccountSummary? = accounts().firstOrNull { it.key == key }

    /** Last active account, used to restore the session after process restart. */
    fun lastActive(): ServerAccountKey? {
        val raw = backing.getString(appPrefix + LAST_ACTIVE_KEY) ?: return null
        return runCatching { json.decodeFromString(ServerAccountKey.serializer(), raw) }.getOrNull()
    }

    fun setLastActive(key: ServerAccountKey) {
        // Index metadata is best effort (D-A-350): a failed commit must not
        // crash the session path; the previous marker simply stays in place.
        backing.putStringBestEffort(
            appPrefix + LAST_ACTIVE_KEY,
            json.encodeToString(ServerAccountKey.serializer(), key),
        )
    }

    fun clearLastActive() {
        backing.removeBestEffort(appPrefix + LAST_ACTIVE_KEY)
    }

    private fun <T> read(key: String, serializer: kotlinx.serialization.KSerializer<List<T>>): List<T> {
        val raw = backing.getString(appPrefix + key) ?: return emptyList()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrElse { emptyList() }
    }

    private fun <T> write(
        key: String,
        serializer: kotlinx.serialization.KSerializer<List<T>>,
        value: List<T>,
    ) {
        // The registry is metadata only, so a failed write degrades to the
        // previously persisted view instead of throwing into Compose
        // (D-A-350); credentials never go through this path.
        backing.putStringBestEffort(appPrefix + key, json.encodeToString(serializer, value))
    }

    private companion object {
        const val SERVERS_KEY = "registry.servers"
        const val ACCOUNTS_KEY = "registry.accounts"
        const val LAST_ACTIVE_KEY = "registry.last_active"
    }
}
