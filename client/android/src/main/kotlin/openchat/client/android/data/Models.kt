package openchat.client.android.data

import kotlinx.serialization.Serializable

/**
 * A global immutable identity pair: a server plus one account on that server.
 * The storage namespace is derived from both parts, so two accounts on the
 * same server never share cache entries (AC-22).
 */
@Serializable
data class ServerAccountKey(
    val serverId: String,
    val accountId: String,
) {
    init {
        require(serverId.isNotBlank()) { "serverId must not be blank" }
        require(accountId.isNotBlank()) { "accountId must not be blank" }
    }

    val storagePrefix: String get() = "account.$serverId.$accountId."
}

@Serializable
data class ServerProfile(
    val serverId: String,
    val displayName: String,
    val baseUrl: String,
)

@Serializable
data class AccountSummary(
    val key: ServerAccountKey,
    val displayName: String,
    val username: String,
)

/** Device session material. Tokens live in the account's own namespace only. */
@Serializable
data class StoredDeviceSession(
    val sessionId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: String,
)

/**
 * Metadata of an Agent credential issued to this account. The token itself is
 * shown once at issuance and never persisted here.
 */
@Serializable
data class StoredAgentCredential(
    val credentialId: String,
    val agentAccountId: String,
    val expiresAt: String,
    val issuedAt: String,
)
