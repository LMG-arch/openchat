package openchat.client.android.data

import kotlinx.serialization.json.Json
import java.time.Instant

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
    private val now: () -> Instant = Instant::now,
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

    /**
     * The usable stored session, or null when there is none, it cannot be
     * decoded, or it has expired. An expired token cannot authenticate any
     * request, so treating it as usable would open a live channel whose every
     * call fails with 401 while the home screen offers no login entry
     * (D-A-411). A session whose `expiresAt` cannot be parsed is treated the
     * same way (fail closed).
     */
    fun currentSession(): StoredDeviceSession? {
        val raw = scoped.get(SESSION_KEY) ?: return null
        val session = runCatching {
            json.decodeFromString(StoredDeviceSession.serializer(), raw)
        }.getOrNull() ?: return null
        return session.takeIf(::isUnexpired)
    }

    /**
     * Switch to [key] and restore its live channel. Returns false when that
     * account has no usable stored session (missing, undecodable, or expired);
     * the caller must re-authenticate.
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

    /**
     * Drop an active namespace that turned out to have no usable session (D-A-450).
     * [switchTo] activates the account before it can read the stored session, so a
     * refused restore leaves the namespace active with no live channel. Unlike
     * [signOut] this keeps every stored value: the session may simply be expired,
     * and the user's drafts and cached data must survive until they sign in again.
     */
    fun abandonActiveSession() {
        closeLive()
        scoped.deactivate()
        activeAccount = null
    }

    /**
     * Sign out of the active account and wipe its cached namespace.
     *
     * D-A-451: the in-memory sign-out must complete even when the wipe fails.
     * Leaving the namespace active or the last-active marker behind would let the
     * next launch auto-restore (D-A-450) an account the user explicitly signed out
     * of. The wipe error is still rethrown so the UI can report "清理失败".
     */
    fun signOut() {
        closeLive()
        val hadActive = scoped.active
        var wipeFailure: Throwable? = null
        if (hadActive != null) {
            runCatching { scoped.clearActive() }.onFailure { wipeFailure = it }
        }
        scoped.deactivate()
        registry.clearLastActive()
        activeAccount = null
        wipeFailure?.let { throw it }
    }

    private fun isUnexpired(session: StoredDeviceSession): Boolean {
        val expiresAt = runCatching { Instant.parse(session.expiresAt) }.getOrNull() ?: return false
        // Exactly at `expiresAt` the credential is already invalid; no skew
        // allowance is applied so the client never sends a token the server
        // may already consider expired.
        return expiresAt.isAfter(now())
    }

    private companion object {
        const val SESSION_KEY = "session.device"
    }
}
