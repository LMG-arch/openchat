package openchat.client.android.data

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import openchat.client.android.mode.AppRunMode

class ModePreferencesTest {

    @Test
    fun `default mode is client only`() {
        ModePreferences(InMemoryKeyValueStore()).mode.value shouldBe AppRunMode.CLIENT_ONLY
    }

    @Test
    fun `chosen mode survives a new instance`() {
        val store = InMemoryKeyValueStore()
        ModePreferences(store).choose(AppRunMode.COMBINED)
        ModePreferences(store).mode.value shouldBe AppRunMode.COMBINED
    }

    @Test
    fun `corrupt persisted value falls back to client only`() {
        val store = InMemoryKeyValueStore()
        store.putString("runtime.mode", "SERVER_ONLY ")
        ModePreferences(store).mode.value shouldBe AppRunMode.CLIENT_ONLY
    }

    @Test
    fun `last status is persisted and trimmed`() {
        val store = InMemoryKeyValueStore()
        val preferences = ModePreferences(store)
        preferences.lastStatus() shouldBe null
        preferences.recordStatus("  组合模式：就绪  ")
        ModePreferences(store).lastStatus() shouldBe "组合模式：就绪"
    }

    @Test
    fun `blank last status is ignored`() {
        val store = InMemoryKeyValueStore()
        ModePreferences(store).recordStatus("   ")
        ModePreferences(store).lastStatus() shouldBe null
    }
}
