package openchat.client.android.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import openchat.contracts.model.MomentAudienceScope

/**
 * Local moment draft memory (T-P4-06). The server draft stores content and
 * media ids only; the audience target list is never echoed by the server
 * (`MomentView` exposes scope + version), so the chosen audience lives here and
 * is replayed on restore. Scoped to the active account: a draft from account A
 * can never reappear while account B is active, and it survives a restart.
 */
@Serializable
data class MomentDraftMemory(
    val content: String = "",
    @kotlinx.serialization.SerialName("media_ids")
    val mediaIds: List<String> = emptyList(),
    @kotlinx.serialization.SerialName("audience_scope")
    val audienceScope: MomentAudienceScope = MomentAudienceScope.ALL_CONTACTS,
    @kotlinx.serialization.SerialName("target_account_ids")
    val targetAccountIds: List<String> = emptyList(),
)

class MomentDraftStore(
    private val scoped: AccountScopedStore,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    fun save(memory: MomentDraftMemory) {
        // D-A-356: keep the composer usable when the disk is full; only the
        // restart-time recovery of this draft is lost. Account isolation
        // violations are not PersistenceException and still propagate.
        try {
            scoped.put(KEY, json.encodeToString(MomentDraftMemory.serializer(), memory))
        } catch (_: PersistenceException) {
            // In-memory composer state remains authoritative for this session.
        }
    }

    fun load(): MomentDraftMemory? {
        // Before an account is restored there is no draft to show; this is not a
        // cross-account read, so return empty instead of failing loudly.
        // D-A-523: read atomically under AccountScopedStore's monitor so a
        // concurrent sign-out cannot trigger CrossAccountAccessException between
        // active check and get.
        val raw = scoped.getOrNull(KEY) ?: return null
        return runCatching { json.decodeFromString(MomentDraftMemory.serializer(), raw) }.getOrNull()
    }

    /**
     * D-A-523: load only if [accountKey] is still active under one monitor,
     * preventing a late IO draft fetch from reading the newly switched account's
     * local audience choice.
     */
    fun loadIfActive(accountKey: ServerAccountKey): MomentDraftMemory? {
        val raw = scoped.getIfActive(accountKey, KEY) ?: return null
        return runCatching { json.decodeFromString(MomentDraftMemory.serializer(), raw) }.getOrNull()
    }

    fun clear() {
        try {
            scoped.remove(KEY)
        } catch (_: PersistenceException) {
            // D-A-356: discarding a local draft is not worth crashing over.
        }
    }

    /**
     * D-A-523: clear only when [accountKey] is still active under one monitor,
     * preventing a late publish completion from wiping the next account's draft.
     */
    fun clearIfActive(accountKey: ServerAccountKey): Boolean =
        try {
            scoped.removeIfActive(accountKey, KEY)
        } catch (_: PersistenceException) {
            false
        }

    private companion object {
        const val KEY = "draft.moment"
    }
}
