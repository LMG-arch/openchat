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

    fun servers(): List<ServerProfile> = view(SERVERS_KEY, serverSerializer)

    @Synchronized
    fun addServer(profile: ServerProfile): List<ServerProfile> =
        mutate(SERVERS_KEY, serverSerializer) { current ->
            current.filterNot { it.serverId == profile.serverId } + profile
        }

    @Synchronized
    fun removeServer(serverId: String) {
        mutate(SERVERS_KEY, serverSerializer) { current ->
            current.filterNot { it.serverId == serverId }
        }
    }

    fun accounts(): List<AccountSummary> = view(ACCOUNTS_KEY, accountSerializer)

    @Synchronized
    fun addAccount(account: AccountSummary): List<AccountSummary> =
        mutate(ACCOUNTS_KEY, accountSerializer) { current ->
            current.filterNot { it.key == account.key } + account
        }

    @Synchronized
    fun removeAccount(key: ServerAccountKey) {
        mutate(ACCOUNTS_KEY, accountSerializer) { current ->
            current.filterNot { it.key == key }
        }
    }

    /**
     * Keys whose persisted JSON cannot be decoded right now. Diagnostics only:
     * the views above still render an empty list so a corrupt index cannot
     * crash the switcher.
     */
    fun unreadableKeys(): Set<String> = buildSet {
        if (read(SERVERS_KEY, serverSerializer) is RegistryRead.Unreadable) add(SERVERS_KEY)
        if (read(ACCOUNTS_KEY, accountSerializer) is RegistryRead.Unreadable) add(ACCOUNTS_KEY)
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

    /**
     * Distinguish "no index yet" from "index is present but unreadable"
     * (D-A-409, same family as D-A-350 / D-A-403). Collapsing the second case
     * into an empty list used to make the next mutation write a list built on
     * top of that emptiness, permanently erasing every other server/account
     * entry after a single corrupt byte.
     */
    internal sealed interface RegistryRead<out T> {
        data object Missing : RegistryRead<Nothing>
        data class Loaded<T>(val value: List<T>) : RegistryRead<T>
        data object Unreadable : RegistryRead<Nothing>
    }

    private fun <T> read(
        key: String,
        serializer: kotlinx.serialization.KSerializer<List<T>>,
    ): RegistryRead<T> {
        val raw = backing.getString(appPrefix + key) ?: return RegistryRead.Missing
        return runCatching { RegistryRead.Loaded(json.decodeFromString(serializer, raw)) }
            .getOrElse { RegistryRead.Unreadable }
    }

    private fun <T> view(
        key: String,
        serializer: kotlinx.serialization.KSerializer<List<T>>,
    ): List<T> = when (val loaded = read(key, serializer)) {
        is RegistryRead.Loaded -> loaded.value
        RegistryRead.Missing, RegistryRead.Unreadable -> emptyList()
    }

    /**
     * Apply [transform] and persist it. An unreadable index is left byte-for-byte
     * untouched: overwriting it with a list derived from "empty" would destroy
     * entries that are merely unparsable right now (D-A-409).
     */
    private fun <T> mutate(
        key: String,
        serializer: kotlinx.serialization.KSerializer<List<T>>,
        transform: (List<T>) -> List<T>,
    ): List<T> = when (val loaded = read(key, serializer)) {
        is RegistryRead.Loaded -> transform(loaded.value).also { write(key, serializer, it) }
        RegistryRead.Missing -> transform(emptyList()).also { write(key, serializer, it) }
        RegistryRead.Unreadable -> emptyList()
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
