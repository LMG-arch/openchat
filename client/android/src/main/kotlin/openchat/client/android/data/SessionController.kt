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

    /*
     * D-A-512: every mutator below is @Synchronized on this controller so that
     * a check about the active account / stored session and the destructive
     * action it guards cannot interleave with a concurrent account switch.
     * Login runs on Dispatchers.IO while sign-out and account switches run on
     * the main thread; locking only the individual scoped-store operations
     * left the cross-call window open (D-A-508 / D-A-511 family).
     * AccountScopedStore never calls back into this class, so the monitor is
     * always taken before the store's, and no deadlock cycle exists.
     */

    @get:Synchronized
    var activeAccount: AccountSummary? = null
        private set

    /*
     * D-A-517: reads take the same monitor as the mutators. Login installs the
     * live channel on Dispatchers.IO while the UI polls these getters from the
     * main thread; an unsynchronized read had no happens-before edge with the
     * write and could report a signed-out account as still connected (or the
     * reverse) after a switch.
     */
    @get:Synchronized
    val activeConnection: LiveConnection? get() = live

    @get:Synchronized
    val liveConnectionCount: Int get() = if (live?.isOpen == true) 1 else 0

    /** Activate an account namespace without opening a connection. */
    @Synchronized
    fun activate(key: ServerAccountKey): AccountSummary {
        val account = registry.find(key) ?: throw IllegalArgumentException("unknown account ${key.accountId}")
        closeLive()
        scoped.activate(key)
        activeAccount = account
        registry.setLastActive(key)
        return account
    }

    @Synchronized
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
    @Synchronized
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
    @Synchronized
    fun switchTo(key: ServerAccountKey, baseUrl: String): Boolean {
        activate(key)
        val session = currentSession() ?: return false
        openLive(baseUrl, session.accessToken)
        return true
    }

    @Synchronized
    fun openLive(baseUrl: String, accessToken: String) {
        val key = requireNotNull(scoped.active) { "no active account" }
        closeLive()
        live = connectionFactory(key, baseUrl, accessToken).also { it.open() }
    }

    @Synchronized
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
    @Synchronized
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
    @Synchronized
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

    /**
     * D-A-512: sign out only when the active account is still [key] and the
     * stored session is still the one [sessionId] denotes (or, for a
     * registration that stored no session, when nothing is stored at all).
     *
     * The ownership check and the wipe run under one monitor, so an account
     * switch that starts while a late auth attempt is being abandoned can no
     * longer install a fresh namespace between the check and the wipe and have
     * it destroyed. Returns true when this call performed the sign-out.
     */
    @Synchronized
    fun signOutIf(key: ServerAccountKey, sessionId: String?): Boolean {
        if (activeAccount?.key != key) return false
        val stored = currentSession()
        val ours = if (sessionId != null) stored?.sessionId == sessionId else stored == null
        if (!ours) return false
        signOut()
        return true
    }

    /**
     * D-A-512: close the live channel only when it belongs to [key]. A late
     * local-auth failure must not tear down the channel a concurrent account
     * switch has already opened (the old unconditional [closeLive] did).
     */
    @Synchronized
    fun closeLiveIf(key: ServerAccountKey) {
        val current = live ?: return
        if (current.key != key) return
        current.close()
        live = null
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
