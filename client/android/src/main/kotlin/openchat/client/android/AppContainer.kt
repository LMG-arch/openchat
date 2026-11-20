package openchat.client.android

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import openchat.client.android.data.AccountScopedStore
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.AndroidNetworkMonitor
import openchat.client.android.data.DraftStore
import openchat.client.android.data.ModePreferences
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.SessionController
import openchat.client.android.data.SharedPreferencesKeyValueStore
import openchat.client.android.data.SyncPollingConnection
import openchat.client.android.data.ThemePreferences
import openchat.client.android.mode.ModeRuntime

/**
 * Manual dependency container (kept explicit instead of a DI framework).
 * One instance per process, owned by [OpenchatApplication].
 */
class AppContainer(
    context: Context,
    /** Supplied by the packaging module (:app:android); the client library cannot see it. */
    val modeRuntime: ModeRuntime,
) {
    private val appContext = context.applicationContext

    val store = SharedPreferencesKeyValueStore(
        appContext.getSharedPreferences("openchat", Context.MODE_PRIVATE),
    )
    val registry = Registry(store)
    val scoped = AccountScopedStore(store)
    val drafts = DraftStore(scoped)
    val momentDrafts = MomentDraftStore(scoped)
    val themePreferences = ThemePreferences(store)
    val agentCredentials = AgentCredentialStore(scoped)
    val network: NetworkMonitor = AndroidNetworkMonitor(appContext)

    /** Single-APK run mode (T-P7-03): device-level choice; service seam injected above. */
    val modePreferences = ModePreferences(store)

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val api = OpenchatApiClient(OpenchatApiClient.defaultHttpClient())

    val sessions = SessionController(
        scoped = scoped,
        registry = registry,
        connectionFactory = { key, baseUrl, token ->
            SyncPollingConnection(
                key = key,
                baseUrl = baseUrl,
                accessToken = token,
                api = api,
                scope = scope,
            )
        },
    )

    /** Restore the last active account and its live channel after process restart. */
    fun restoreSession(): Boolean {
        val key = registry.lastActive() ?: return false
        val server = registry.servers().firstOrNull { it.serverId == key.serverId } ?: return false
        return runCatching { sessions.switchTo(key, server.baseUrl) }.getOrDefault(false)
    }
}
