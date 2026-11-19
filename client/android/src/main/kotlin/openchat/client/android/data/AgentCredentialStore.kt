package openchat.client.android.data

import kotlinx.serialization.json.Json

/**
 * Agent credential metadata for the active account. The one-time token is
 * never persisted: only the credential id, owning agent account and dates are
 * kept so the credential page can render without exposing the secret again.
 */
class AgentCredentialStore(
    private val scoped: AccountScopedStore,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    fun save(credential: StoredAgentCredential) {
        scoped.put(KEY, json.encodeToString(StoredAgentCredential.serializer(), credential))
    }

    fun load(): StoredAgentCredential? {
        val raw = scoped.get(KEY) ?: return null
        return runCatching { json.decodeFromString(StoredAgentCredential.serializer(), raw) }.getOrNull()
    }

    fun clear() {
        scoped.remove(KEY)
    }

    private companion object {
        const val KEY = "credential.agent"
    }
}
