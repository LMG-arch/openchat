package openchat.client.android.ui

import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import openchat.client.android.data.AgentCredentialStore
import openchat.client.android.data.DraftStore
import openchat.client.android.data.KeyValueStore
import openchat.client.android.data.MomentDraftStore
import openchat.client.android.data.NetworkMonitor
import openchat.client.android.data.OpenchatApiClient
import openchat.client.android.data.Registry
import openchat.client.android.data.SessionController
import openchat.client.android.data.SharedPreferencesKeyValueStore
import openchat.client.android.data.ToggleCommitPreferences
import openchat.client.android.data.AccountScopedStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * Code review SUGGESTION-1 (2026-11-21).
 *
 * `openchat.device.id` is device-level metadata, exactly like theme / run mode /
 * server index: D-A-350 keeps those writes best effort so a full disk cannot
 * crash the app. `AppViewModel.deviceId()` was missed and still used the strict
 * `putString`, so a first login / registration on a full disk threw
 * [openchat.client.android.data.PersistenceException] out of a `scope.launch`
 * and killed the process. The generated id is still valid for this request; it
 * simply may not survive the next launch.
 *
 * The credential path must stay strict — covered by DevicePrefsFailureTest.
 */
class DeviceIdFailureTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `device id is generated once and reused`() {
        val prefs = ToggleCommitPreferences()
        val store = SharedPreferencesKeyValueStore(prefs)
        val vm = viewModel(store)

        val first = deviceId(vm)
        val second = deviceId(vm)

        first shouldBe second
        UUID_V7.matches(first) shouldBe true
    }

    @Test
    fun `device id generation survives a failed commit without throwing`() {
        val prefs = ToggleCommitPreferences()
        val store = SharedPreferencesKeyValueStore(prefs)
        val vm = viewModel(store)
        // Prime then clear the key so the next call takes the create path.
        deviceId(vm)
        store.remove(DEVICE_ID_KEY)

        prefs.failCommits = true
        val created = deviceId(vm)

        UUID_V7.matches(created) shouldBe true
        store.getString(DEVICE_ID_KEY) shouldBe null
    }

    private fun deviceId(vm: AppViewModel): String {
        val method = AppViewModel::class.java.getDeclaredMethod("deviceId")
        method.isAccessible = true
        return method.invoke(vm) as String
    }

    private fun viewModel(store: KeyValueStore): AppViewModel {
        val registry = Registry(store)
        val scoped = AccountScopedStore(store)
        return AppViewModel(
            api = OpenchatApiClient(HttpClient(CIO)),
            sessions = SessionController(scoped, registry, connectionFactory = { key, _, _ ->
                object : openchat.client.android.data.LiveConnection {
                    override val key = key
                    override var isOpen: Boolean = false
                        private set

                    override fun open() {
                        isOpen = true
                    }

                    override fun close() {
                        isOpen = false
                    }
                }
            }),
            registry = registry,
            drafts = DraftStore(scoped),
            credentials = AgentCredentialStore(scoped),
            network = object : NetworkMonitor {
                override fun isOnline(): Boolean = false
            },
            store = store,
            momentDrafts = MomentDraftStore(scoped),
            scope = scope,
        )
    }

    private companion object {
        const val DEVICE_ID_KEY = "openchat.device.id"
        val UUID_V7 =
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    }
}
