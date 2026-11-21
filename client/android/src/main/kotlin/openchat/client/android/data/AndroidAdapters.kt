package openchat.client.android.data

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** SharedPreferences-backed [KeyValueStore]; one file for the whole app. */
class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    // Credentials and the device session live in this store; `.apply()` only
    // schedules an async flush and a process kill right after login/sign-out
    // loses the write (AC-12). `.commit()` writes before returning
    // (D-A-343, BLOCKER-2).
    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).commit()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }

    override fun removeAll(prefix: String) {
        val doomed = prefs.all.keys.filter { it.startsWith(prefix) }
        if (doomed.isEmpty()) return
        val editor = prefs.edit()
        doomed.forEach(editor::remove)
        // One commit = one atomic wipe; a crash cannot leave a partial namespace.
        editor.commit()
    }

    override fun keysWithPrefix(prefix: String): List<String> =
        prefs.all.keys.filter { it.startsWith(prefix) }
}

/** Connectivity observation so the "offline / remote unreachable" state is real. */
interface NetworkMonitor {
    fun isOnline(): Boolean
}

class AndroidNetworkMonitor(context: Context) : NetworkMonitor {
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    override fun isOnline(): Boolean {
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
