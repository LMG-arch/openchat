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
        scoped.put(KEY, json.encodeToString(ProfileDraft.serializer(), draft))
    }

    fun load(): ProfileDraft? {
        val raw = scoped.get(KEY) ?: return null
        return runCatching { json.decodeFromString(ProfileDraft.serializer(), raw) }.getOrNull()
    }

    fun clear() {
        scoped.remove(KEY)
    }

    private companion object {
        const val KEY = "draft.profile"
    }
}
