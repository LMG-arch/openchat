package openchat.client.android.data

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import openchat.contracts.model.MomentAudienceScope
import org.junit.jupiter.api.Test

class MomentDraftStoreTest {
    private val store = InMemoryKeyValueStore()
    private val registry = Registry(store)
    private val scoped = AccountScopedStore(store)
    private val drafts = MomentDraftStore(scoped)

    private val server = ServerProfile("01H8ZY0A0A0A0A0A0A0A0A0A0A", "本地", "http://10.0.2.2:8080")
    private val alice = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0B0B0B0B0B0B0B0B0B0B"), "Alice", "alice")
    private val bob = AccountSummary(ServerAccountKey(server.serverId, "01H8ZY0C0B0B0B0B0B0B0B0B0B0C"), "Bob", "bob")

    private fun register() {
        registry.addServer(server)
        registry.addAccount(alice)
        registry.addAccount(bob)
    }

    private val memory = MomentDraftMemory(
        content = "草稿正文",
        mediaIds = listOf("m-1", "m-2"),
        audienceScope = MomentAudienceScope.SPECIFIED,
        targetAccountIds = listOf("acc-1", "acc-2"),
    )

    @Test
    fun `draft including audience survives process restart`() {
        register()
        scoped.activate(alice.key)
        drafts.save(memory)

        // A fresh store over the same backing simulates a process restart.
        val reopened = MomentDraftStore(AccountScopedStore(store))
        reopened.load() shouldBe null // no active account yet

        val scopedAgain = AccountScopedStore(store)
        scopedAgain.activate(alice.key)
        val restored = MomentDraftStore(scopedAgain).load()
        restored?.content shouldBe "草稿正文"
        restored?.mediaIds shouldContainExactly listOf("m-1", "m-2")
        restored?.audienceScope shouldBe MomentAudienceScope.SPECIFIED
        restored?.targetAccountIds shouldContainExactly listOf("acc-1", "acc-2")
    }

    @Test
    fun `another account never sees the draft`() {
        register()
        scoped.activate(alice.key)
        drafts.save(memory)

        scoped.activate(bob.key)
        drafts.load().shouldBeNull()
    }

    @Test
    fun `reading the other account explicitly fails loudly`() {
        register()
        scoped.activate(alice.key)
        drafts.save(memory)

        scoped.activate(bob.key)
        shouldThrow<CrossAccountAccessException> {
            drafts.loadForTest(alice.key)
        }
    }

    @Test
    fun `clearing removes only the active account draft`() {
        register()
        scoped.activate(alice.key)
        drafts.save(memory)
        drafts.clear()
        drafts.load().shouldBeNull()
    }

    private fun MomentDraftStore.loadForTest(key: ServerAccountKey): String? =
        scoped.getFor(key, "draft.moment")
}
