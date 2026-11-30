package openchat.server.android.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class DataRootSelectionTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `explicit requested root wins over the configured one`() {
        val current = DataRoot.of(tempDir.resolve("current")).root
        val explicit = DataRoot.of(tempDir.resolve("explicit")).root

        val chosen = DataRootSelection.choose(
            requested = explicit.toString(),
            current = current,
            defaultPath = DataRoot.of(tempDir.resolve("default")).root.toString(),
        )

        assertEquals(explicit, chosen.root)
    }

    @Test
    fun `missing root keeps the already configured root instead of the default`() {
        val current = DataRoot.of(tempDir.resolve("custom")).root

        val chosen = DataRootSelection.choose(
            requested = null,
            current = current,
            defaultPath = DataRoot.of(tempDir.resolve("default")).root.toString(),
        )

        assertEquals(current, chosen.root)
    }

    @Test
    fun `blank root is treated as missing and keeps the configured root`() {
        val current = DataRoot.of(tempDir.resolve("custom")).root

        val chosen = DataRootSelection.choose(
            requested = "   ",
            current = current,
            defaultPath = DataRoot.of(tempDir.resolve("default")).root.toString(),
        )

        assertEquals(current, chosen.root)
    }

    @Test
    fun `missing root with no configured root falls back to the default`() {
        val fallback = DataRoot.of(tempDir.resolve("default")).root

        val chosen = DataRootSelection.choose(
            requested = null,
            current = null,
            defaultPath = fallback.toString(),
        )

        assertEquals(fallback, chosen.root)
    }

    @Test
    fun `stop in a fresh process without a root may not persist state`() {
        // D-A-452: persisting would create the default root while the real root keeps
        // its stale RUNNING record, read back as an abnormal stop on the next launch.
        assertEquals(false, DataRootSelection.stopMayPersist(requested = null, current = null))
        assertEquals(false, DataRootSelection.stopMayPersist(requested = "   ", current = null))
    }

    @Test
    fun `stop may persist when the root is explicit or already configured`() {
        val current = DataRoot.of(tempDir.resolve("custom")).root
        val explicit = DataRoot.of(tempDir.resolve("explicit")).root

        assertEquals(true, DataRootSelection.stopMayPersist(requested = explicit.toString(), current = null))
        assertEquals(true, DataRootSelection.stopMayPersist(requested = null, current = current))
        assertEquals(true, DataRootSelection.stopMayPersist(requested = "  ", current = current))
    }

    @Test
    fun `explicit traversal root is still refused`() {
        assertThrows(DataRootViolation::class.java) {
            DataRootSelection.choose(requested = "..", current = null, defaultPath = "relative")
        }
    }
}
