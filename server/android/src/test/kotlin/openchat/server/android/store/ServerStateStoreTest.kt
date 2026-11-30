package openchat.server.android.store

import openchat.server.android.lifecycle.DeliveryState
import openchat.server.android.lifecycle.OutboxEntry
import openchat.server.android.lifecycle.ServerAddress
import openchat.server.android.lifecycle.ServerLifecycleState
import openchat.server.android.lifecycle.ServerPhase
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class ServerStateStoreTest {
    @TempDir
    lateinit var tempDir: Path

    private val address = ServerAddress("192.168.1.20", 8080)

    private fun root(): DataRoot = DataRoot.of(tempDir)

    @Test
    fun `missing state file reads as stopped`() {
        val state = ServerStateStore(root()).load()

        assertEquals(ServerPhase.STOPPED, state.phase)
        assertNull(state.requested)
        assertNull(state.lastError)
        assertFalse(state.userStopped)
    }

    @Test
    fun `state round trips inside the data root`() {
        val store = ServerStateStore(root())
        val saved = ServerLifecycleState(
            phase = ServerPhase.STOPPED,
            requested = address,
            userStopped = true,
            generation = 4,
        )
        store.save(saved)

        val loaded = store.load()
        assertEquals(ServerPhase.STOPPED, loaded.phase)
        assertEquals(address, loaded.requested)
        assertTrue(loaded.userStopped)
        assertEquals(4L, loaded.generation)
        assertNull(loaded.bound, "bound is never trusted from disk")
        assertTrue(Files.isRegularFile(root().stateFile))
    }

    @Test
    fun `interrupted phases read back as failed`() {
        listOf(ServerPhase.STARTING, ServerPhase.RUNNING, ServerPhase.STOPPING).forEach { phase ->
            val store = ServerStateStore(root())
            Files.createDirectories(root().stateFile.parent)
            Files.write(root().stateFile, "phase=${phase.name}\nrequested=${address.display}\n".toByteArray())

            val loaded = store.load()
            assertEquals(ServerPhase.FAILED, loaded.phase, "phase $phase must not survive a restart")
            assertEquals(address, loaded.requested)
        }
    }

    @Test
    fun `unknown phase reads back as stopped`() {
        Files.createDirectories(root().stateFile.parent)
        Files.write(root().stateFile, "phase=SOMETHING_ELSE\n".toByteArray())

        val loaded = ServerStateStore(root()).load()
        assertEquals(ServerPhase.STOPPED, loaded.phase)
        assertNull(loaded.lastError)
    }

    @Test
    fun `malformed unicode escape in the state file does not crash the reader`() {
        Files.createDirectories(root().stateFile.parent)
        // Properties.load throws an unchecked IllegalArgumentException on \uZZZZ.
        // The Service calls load() on its main-thread callback, so escaping here would
        // crash the process instead of surfacing a FAILED state (D-A-454).
        Files.write(root().stateFile, "phase=RUNNING\nlastError=\\uZZZZ\n".toByteArray())

        val loaded = ServerStateStore(root()).load()

        assertEquals(ServerPhase.STOPPED, loaded.phase)
        assertNotNull(loaded.lastError)
        assertTrue(loaded.lastError!!.startsWith("读取服务状态失败"), loaded.lastError)
    }

    @Test
    fun `failed state without stored error gets a readable default`() {
        Files.createDirectories(root().stateFile.parent)
        Files.write(root().stateFile, "phase=FAILED\n".toByteArray())

        assertEquals("上次运行未正常停止", ServerStateStore(root()).load().lastError)
    }

    @Test
    fun `state write leaves no temporary file behind`() {
        ServerStateStore(root()).save(ServerLifecycleState(phase = ServerPhase.STOPPED, requested = address))
        ServerStateStore(root()).save(ServerLifecycleState(phase = ServerPhase.STOPPED, requested = address))

        val leftovers = Files.list(root().serverDirectory).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".tmp") }.toList()
        }
        assertTrue(leftovers.isEmpty(), "temporary files must be atomically moved: $leftovers")
    }

    @Test
    fun `outbox round trips with sequence numbers`() {
        val store = OutboxStore(root())
        val entries = listOf(
            OutboxEntry("msg-1", DeliveryState.PENDING),
            OutboxEntry("msg-2", DeliveryState.DELIVERED, serverSequence = 12),
        )
        store.save(entries)

        assertEquals(entries, store.load())
    }

    @Test
    fun `malformed outbox lines are fail-closed and never rewritten`() {
        val store = OutboxStore(root())
        store.save(
            listOf(
                OutboxEntry("msg-1", DeliveryState.PENDING),
                OutboxEntry("msg-4", DeliveryState.DELIVERED, serverSequence = 5),
            ),
        )
        // Corrupt one middle line while keeping the rest valid: a partial parse
        // must not be mistaken for a complete queue (D-A-419).
        Files.write(
            root().outboxFile,
            (
                "msg-1|PENDING|-\n" +
                    "broken-line\n" +
                    "msg-4|DELIVERED|5\n"
                ).toByteArray(),
        )
        val before = Files.readAllBytes(root().outboxFile)

        assertTrue(store.inspect() is OutboxLoad.Unreadable)
        assertTrue(store.load().isEmpty())
        val outcome = store.recoverOnStartup()
        assertNotNull(outcome.readError, "a partially undecodable queue must be reported, not silently truncated")
        assertTrue(outcome.entries.isEmpty())
        assertArrayEquals(
            before,
            Files.readAllBytes(root().outboxFile),
            "the partially undecodable outbox must be left byte-identical",
        )
        val leftovers = Files.list(root().serverDirectory).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".tmp") }.toList()
        }
        assertTrue(leftovers.isEmpty(), "no recovery write may happen: $leftovers")
    }

    @Test
    fun `unknown delivery state line is reported as unreadable`() {
        Files.createDirectories(root().outboxFile.parent)
        Files.write(
            root().outboxFile,
            "msg-1|PENDING|-\nmsg-2|UNKNOWN|-\n".toByteArray(),
        )
        val before = Files.readAllBytes(root().outboxFile)

        val store = OutboxStore(root())
        val problem = store.inspect()
        assertTrue(problem is OutboxLoad.Unreadable)
        assertTrue(
            (problem as OutboxLoad.Unreadable).reason.contains("第 2 行"),
            "the diagnosis must point at the offending line: ${problem.reason}",
        )
        val outcome = store.recoverOnStartup()
        assertNotNull(outcome.readError)
        assertArrayEquals(before, Files.readAllBytes(root().outboxFile))
    }

    @Test
    fun `duplicate message ids in the outbox are fail-closed and never rewritten`() {
        Files.createDirectories(root().outboxFile.parent)
        // Both lines decode, but the message id is the queue key: accepting both
        // would invent a second entry for one message (D-A-455).
        Files.write(
            root().outboxFile,
            (
                "msg-1|PENDING|-\n" +
                    "msg-1|DELIVERED|7\n"
                ).toByteArray(),
        )
        val before = Files.readAllBytes(root().outboxFile)

        val store = OutboxStore(root())
        val problem = store.inspect()
        assertTrue(problem is OutboxLoad.Unreadable)
        val reason = (problem as OutboxLoad.Unreadable).reason
        assertTrue(reason.contains("第 2 行"), "the diagnosis must point at the duplicate line: $reason")
        assertTrue(reason.contains("msg-1"), "the diagnosis must name the duplicated id: $reason")
        assertTrue(store.load().isEmpty())
        val outcome = store.recoverOnStartup()
        assertNotNull(outcome.readError, "a duplicate-keyed queue must be reported, not silently merged")
        assertTrue(outcome.entries.isEmpty())
        assertArrayEquals(
            before,
            Files.readAllBytes(root().outboxFile),
            "the ambiguous outbox must be left byte-identical",
        )
        val leftovers = Files.list(root().serverDirectory).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".tmp") }.toList()
        }
        assertTrue(leftovers.isEmpty(), "no recovery write may happen: $leftovers")
    }

    @Test
    fun `blank lines do not poison an otherwise valid outbox`() {
        Files.createDirectories(root().outboxFile.parent)
        Files.write(
            root().outboxFile,
            "msg-1|PENDING|-\n\n".toByteArray(),
        )

        val store = OutboxStore(root())
        assertTrue(store.inspect() is OutboxLoad.Loaded)
        assertEquals(listOf("msg-1"), store.load().map { it.messageId })
        val outcome = store.recoverOnStartup()
        assertNull(outcome.readError)
        assertEquals(listOf("msg-1"), outcome.entries.map { it.messageId })
    }

    @Test
    fun `recovery on startup persists corrected entries`() {
        val store = OutboxStore(root())
        store.save(
            listOf(
                OutboxEntry("msg-1", DeliveryState.SENDING),
                OutboxEntry("msg-2", DeliveryState.DELIVERED),
                OutboxEntry("msg-3", DeliveryState.DELIVERED, serverSequence = 9),
            ),
        )

        val outcome = store.recoverOnStartup()

        assertEquals(1, outcome.resetInFlight)
        assertEquals(1, outcome.downgradedUnacked)
        assertEquals(1, outcome.confirmedDelivered)
        assertEquals(0, outcome.entries.count { it.state == DeliveryState.SENDING })
        assertEquals(0, outcome.entries.count { it.state == DeliveryState.DELIVERED && it.serverSequence == null })
        assertEquals(outcome.entries, store.load())
    }

    @Test
    fun `missing outbox is not mistaken for a file to rewrite`() {
        val outcome = OutboxStore(root()).recoverOnStartup()

        assertNull(outcome.readError)
        assertTrue(outcome.entries.isEmpty())
        assertFalse(Files.exists(root().outboxFile), "a fresh start must not fabricate an outbox file")
    }

    @Test
    fun `unreadable outbox is never overwritten and reports a read error`() {
        val store = OutboxStore(root())
        store.save(
            listOf(
                OutboxEntry("msg-1", DeliveryState.SENDING),
                OutboxEntry("msg-2", DeliveryState.PENDING),
            ),
        )
        val before = Files.readAllBytes(root().outboxFile)

        val failing = OutboxStore(root(), readLines = { throw IOException("storage temporarily unavailable") })
        val outcome = failing.recoverOnStartup()

        assertNotNull(outcome.readError, "an unreadable outbox must be reported, not treated as empty")
        assertTrue(outcome.entries.isEmpty())
        assertArrayEquals(before, Files.readAllBytes(root().outboxFile), "the unreadable outbox must be left byte-identical")
        val leftovers = Files.list(root().serverDirectory).use { stream ->
            stream.filter { it.fileName.toString().endsWith(".tmp") }.toList()
        }
        assertTrue(leftovers.isEmpty(), "no recovery write may happen: $leftovers")
    }

    @Test
    fun `unreadable outbox still reads as empty for callers that ignore the diagnosis`() {
        val store = OutboxStore(root())
        store.save(listOf(OutboxEntry("msg-1", DeliveryState.PENDING)))
        val failing = OutboxStore(root(), readLines = { throw IOException("io") })

        assertTrue(failing.inspect() is OutboxLoad.Unreadable)
        assertTrue(failing.load().isEmpty())
    }

    @Test
    fun `all persisted files stay below the single data root`() {
        val dataRoot = root()
        ServerStateStore(dataRoot).save(ServerLifecycleState(phase = ServerPhase.STOPPED, requested = address))
        OutboxStore(dataRoot).save(listOf(OutboxEntry("msg-1", DeliveryState.PENDING)))

        val files = Files.walk(dataRoot.root).use { stream -> stream.filter { Files.isRegularFile(it) }.toList() }
        assertTrue(files.isNotEmpty())
        files.forEach { file ->
            assertTrue(
                file.normalize().startsWith(dataRoot.root.normalize()),
                "persisted file escaped the data root: $file",
            )
        }
    }

    @Test
    fun `recovered queue that cannot be rewritten refuses to start without crashing`() {
        val dataRoot = root()
        val outbox = dataRoot.outboxFile
        Files.createDirectories(outbox.parent)
        Files.write(outbox, listOf("msg-1|SENDING|-"))
        val before = Files.readAllBytes(outbox)
        val failing = OutboxStore(
            dataRoot,
            writeLines = { _, _ -> throw IOException("storage temporarily unavailable") },
        )

        // D-A-453: a failed rewrite must come back as the fail-closed diagnosis,
        // not as an exception that would escape Service.onStartCommand.
        val outcome = failing.recoverOnStartup()

        assertNotNull(outcome.readError)
        assertTrue(outcome.readError!!.contains("无法重写"))
        assertTrue(outcome.entries.isEmpty())
        assertArrayEquals(before, Files.readAllBytes(outbox))
    }
}
