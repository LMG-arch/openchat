package openchat.client.android.data

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * D-A-356 / code review SUGGESTION-1.
 *
 * Profile and moment drafts are pure local UI caches: a failed disk write must
 * only lose persistence for this draft, never crash the Compose editor. The
 * strictness that credentials need (a login that did not reach disk must fail)
 * stays untouched, and account isolation violations must keep failing loudly.
 */
class DraftFailureTest {
    @Test
    fun `profile draft save and clear survive a failed commit`() {
        val (scoped, prefs) = failingScoped()
        val store = DraftStore(scoped)

        runCatching { store.save(ProfileDraft(displayName = "nick")) }.exceptionOrNull() shouldBe null
        store.load().shouldBeNull()
        runCatching { store.clear() }.exceptionOrNull() shouldBe null
        prefs.values.keys.none { it.endsWith("draft.profile") } shouldBe true
    }

    @Test
    fun `moment draft save and clear survive a failed commit`() {
        val (scoped, prefs) = failingScoped()
        val store = MomentDraftStore(scoped)

        runCatching { store.save(MomentDraftMemory(content = "hello")) }.exceptionOrNull() shouldBe null
        store.load().shouldBeNull()
        runCatching { store.clear() }.exceptionOrNull() shouldBe null
        prefs.values.keys.none { it.endsWith("draft.moment") } shouldBe true
    }

    @Test
    fun `cross account isolation still fails loudly through the draft stores`() {
        val prefs = ToggleCommitPreferences()
        val scoped = AccountScopedStore(SharedPreferencesKeyValueStore(prefs))
        scoped.activate(ServerAccountKey("srv", "account-a"))
        prefs.failCommits = true
        scoped.deactivate()

        shouldThrow<CrossAccountAccessException> { DraftStore(scoped).save(ProfileDraft()) }
        shouldThrow<CrossAccountAccessException> { MomentDraftStore(scoped).save(MomentDraftMemory()) }
    }

    @Test
    fun `credential writes stay strict when the same store fails to commit`() {
        val (scoped, _) = failingScoped()

        shouldThrow<PersistenceException> {
            AgentCredentialStore(scoped).save(
                StoredAgentCredential(
                    credentialId = "cred-1",
                    agentAccountId = "agent-1",
                    expiresAt = "2026-12-01T00:00:00Z",
                    issuedAt = "2026-11-21T00:00:00Z",
                ),
            )
        }
    }

    private fun failingScoped(): Pair<AccountScopedStore, ToggleCommitPreferences> {
        val prefs = ToggleCommitPreferences()
        val scoped = AccountScopedStore(SharedPreferencesKeyValueStore(prefs))
        scoped.activate(ServerAccountKey("srv", "account-a"))
        prefs.failCommits = true
        return scoped to prefs
    }
}
