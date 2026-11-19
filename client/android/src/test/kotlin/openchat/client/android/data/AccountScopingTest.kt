package openchat.client.android.data

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class AccountScopingTest {
    private val store = InMemoryKeyValueStore()
    private val registry = Registry(store)
    private val scoped = AccountScopedStore(store)

    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://10.0.2.2:8080")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C0C0C0C0C0C0C0C0C0C"), "Bob", "bob")

    private fun register() {
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
    }

    @Test
    fun `namespaces of two accounts on the same server never mix`() {
        register()
        scoped.activate(alice.key)
        scoped.put("cache.messages", "alice-only")

        scoped.activate(bob.key)
        scoped.get("cache.messages") shouldBe null
        scoped.put("cache.messages", "bob-only")

        scoped.activate(alice.key)
        scoped.get("cache.messages") shouldBe "alice-only"
    }

    @Test
    fun `reading another account while one is active fails loudly`() {
        register()
        scoped.activate(alice.key)
        scoped.put("draft.profile", "alice-draft")

        scoped.activate(bob.key)
        shouldThrow<CrossAccountAccessException> {
            scoped.getFor(alice.key, "draft.profile")
        }
    }

    @Test
    fun `no active account refuses all reads`() {
        register()
        shouldThrow<CrossAccountAccessException> { scoped.get("anything") }
    }

    @Test
    fun `profile draft is restored per account and cleared explicitly`() {
        register()
        val drafts = DraftStore(scoped)
        val draft = ProfileDraft(displayName = "新名字", signature = "你好", bio = "简介")

        scoped.activate(alice.key)
        drafts.save(draft)
        drafts.load() shouldBe draft

        scoped.activate(bob.key)
        drafts.load() shouldBe null

        scoped.activate(alice.key)
        drafts.load() shouldBe draft
        drafts.clear()
        drafts.load() shouldBe null
    }

    @Test
    fun `agent credential metadata stays in its own account namespace`() {
        register()
        val credentials = AgentCredentialStore(scoped)
        val credential = StoredAgentCredential("cred-1", "agent-1", "2027-01-01T00:00:00Z", "2026-01-01T00:00:00Z")

        scoped.activate(alice.key)
        credentials.save(credential)
        credentials.load() shouldBe credential

        scoped.activate(bob.key)
        credentials.load() shouldBe null
    }

    @Test
    fun `registry tracks servers accounts and last active account`() {
        register()
        registry.servers() shouldBe listOf(server)
        registry.accounts().size shouldBe 2
        registry.find(alice.key) shouldBe alice

        registry.setLastActive(alice.key)
        registry.lastActive() shouldBe alice.key
        registry.clearLastActive()
        registry.lastActive() shouldBe null
    }

    @Test
    fun `sign out wipes the active namespace and the last active pointer`() {
        register()
        val sessions = SessionController(scoped, registry, ::TrackingConnection)
        sessions.activate(alice.key)
        sessions.saveSession(session("alice-token"))
        sessions.openLive(server.baseUrl, "alice-token")

        sessions.signOut()

        sessions.activeAccount shouldBe null
        sessions.liveConnectionCount shouldBe 0
        registry.lastActive() shouldBe null
        shouldThrow<CrossAccountAccessException> { scoped.get("session.device") }
    }

    @Test
    fun `switching accounts closes the previous connection before opening the next`() {
        register()
        val created = mutableListOf<TrackingConnection>()
        val sessions = SessionController(
            scoped = scoped,
            registry = registry,
            connectionFactory = { key, url, token ->
                TrackingConnection(key, url, token).also(created::add)
            },
        )

        sessions.activate(alice.key)
        sessions.saveSession(session("alice-token"))
        sessions.switchTo(alice.key, server.baseUrl) shouldBe true
        val aliceConnection = created.single()
        aliceConnection.isOpen shouldBe true
        sessions.liveConnectionCount shouldBe 1

        sessions.activate(bob.key)
        sessions.saveSession(session("bob-token"))
        sessions.switchTo(bob.key, server.baseUrl) shouldBe true

        aliceConnection.isOpen shouldBe false
        created.size shouldBe 2
        created.last().key shouldBe bob.key
        created.last().isOpen shouldBe true
        sessions.liveConnectionCount shouldBe 1
    }

    @Test
    fun `switching to an account without a stored session does not open a connection`() {
        register()
        val created = mutableListOf<TrackingConnection>()
        val sessions = SessionController(
            scoped = scoped,
            registry = registry,
            connectionFactory = { key, url, token ->
                TrackingConnection(key, url, token).also(created::add)
            },
        )
        sessions.activate(alice.key)

        sessions.switchTo(bob.key, server.baseUrl) shouldBe false
        created shouldBe emptyList()
        sessions.liveConnectionCount shouldBe 0
    }

    private fun session(token: String) = StoredDeviceSession(
        sessionId = "sess-$token",
        accessToken = token,
        refreshToken = "refresh-$token",
        expiresAt = "2027-01-01T00:00:00Z",
    )
}

private class TrackingConnection(
    override val key: ServerAccountKey,
    val baseUrl: String,
    val accessToken: String,
) : LiveConnection {
    var opened = 0
        private set
    var closed = 0
        private set

    override var isOpen: Boolean = false
        private set

    override fun open() {
        opened++
        isOpen = true
    }

    override fun close() {
        closed++
        isOpen = false
    }
}
