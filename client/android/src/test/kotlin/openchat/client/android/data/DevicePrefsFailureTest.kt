package openchat.client.android.data

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import openchat.client.android.mode.AppRunMode
import openchat.client.android.ui.theme.ThemeMode

/**
 * D-A-350 / code review SUGGESTION-1.
 *
 * Device-level preferences (theme, run mode, server index, last-active marker)
 * are display and index metadata, not credentials. D-A-347 made a failed
 * `commit()` throw [PersistenceException] so the account paths can report a
 * real failure; these device paths were left unwrapped and a full disk would
 * crash the UI from a Compose click or a coroutine. A failed write may only
 * cost persistence — the in-memory choice stays effective for this session.
 *
 * The credential path must NOT be softened: the same failing store must still
 * throw when a token is written (last test).
 */
class DevicePrefsFailureTest {

    private fun failingStore(): Pair<SharedPreferencesKeyValueStore, ToggleCommitPreferences> {
        val prefs = ToggleCommitPreferences()
        val store = SharedPreferencesKeyValueStore(prefs)
        prefs.failCommits = true
        return store to prefs
    }

    @Test
    fun `theme choice survives a failed commit without throwing`() {
        val (store, _) = failingStore()
        val preferences = ThemePreferences(store)

        preferences.chooseMode(ThemeMode.DARK)

        preferences.selection.value.mode shouldBe ThemeMode.DARK
    }

    @Test
    fun `run mode and status line survive a failed commit without throwing`() {
        val (store, _) = failingStore()
        val preferences = ModePreferences(store)

        preferences.choose(AppRunMode.COMBINED)
        preferences.recordStatus("组合模式：就绪")

        preferences.mode.value shouldBe AppRunMode.COMBINED
        preferences.lastStatus() shouldBe null
    }

    @Test
    fun `registry writes degrade to the persisted view without throwing`() {
        val prefs = ToggleCommitPreferences()
        val store = SharedPreferencesKeyValueStore(prefs)
        val registry = Registry(store)
        val first = ServerProfile("srv-1", "本机", "http://127.0.0.1:1")
        val second = ServerProfile("srv-2", "远端", "http://127.0.0.1:2")
        val key = ServerAccountKey("srv-1", "acct-1")
        registry.addServer(first)
        registry.setLastActive(key)

        prefs.failCommits = true
        registry.addServer(second)
        registry.setLastActive(ServerAccountKey("srv-2", "acct-2"))
        registry.clearLastActive()
        registry.removeServer("srv-1")

        registry.servers() shouldBe listOf(first)
        registry.lastActive() shouldBe key
    }

    @Test
    fun `credential writes still report the failed commit`() {
        val (store, _) = failingStore()

        runCatching { store.putString("openchat.account.session", "token") }
            .exceptionOrNull()
            .shouldBeInstanceOf<PersistenceException>()
        // The layer above persists credentials: it must not read back as stored.
        store.getString("openchat.account.session") shouldBe null
    }
}
