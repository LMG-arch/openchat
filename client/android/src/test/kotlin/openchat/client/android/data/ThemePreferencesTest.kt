package openchat.client.android.data

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import openchat.client.android.ui.theme.ThemeMode
import openchat.client.android.ui.theme.ThemeSelection
import org.junit.jupiter.api.Test

class ThemePreferencesTest {
    private val store = InMemoryKeyValueStore()

    @Test
    fun `defaults to the simple light theme`() {
        ThemePreferences(store).selection.value shouldBe ThemeSelection(ThemeMode.SIMPLE)
    }

    @Test
    fun `chosen mode survives a restart`() {
        ThemePreferences(store).chooseMode(ThemeMode.DARK)
        ThemePreferences(store).selection.value shouldBe ThemeSelection(mode = ThemeMode.DARK)
    }

    @Test
    fun `system follow mode is persisted as-is`() {
        ThemePreferences(store).chooseMode(ThemeMode.SYSTEM)
        ThemePreferences(store).selection.value.mode shouldBe ThemeMode.SYSTEM
    }

    @Test
    fun `corrupt stored value falls back to default`() {
        store.putString("ui.theme.selection", "{not-json")
        ThemePreferences(store).selection.value shouldBe ThemeSelection()
    }

    @Test
    fun `unknown stored mode falls back to default`() {
        store.putString("ui.theme.selection", """{"mode":"NEON"}""")
        ThemePreferences(store).selection.value shouldBe ThemeSelection()
    }

    @Test
    fun `unsafe custom theme id is dropped`() {
        val prefs = ThemePreferences(store)
        prefs.choose(ThemeSelection(mode = ThemeMode.SIMPLE, themeId = "../evil"))
        prefs.selection.value.themeId.shouldBeNull()
        prefs.selection.value.mode shouldBe ThemeMode.SIMPLE
    }

    @Test
    fun `legal custom theme id is kept`() {
        val prefs = ThemePreferences(store)
        prefs.choose(ThemeSelection(mode = ThemeMode.SIMPLE, themeId = "custom.ocean"))
        ThemePreferences(store).selection.value.themeId shouldBe "custom.ocean"
    }
}
