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
import openchat.client.android.media.AndroidVoicePlayer
import openchat.client.android.media.AndroidVoiceRecorder
import openchat.client.android.mode.ModeRuntime
import openchat.client.android.ui.AppViewModel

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

    private val viewModelSingleton = ProcessSingleton {
        AppViewModel(
            api = api,
            sessions = sessions,
            registry = registry,
            drafts = drafts,
            credentials = agentCredentials,
            network = network,
            store = store,
            momentDrafts = momentDrafts,
            scope = scope,
            voiceRecorder = AndroidVoiceRecorder(appContext),
            voicePlayer = AndroidVoicePlayer(appContext),
            modePreferences = modePreferences,
            modeRuntime = modeRuntime,
        )
    }

    /**
     * UI state belongs to the process, not to one Activity: a configuration change
     * recreates the composition but must not rebuild the view model while the
     * Application-scoped [sessions] keep the active account and live connection
     * (D-A-481).
     */
    val viewModel: AppViewModel get() = viewModelSingleton.get()
}
