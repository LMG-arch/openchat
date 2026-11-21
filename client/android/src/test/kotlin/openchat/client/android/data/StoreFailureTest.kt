package openchat.client.android.data

import android.content.SharedPreferences
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test

/**
 * D-A-347 / code review BLOCKER-1.
 *
 * `SharedPreferences.Editor.commit()` returns false when the write did not
 * reach disk (full disk, IO error). Ignoring that boolean made a login look
 * successful while the token was never stored, and made sign-out claim success
 * while credentials remained readable after a process restart. The store must
 * surface the failure as an exception so the existing callers can report it.
 */
class StoreFailureTest {
    @Test
    fun `putString surfaces a failed commit instead of dropping the credential`() {
        val prefs = ToggleCommitPreferences()
        val store = SharedPreferencesKeyValueStore(prefs)
        prefs.failCommits = true

        val error = runCatching { store.putString("openchat.account.session", "token") }.exceptionOrNull()

        error.shouldBeInstanceOf<IllegalStateException>()
        prefs.values.containsKey("openchat.account.session") shouldBe false
    }

    @Test
    fun `remove surfaces a failed commit`() {
        val prefs = ToggleCommitPreferences()
        val store = SharedPreferencesKeyValueStore(prefs)
        store.putString("openchat.account.session", "token")
        prefs.failCommits = true

        runCatching { store.remove("openchat.account.session") }.exceptionOrNull()
            .shouldBeInstanceOf<IllegalStateException>()
        // The value is still on disk: the caller must not be told it is gone.
        prefs.values["openchat.account.session"] shouldBe "token"
    }

    @Test
    fun `removeAll surfaces a failed atomic wipe`() {
        val prefs = ToggleCommitPreferences()
        val store = SharedPreferencesKeyValueStore(prefs)
        store.putString("openchat.account.a.session", "token")
        store.putString("openchat.account.a.credential", "secret")
        prefs.failCommits = true

        runCatching { store.removeAll("openchat.account.a.") }.exceptionOrNull()
            .shouldBeInstanceOf<IllegalStateException>()
        prefs.values.containsKey("openchat.account.a.session") shouldBe true
        prefs.values.containsKey("openchat.account.a.credential") shouldBe true
    }
}

/**
 * A controllable [SharedPreferences] whose `commit()` reports failure instead of
 * throwing — the real disk-full behaviour. Kept in the test source set so unit
 * tests exercise the same return-value contract as the platform.
 */
internal class ToggleCommitPreferences : SharedPreferences {
    val values = linkedMapOf<String, Any?>()
    var failCommits = false

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)

    override fun getString(key: String?, defValue: String?): String? =
        values[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        values[key] as? MutableSet<String> ?: defValues

    override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue

    override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue

    override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean =
        values[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = Unit

    private inner class Editor : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removals = linkedSetOf<String>()

        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
            pending[key!!] = value
            return this
        }

        @Suppress("UNCHECKED_CAST")
        override fun putStringSet(
            key: String?,
            values: MutableSet<String>?,
        ): SharedPreferences.Editor {
            pending[key!!] = values?.let { LinkedHashSet(it) }
            return this
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
            pending[key!!] = value
            return this
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
            pending[key!!] = value
            return this
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
            pending[key!!] = value
            return this
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
            pending[key!!] = value
            return this
        }

        override fun remove(key: String?): SharedPreferences.Editor {
            pending.remove(key)
            removals += key!!
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            pending.clear()
            removals += values.keys
            return this
        }

        override fun commit(): Boolean {
            if (failCommits) return false
            removals.forEach(values::remove)
            pending.forEach { (key, value) ->
                if (value == null) values.remove(key) else values[key] = value
            }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
