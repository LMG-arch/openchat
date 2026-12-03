package openchat.client.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import openchat.client.android.ui.theme.ThemeMode
import openchat.client.android.ui.theme.ThemeSelection

/**
 * Device-level UI preference (T-P5-07). Theme choice is display-only: it is
 * not account-scoped and is never sent to the server, because the server and
 * Agents must not depend on client theme fields (spec 10.8).
 *
 * Unknown or corrupt stored values fall back to the default simple light theme
 * instead of leaving the UI without a theme.
 */
class ThemePreferences(
    private val store: KeyValueStore,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val _selection = MutableStateFlow(load())
    val selection: StateFlow<ThemeSelection> = _selection.asStateFlow()

    /**
     * D-A-523: serialize memory StateFlow and backing store writes under one
     * monitor so concurrent updates keep in-memory and persisted choice aligned.
     */
    @Synchronized
    fun choose(selection: ThemeSelection) {
        val normalized = normalize(selection)
        _selection.value = normalized
        // Best effort: a display preference must not crash the UI on a failed
        // commit; it stays effective for this session (D-A-350).
        store.putStringBestEffort(KEY, json.encodeToString(ThemeSelection.serializer(), normalized))
    }

    fun chooseMode(mode: ThemeMode) = choose(ThemeSelection(mode = mode))

    private fun load(): ThemeSelection {
        val raw = store.getString(KEY) ?: return ThemeSelection()
        return runCatching {
            normalize(json.decodeFromString(ThemeSelection.serializer(), raw))
        }.getOrDefault(ThemeSelection())
    }

    private fun normalize(selection: ThemeSelection): ThemeSelection {
        val mode = selection.mode
        val themeId = selection.themeId?.takeIf { ID_PATTERN.matches(it) }
        return ThemeSelection(mode = mode, themeId = themeId)
    }

    private companion object {
        const val KEY = "ui.theme.selection"
        val ID_PATTERN = Regex("[a-z0-9][a-z0-9._-]{2,63}")
    }
}
