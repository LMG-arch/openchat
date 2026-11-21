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
