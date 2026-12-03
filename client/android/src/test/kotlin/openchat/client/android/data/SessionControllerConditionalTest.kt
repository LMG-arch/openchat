package openchat.client.android.data

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * D-A-512: the check "is this still the account / session this attempt owns"
 * and the destructive action it guards used to be separate SessionController
 * calls. Login runs on Dispatchers.IO while sign-out and account switches run
 * on the main thread, so a switch could install a fresh namespace between the
 * check and the wipe (or the live close) and have it destroyed by the stale
 * attempt (D-A-508 / D-A-511 family).
 *
 * The first test blocks the wipe inside `LiveConnection.close()` of the old
 * account. That is exactly the window in which the old implementation let a
 * concurrent `switchTo` finish; the switch's session then disappeared with the
 * stale wipe. With the check and the wipe under one monitor the switch cannot
 * start until the abandonment is complete.
 */
class SessionControllerConditionalTest {
    private val store = InMemoryKeyValueStore()
    private val registry = Registry(store)
    private val scoped = AccountScopedStore(store)

    private val server = ServerProfile("0190a000-0000-7000-8000-00000000000a", "本地", "http://127.0.0.1:1")
    private val alice = AccountSummary(
        ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000a1"),
        "Alice",
        "alice",
    )
    private val bob = AccountSummary(
        ServerAccountKey(server.serverId, "0190a000-0000-7000-8000-0000000000b1"),
        "Bob",
        "bob",
    )
    private val aliceSession = StoredDeviceSession("session-alice", "token-alice", "refresh-alice", "2027-01-01T00:00:00Z")
    private val bobSession = StoredDeviceSession("session-bob", "token-bob", "refresh-bob", "2027-01-01T00:00:00Z")

    private fun registerAccounts() {
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
    }

    private fun prepareSessions(
        connectionFactory: (ServerAccountKey, String, String) -> LiveConnection,
    ): SessionController {
        registerAccounts()
        val sessions = SessionController(scoped, registry, connectionFactory)
        sessions.activate(bob.key)
        sessions.saveSession(bobSession)
        sessions.activate(alice.key)
        sessions.saveSession(aliceSession)
        return sessions
    }

    @Test
    fun `a conditional sign-out cannot wipe a session a concurrent switch installed`() {
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val aliceChannel = BlockingCloseConnection(alice.key, closeEntered, releaseClose)
        val sessions = prepareSessions { key, _, _ ->
            if (key == alice.key) aliceChannel else OpenConnection(key)
        }
        sessions.openLive(server.baseUrl, aliceSession.accessToken)

        val executor = Executors.newFixedThreadPool(2)
        try {
            val signOut = executor.submit<Boolean> { sessions.signOutIf(alice.key, aliceSession.sessionId) }
            closeEntered.await(2, TimeUnit.SECONDS).shouldBeTrue()

            val switch = executor.submit<Boolean> { sessions.switchTo(bob.key, server.baseUrl) }
            // The old, non-atomic check-then-act let the switch complete while
            // the stale wipe was still blocked in close(); the new contract
            // keeps it waiting on the controller monitor.
            runCatching { switch.get(300, TimeUnit.MILLISECONDS) }

            releaseClose.countDown()
            switch.get(2, TimeUnit.SECONDS).shouldBeTrue()
            signOut.get(2, TimeUnit.SECONDS).shouldBeTrue()

            sessions.activeAccount?.key shouldBe bob.key
            sessions.currentSession()?.sessionId shouldBe bobSession.sessionId
            sessions.activeConnection?.key shouldBe bob.key
            sessions.liveConnectionCount shouldBe 1
        } finally {
            releaseClose.countDown()
            executor.shutdown()
        }
    }

    @Test
    fun `a conditional sign-out leaves a newer session of the same account alone`() {
        val sessions = prepareSessions { key, _, _ -> OpenConnection(key) }
        sessions.openLive(server.baseUrl, aliceSession.accessToken)

        sessions.signOutIf(alice.key, "session-from-an-older-attempt").shouldBeFalse()

        sessions.activeAccount?.key shouldBe alice.key
        sessions.currentSession()?.sessionId shouldBe aliceSession.sessionId
        sessions.liveConnectionCount shouldBe 1
    }

    @Test
    fun `a conditional sign-out ignores another account`() {
        val sessions = prepareSessions { key, _, _ -> OpenConnection(key) }
        sessions.openLive(server.baseUrl, aliceSession.accessToken)

        sessions.signOutIf(bob.key, bobSession.sessionId).shouldBeFalse()

        sessions.activeAccount?.key shouldBe alice.key
        sessions.currentSession()?.sessionId shouldBe aliceSession.sessionId
    }

    /**
     * D-A-517: the live state is written on the login thread and read by the
     * UI on the main thread. The reader must take the same monitor as the
     * mutators, otherwise it can observe the pre-transition snapshot after the
     * transition committed (no happens-before edge).
     */
    @Test
    fun `connection state reads wait for an in-flight transition`() {
        val closeEntered = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val sessions = prepareSessions { key, _, _ ->
            BlockingCloseConnection(key, closeEntered, releaseClose)
        }
        sessions.openLive(server.baseUrl, aliceSession.accessToken)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val signOut = executor.submit<Boolean> { sessions.signOutIf(alice.key, aliceSession.sessionId) }
            closeEntered.await(2, TimeUnit.SECONDS).shouldBeTrue()

            val read = executor.submit<Int> { sessions.liveConnectionCount }
            // Without the monitor the read returns the stale value at once;
            // with it, the reader cannot finish until the sign-out commits.
            runCatching { read.get(300, TimeUnit.MILLISECONDS) }
            read.isDone.shouldBeFalse()

            releaseClose.countDown()
            signOut.get(2, TimeUnit.SECONDS).shouldBeTrue()
            read.get(2, TimeUnit.SECONDS) shouldBe 0
        } finally {
            releaseClose.countDown()
            executor.shutdown()
        }
    }

    @Test
    fun `a conditional close only closes the connection of its own account`() {
        val sessions = prepareSessions { key, _, _ -> OpenConnection(key) }
        sessions.openLive(server.baseUrl, aliceSession.accessToken)

        sessions.closeLiveIf(bob.key)

        sessions.liveConnectionCount shouldBe 1
        sessions.activeConnection?.key shouldBe alice.key

        sessions.closeLiveIf(alice.key)

        sessions.liveConnectionCount shouldBe 0
        sessions.activeConnection shouldBe null
    }

    private class OpenConnection(override val key: ServerAccountKey) : LiveConnection {
        private val open = AtomicBoolean(true)
        override val isOpen: Boolean get() = open.get()
        override fun open() {
            open.set(true)
        }

        override fun close() {
            open.set(false)
        }
    }

    /**
     * close() blocks once, after signalling [entered], until [release] is
     * counted down. Later calls are no-ops so the concurrent switch's own
     * closeLive cannot deadlock on the same latch.
     */
    private class BlockingCloseConnection(
        override val key: ServerAccountKey,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : LiveConnection {
        private val closing = AtomicBoolean(false)
        @Volatile private var open = false

        override val isOpen: Boolean get() = open

        override fun open() {
            open = true
        }

        override fun close() {
            if (closing.compareAndSet(false, true)) {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            open = false
        }
    }
}
