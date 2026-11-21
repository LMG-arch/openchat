package openchat.client.android.data

/**
 * Minimal storage boundary. The production implementation is backed by
 * Android SharedPreferences; tests use [InMemoryKeyValueStore] so the
 * account-scoping rules can be exercised on the JVM without Robolectric.
 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)

    /**
     * Remove every key starting with [prefix] in one atomic step
     * (D-A-343, BLOCKER-2). Sign-out must not leave half a credential
     * namespace behind if the process dies mid-wipe.
     */
    fun removeAll(prefix: String)
    fun keysWithPrefix(prefix: String): List<String>
}

class InMemoryKeyValueStore : KeyValueStore {
    private val values = linkedMapOf<String, String>()

    @Synchronized
    override fun getString(key: String): String? = values[key]

    @Synchronized
    override fun putString(key: String, value: String) {
        values[key] = value
    }

    @Synchronized
    override fun remove(key: String) {
        values.remove(key)
    }

    @Synchronized
    override fun removeAll(prefix: String) {
        values.keys.filter { it.startsWith(prefix) }.forEach(values::remove)
    }

    @Synchronized
    override fun keysWithPrefix(prefix: String): List<String> =
        values.keys.filter { it.startsWith(prefix) }
}
