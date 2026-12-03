package openchat.client.android.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Saved draft of the profile editor. Scoped to the active account, so a draft
 * from account A can never reappear while editing account B, and is restored
 * after the process is restarted (appendix G draft recovery).
 */
@Serializable
data class ProfileDraft(
    val displayName: String = "",
    val signature: String = "",
    val bio: String = "",
    val avatarMediaId: String? = null,
)

class DraftStore(
    private val scoped: AccountScopedStore,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    fun save(draft: ProfileDraft) {
        // D-A-356: a draft is a local UI cache, not a credential. A full disk
        // must only lose persistence for this draft, never crash the editor on
        // every keystroke. Cross-account violations still fail loudly.
        try {
            scoped.put(KEY, json.encodeToString(ProfileDraft.serializer(), draft))
        } catch (_: PersistenceException) {
            // In-memory editor state remains authoritative for this session.
        }
    }

    fun load(): ProfileDraft? {
        val raw = scoped.get(KEY) ?: return null
        return runCatching { json.decodeFromString(ProfileDraft.serializer(), raw) }.getOrNull()
    }

    fun clear() {
        try {
            scoped.remove(KEY)
        } catch (_: PersistenceException) {
            // D-A-356: discarding a local draft is not worth crashing over.
        }
    }

    /**
     * D-A-523: clear only when [accountKey] is still the active account inside
     * [AccountScopedStore]'s monitor, so a late IO completion after an account
     * switch cannot wipe the next account's draft or throw on sign-out.
     */
    fun clearIfActive(accountKey: ServerAccountKey): Boolean =
        try {
            scoped.removeIfActive(accountKey, KEY)
        } catch (_: PersistenceException) {
            false
        }

    private companion object {
        const val KEY = "draft.profile"
    }
}
