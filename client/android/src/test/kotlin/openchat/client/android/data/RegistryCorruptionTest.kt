package openchat.client.android.data

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

/**
 * D-A-409 (terminal-quality hardening, same family as D-A-350 / D-A-403).
 *
 * `Registry` used to decode a failed list read as an empty list. The next
 * mutation then built its result from that emptiness and wrote it back, so one
 * corrupt byte in `registry.servers` / `registry.accounts` permanently erased
 * every other entry. Mutations must now fail closed: an unreadable index is
 * left byte-for-byte untouched, while a missing index and a valid index keep
 * working exactly as before.
 */
class RegistryCorruptionTest {
    private val json = Json
    private val store = InMemoryKeyValueStore()
    private val registry = Registry(store)

    private val serversKey = "openchat.registry.servers"
    private val accountsKey = "openchat.registry.accounts"

    private val alpha = ServerProfile("srv-alpha", "Alpha", "https://alpha.test")
    private val beta = ServerProfile("srv-beta", "Beta", "https://beta.test")
    private val alice = AccountSummary(ServerAccountKey("srv-alpha", "acc-alice"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey("srv-alpha", "acc-bob"), "Bob", "bob")

    private val corrupt = "[{\"serverId\":\"srv-alpha\",\"displayName\":\"Alp"

    @Test
    fun `addServer never overwrites an unreadable server index`() {
        store.putString(serversKey, corrupt)

        val result = registry.addServer(beta)

        result shouldBe emptyList()
        store.getString(serversKey) shouldBe corrupt
        // The view stays empty rather than showing a fabricated list.
        registry.servers() shouldBe emptyList()
    }

    @Test
    fun `removeServer never overwrites an unreadable server index`() {
        store.putString(serversKey, corrupt)

        registry.removeServer(alpha.serverId)

        store.getString(serversKey) shouldBe corrupt
    }

    @Test
    fun `addAccount never overwrites an unreadable account index`() {
        store.putString(accountsKey, "{not a list")

        val result = registry.addAccount(bob)

        result shouldBe emptyList()
        store.getString(accountsKey) shouldBe "{not a list"
        registry.accounts() shouldBe emptyList()
    }

    @Test
    fun `removeAccount never overwrites an unreadable account index`() {
        store.putString(accountsKey, "{not a list")

        registry.removeAccount(alice.key)

        store.getString(accountsKey) shouldBe "{not a list"
    }

    @Test
    fun `a corrupt server index does not block the account index`() {
        store.putString(serversKey, corrupt)

        registry.addAccount(alice)

        registry.accounts() shouldContainExactly listOf(alice)
        store.getString(serversKey) shouldBe corrupt
    }

    @Test
    fun `a missing index still starts from empty and persists the first entry`() {
        registry.addServer(alpha)

        registry.servers() shouldContainExactly listOf(alpha)
        store.getString(serversKey) shouldBe
            json.encodeToString(ListSerializer(ServerProfile.serializer()), listOf(alpha))
    }

    @Test
    fun `a valid index still merges and replaces by identity`() {
        store.putString(
            serversKey,
            json.encodeToString(ListSerializer(ServerProfile.serializer()), listOf(alpha)),
        )

        registry.addServer(beta)
        registry.addServer(alpha.copy(displayName = "Alpha renamed"))

        registry.servers() shouldContainExactly listOf(
            beta,
            alpha.copy(displayName = "Alpha renamed"),
        )
    }

    @Test
    fun `unreadableKeys names only the corrupt indexes`() {
        registry.addServer(alpha)
        store.putString(accountsKey, "[] trailing")

        registry.unreadableKeys() shouldBe setOf("registry.accounts")
    }
}
