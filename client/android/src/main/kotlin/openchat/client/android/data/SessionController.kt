package openchat.client.android.data

import kotlinx.serialization.json.Json

/**
 * Owns "which account is active" and "which single connection is live".
 *
 * Invariants:
 *  - at most one [LiveConnection] is open at any time;
 *  - switching accounts first closes the previous connection, then moves the
 *    account-scoped namespace, then opens the new connection;
 *  - only the active namespace can be read (enforced by [AccountScopedStore]).
 */
class SessionController(
    private val scoped: AccountScopedStore,
    private val registry: Registry,
    private val connectionFactory: (ServerAccountKey, String, String) -> LiveConnection,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private var live: LiveConnection? = null

    var activeAccount: AccountSummary? = null
        private set

    val activeConnection: LiveConnection? get() = live

    val liveConnectionCount: Int get() = if (live?.isOpen == true) 1 else 0

    /** Activate an account namespace without opening a connection. */
    fun activate(key: ServerAccountKey): AccountSummary {
        val account = registry.find(key) ?: throw IllegalArgumentException("unknown account ${key.accountId}")
        closeLive()
        scoped.activate(key)
        activeAccount = account
        registry.setLastActive(key)
        return account
    }

    fun saveSession(session: StoredDeviceSession) {
        scoped.put(SESSION_KEY, json.encodeToString(StoredDeviceSession.serializer(), session))
    }

    fun currentSession(): StoredDeviceSession? {
        val raw = scoped.get(SESSION_KEY) ?: return null
        return runCatching { json.decodeFromString(StoredDeviceSession.serializer(), raw) }.getOrNull()
    }

    /**
     * Switch to [key] and restore its live channel. Returns false when that
     * account has no stored session yet (the caller must re-authenticate).
     */
    fun switchTo(key: ServerAccountKey, baseUrl: String): Boolean {
        activate(key)
        val session = currentSession() ?: return false
        openLive(baseUrl, session.accessToken)
        return true
    }

    fun openLive(baseUrl: String, accessToken: String) {
        val key = requireNotNull(scoped.active) { "no active account" }
        closeLive()
        live = connectionFactory(key, baseUrl, accessToken).also { it.open() }
    }

    fun closeLive() {
        live?.close()
        live = null
    }

    /** Sign out of the active account and wipe its cached namespace. */
    fun signOut() {
        closeLive()
        if (scoped.active != null) scoped.clearActive()
        scoped.deactivate()
        registry.clearLastActive()
        activeAccount = null
    }

    private companion object {
        const val SESSION_KEY = "session.device"
    }
}
