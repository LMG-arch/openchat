package openchat.server.android.store

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Paths

class DataRootTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `relative root is refused`() {
        assertThrows(DataRootViolation::class.java) { DataRoot.of("relative/data") }
    }

    @Test
    fun `blank root is refused`() {
        assertThrows(DataRootViolation::class.java) { DataRoot.of("  ") }
    }

    @Test
    fun `filesystem root is refused`() {
        val root = Paths.get("/").toAbsolutePath()
        assertThrows(DataRootViolation::class.java) { DataRoot.of(root) }
    }

    @Test
    fun `fixed child directories live directly below the root`() {
        val dataRoot = DataRoot.of(tempDir)

        assertEquals(tempDir.resolve("server").normalize(), dataRoot.serverDirectory)
        assertEquals(tempDir.resolve("database").normalize(), dataRoot.databaseDirectory)
        assertEquals(tempDir.resolve("media").normalize(), dataRoot.mediaDirectory)
        assertEquals(tempDir.resolve("logs").normalize(), dataRoot.logsDirectory)
        assertEquals(dataRoot.serverDirectory.resolve("state.properties"), dataRoot.stateFile)
        assertEquals(dataRoot.serverDirectory.resolve("outbox.txt"), dataRoot.outboxFile)
    }

    @Test
    fun `traversal and separators are refused`() {
        val dataRoot = DataRoot.of(tempDir)

        listOf("..", "../escape", "a/b", "a\\b", ".", "", " ").forEach { name ->
            assertThrows(DataRootViolation::class.java) { dataRoot.resolve(name) }
        }
    }

    @Test
    fun `contains accepts only strict descendants`() {
        val dataRoot = DataRoot.of(tempDir)

        assertTrue(dataRoot.contains(dataRoot.serverDirectory))
        assertTrue(dataRoot.contains(dataRoot.mediaDirectory.resolve("photo.jpg")))
        assertFalse(dataRoot.contains(dataRoot.root))
        assertFalse(dataRoot.contains(tempDir.parent.resolve("elsewhere")))
    }

    @Test
    fun `normalized root keeps accepts stable`() {
        val dataRoot = DataRoot.of(tempDir.resolve(".").resolve("nested") )
        assertTrue(dataRoot.contains(dataRoot.serverDirectory))
        assertFalse(dataRoot.contains(tempDir.resolve("nested").parent))
    }
}
