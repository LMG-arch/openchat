package openchat.client.android.data

/** Raised when code tries to read or write a namespace that is not the active account. */
class CrossAccountAccessException(message: String) : IllegalStateException(message)

/**
 * Account-scoped cache. Only the currently active [ServerAccountKey] can be
 * read or written; any access to another account's namespace fails loudly.
 *
 * This is the enforcement point for "switching accounts must not read another
 * account's cache" (T-P1-09 DoD / AC-22). Metadata that must be visible while
 * no account is active (the account list) lives in [AccountRegistry], not here.
 */
class AccountScopedStore(
    private val backing: KeyValueStore,
    private val appPrefix: String = "openchat.",
) {
    private var activeKey: ServerAccountKey? = null

    val active: ServerAccountKey?
        @Synchronized get() = activeKey

    @Synchronized
    fun activate(key: ServerAccountKey) {
        activeKey = key
    }

    @Synchronized
    fun deactivate() {
        activeKey = null
    }

    @Synchronized
    fun put(key: String, value: String) {
        val scoped = requireActive()
        backing.putString(storageKey(scoped, key), value)
    }

    @Synchronized
    fun get(key: String): String? = getFor(requireActive(), key)

    /**
     * D-A-523: atomic active check + read. Eliminates the TOCTOU window where
     * callers checked `scoped.active == null` and then called [get], throwing
     * [CrossAccountAccessException] if a concurrent sign-out deactivated the
     * namespace between the two lock acquisitions.
     */
    @Synchronized
    fun getOrNull(key: String): String? {
        val scoped = activeKey ?: return null
        return backing.getString(storageKey(scoped, key))
    }

    /**
     * D-A-523: write only if [expected] is still the active account under one
     * monitor. Returns false without touching any other account's namespace.
     */
    @Synchronized
    fun putIfActive(expected: ServerAccountKey, key: String, value: String): Boolean {
        if (activeKey != expected) return false
        backing.putString(storageKey(expected, key), value)
        return true
    }

    /**
     * D-A-523: read only if [expected] is still the active account under one
     * monitor; returns null instead of reading another account or throwing.
     */
    @Synchronized
    fun getIfActive(expected: ServerAccountKey, key: String): String? {
        if (activeKey != expected) return null
        return backing.getString(storageKey(expected, key))
    }

    /**
     * D-A-523: remove only if [expected] is still the active account under one
     * monitor. Prevents an IO coroutine whose writeback raced with an account
     * switch from deleting the newly active account's key.
     */
    @Synchronized
    fun removeIfActive(expected: ServerAccountKey, key: String): Boolean {
        if (activeKey != expected) return false
        backing.remove(storageKey(expected, key))
        return true
    }

    /**
     * Read an explicit account's value. Only legal while that account is the
     * active one — the explicit overload exists for session restore / sign-out
     * code paths, not for cross-account cache sharing.
     */
    @Synchronized
    fun getFor(key0: ServerAccountKey, key: String): String? {
        val current = activeKey
            ?: throw CrossAccountAccessException("no active account: refusing to read ${key0.accountId}")
        if (current != key0) {
            throw CrossAccountAccessException(
                "refusing to read account ${key0.accountId} while ${current.accountId} is active",
            )
        }
        return backing.getString(storageKey(key0, key))
    }

    @Synchronized
    fun remove(key: String) {
        val scoped = requireActive()
        backing.remove(storageKey(scoped, key))
    }

    /**
     * Wipe every cached value of the active account (sign-out / account removal).
     * The backing store removes the whole prefix in one operation, so the wipe
     * is atomic: a kill mid-sign-out cannot leave some credential keys behind
     * and revive the account on the next launch (D-A-343, BLOCKER-2).
     */
    @Synchronized
    fun clearActive() {
        val scoped = requireActive()
        backing.removeAll(storageKey(scoped, ""))
    }

    private fun requireActive(): ServerAccountKey =
        activeKey ?: throw CrossAccountAccessException("no active account")

    private fun storageKey(key: ServerAccountKey, name: String): String =
        appPrefix + key.storagePrefix + name
}
