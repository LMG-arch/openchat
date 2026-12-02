package openchat.client.android.data

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * D-A-513: `Registry` mutations are read-modify-write over one persisted key.
 * `addServer` runs from the add-server probe on the IO scope while
 * `removeServer` runs from the UI thread, so two mutations can read the same
 * list and the later write silently drops the other one (or resurrects a
 * removed server). The mutations must be serialized like SessionController.
 */
class RegistryConcurrencyTest {

    private fun server(id: String) = ServerProfile(
        serverId = id,
        displayName = id,
        baseUrl = "http://$id.example",
    )

    @Test
    fun `concurrent add and remove cannot lose the add or resurrect the removed server`() {
        val store = BlockingPutStore()
        val registry = Registry(store)
        registry.addServer(server("s1"))

        store.blockNextPut()
        val addDone = CountDownLatch(1)
        val adder = thread(name = "registry-add") {
            try {
                registry.addServer(server("s2"))
            } finally {
                addDone.countDown()
            }
        }
        // The adder has read the index and is parked inside its write.
        store.awaitPutEntered()

        val removeDone = CountDownLatch(1)
        val remover = thread(name = "registry-remove") {
            try {
                registry.removeServer("s1")
            } finally {
                removeDone.countDown()
            }
        }
        // Give the remover the window the production UI thread has: without a
        // lock it finishes while the adder is still parked.
        val finishedEarly = removeDone.await(200, TimeUnit.MILLISECONDS)

        store.releasePut()
        adder.join(5_000)
        remover.join(5_000)
        addDone.await(5_000, TimeUnit.SECONDS) shouldBe true
        removeDone.await(5_000, TimeUnit.SECONDS) shouldBe true

        // Serialized mutations: the add commits first, then the remove drops s1.
        // Unlocked mutations let the parked add write last and resurrect s1.
        registry.servers().map { it.serverId } shouldBe listOf("s2")
        // The remove must wait for the in-flight write; an unlocked registry
        // completes it inside the parked write's window.
        finishedEarly shouldBe false
    }

    @Test
    fun `server and account indexes stay independent under mutation`() {
        val registry = Registry(InMemoryKeyValueStore())
        registry.addServer(server("s1"))
        registry.addAccount(
            AccountSummary(
                key = ServerAccountKey(serverId = "s1", accountId = "a1"),
                displayName = "Alice",
                username = "alice",
            ),
        )
        registry.removeServer("s1")

        registry.servers() shouldBe emptyList()
        registry.accounts().map { it.key.accountId } shouldBe listOf("a1")
    }

    @Test
    fun `single threaded mutations keep their replace and remove semantics`() {
        val registry = Registry(InMemoryKeyValueStore())
        registry.addServer(server("s1"))
        registry.addServer(server("s1").copy(displayName = "renamed"))
        registry.addServer(server("s2"))

        registry.servers().map { it.displayName } shouldBe listOf("renamed", "s2")

        registry.removeServer("s1")
        registry.servers().map { it.serverId } shouldBe listOf("s2")
    }
}

/** Delegating store whose next [putString] parks after the caller's read. */
private class BlockingPutStore(
    private val delegate: InMemoryKeyValueStore = InMemoryKeyValueStore(),
) : KeyValueStore {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)

    @Volatile
    private var blockNextWrite = false

    fun blockNextPut() {
        blockNextWrite = true
    }

    fun awaitPutEntered() {
        check(entered.await(5, TimeUnit.SECONDS)) { "the mutation never reached its write" }
    }

    fun releasePut() {
        release.countDown()
    }

    override fun getString(key: String): String? = delegate.getString(key)

    override fun putString(key: String, value: String) {
        if (blockNextWrite) {
            blockNextWrite = false
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "the write was never released" }
        }
        delegate.putString(key, value)
    }

    override fun remove(key: String) = delegate.remove(key)

    override fun removeAll(prefix: String) = delegate.removeAll(prefix)

    override fun keysWithPrefix(prefix: String): List<String> = delegate.keysWithPrefix(prefix)
}
