package openchat.client.android.data

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * D-A-343 / code review BLOCKER-2: sign-out must wipe a whole account
 * namespace in one operation, and credential writes must be synchronous.
 *
 * The process-death half is enforced by [SharedPreferencesKeyValueStore] using
 * `commit()` (see source); these tests pin the store contract that makes an
 * atomic wipe possible: a single `removeAll(prefix)` call, never one
 * `remove(key)` per entry.
 */
class CredentialDurabilityTest {
    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://10.0.2.2:8080")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C0C0C0C0C0C0C0C0C0C"), "Bob", "bob")

    @Test
    fun `removeAll drops exactly the matching prefix`() {
        val store = InMemoryKeyValueStore()
        store.putString("openchat.a.session.device", "alice")
        store.putString("openchat.a.draft.profile", "alice-draft")
        store.putString("openchat.b.session.device", "bob")

        store.removeAll("openchat.a.")

        store.getString("openchat.a.session.device") shouldBe null
        store.getString("openchat.a.draft.profile") shouldBe null
        store.getString("openchat.b.session.device") shouldBe "bob"
    }

    @Test
    fun `clearActive wipes the namespace with one atomic removeAll call`() {
        val backing = RecordingStore()
        val scoped = AccountScopedStore(backing)
        scoped.activate(alice.key)
        scoped.put("session.device", "alice-token")
        scoped.put("draft.profile", "alice-draft")

        scoped.activate(bob.key)
        scoped.put("session.device", "bob-token")

        scoped.activate(alice.key)
        scoped.clearActive()

        // One prefix-wide removal; the per-key loop would leave a half-wiped
        // namespace if the process died between two commits.
        backing.removeAllCalls shouldBe 1
        backing.removeCalls shouldBe 0
        backing.keysWithPrefix("openchat.").contains("openchat.${alice.key.storagePrefix}session.device") shouldBe false
        // The other account is untouched.
        backing.getString("openchat.${bob.key.storagePrefix}session.device") shouldBe "bob-token"
    }

    @Test
    fun `sign out clears the active namespace through the atomic path`() {
        val backing = RecordingStore()
        val scoped = AccountScopedStore(backing)
        val registry = Registry(backing)
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
        val sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ -> NoopConnection(key) })

        sessions.activate(alice.key)
        sessions.saveSession(
            StoredDeviceSession("s1", "alice-token", "r1", "2027-01-01T00:00:00Z"),
        )

        sessions.signOut()

        backing.removeAllCalls shouldBe 1
        // The registry's "last active" pointer is not account-scoped and may be
        // removed individually; no key inside the account namespace may be.
        backing.removedKeys.none { it.contains(alice.key.storagePrefix) } shouldBe true
        backing.keysWithPrefix("openchat.").none { it.contains("session.device") } shouldBe true
    }

    private class RecordingStore : KeyValueStore {
        private val delegate = InMemoryKeyValueStore()
        var removeAllCalls = 0
            private set
        var removeCalls = 0
            private set
        val removedKeys = mutableListOf<String>()

        override fun getString(key: String): String? = delegate.getString(key)
        override fun putString(key: String, value: String) = delegate.putString(key, value)
        override fun remove(key: String) {
            removeCalls++
            removedKeys += key
            delegate.remove(key)
        }

        override fun removeAll(prefix: String) {
            removeAllCalls++
            delegate.removeAll(prefix)
        }

        override fun keysWithPrefix(prefix: String): List<String> = delegate.keysWithPrefix(prefix)
    }
}

private class NoopConnection(override val key: ServerAccountKey) : LiveConnection {
    override var isOpen: Boolean = false
        private set

    override fun open() {
        isOpen = true
    }

    override fun close() {
        isOpen = false
    }
}
