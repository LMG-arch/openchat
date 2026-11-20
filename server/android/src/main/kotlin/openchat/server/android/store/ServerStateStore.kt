package openchat.server.android.store

import openchat.server.android.lifecycle.DeliveryState
import openchat.server.android.lifecycle.OutboxEntry
import openchat.server.android.lifecycle.RecoveryOutcome
import openchat.server.android.lifecycle.ServerAddress
import openchat.server.android.lifecycle.ServerLifecycleState
import openchat.server.android.lifecycle.ServerPhase
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * Persists the last lifecycle state inside the data root so a restart can tell the user
 * whether the previous run ended cleanly. Unknown values are read conservatively as
 * STOPPED rather than being trusted as "still running".
 */
class ServerStateStore(private val dataRoot: DataRoot) {
    fun load(): ServerLifecycleState {
        val file = dataRoot.stateFile
        if (!Files.isRegularFile(file)) return ServerLifecycleState()
        val properties = Properties()
        try {
            Files.newInputStream(file).use { properties.load(it) }
        } catch (error: IOException) {
            return ServerLifecycleState(lastError = "读取服务状态失败：${error.message}")
        }

        val phase = when (properties.getProperty(KEY_PHASE)) {
            ServerPhase.STOPPED.name -> ServerPhase.STOPPED
            ServerPhase.STARTING.name, ServerPhase.RUNNING.name -> ServerPhase.FAILED
            ServerPhase.STOPPING.name -> ServerPhase.FAILED
            ServerPhase.FAILED.name -> ServerPhase.FAILED
            else -> ServerPhase.STOPPED
        }
        val lastError = properties.getProperty(KEY_ERROR)
            ?: if (phase == ServerPhase.FAILED) "上次运行未正常停止" else null
        return ServerLifecycleState(
            phase = phase,
            requested = properties.getProperty(KEY_REQUESTED)?.let(ServerAddress::parse),
            bound = null,
            lastError = lastError,
            userStopped = properties.getProperty(KEY_USER_STOPPED)?.toBooleanStrictOrNull() ?: false,
            generation = properties.getProperty(KEY_GENERATION)?.toLongOrNull() ?: 0L,
        )
    }

    /** Writes atomically (temp file inside the same directory, then move). */
    fun save(state: ServerLifecycleState) {
        val target = dataRoot.stateFile
        Files.createDirectories(target.parent)
        val properties = Properties().apply {
            setProperty(KEY_PHASE, state.phase.name)
            state.requested?.let { setProperty(KEY_REQUESTED, it.display) }
            setProperty(KEY_USER_STOPPED, state.userStopped.toString())
            setProperty(KEY_GENERATION, state.generation.toString())
            state.lastError?.let { setProperty(KEY_ERROR, it) }
        }
        val temporary = target.resolveSibling("${target.fileName}.tmp")
        Files.newOutputStream(temporary).use { properties.store(it, "openchat phone server state") }
        moveAtomically(temporary, target)
    }

    private fun moveAtomically(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private companion object {
        const val KEY_PHASE = "phase"
        const val KEY_REQUESTED = "requested"
        const val KEY_USER_STOPPED = "userStopped"
        const val KEY_GENERATION = "generation"
        const val KEY_ERROR = "lastError"
    }
}

/**
 * Minimal durable outbox: `messageId|state|serverSequence` per line. Recovery runs before
 * the server accepts traffic again, so no entry can be reported delivered on a guess.
 */
class OutboxStore(private val dataRoot: DataRoot) {
    fun load(): List<OutboxEntry> {
        val file = dataRoot.outboxFile
        if (!Files.isRegularFile(file)) return emptyList()
        return try {
            Files.readAllLines(file).mapNotNull(::parseLine)
        } catch (_: IOException) {
            emptyList()
        }
    }

    fun save(entries: List<OutboxEntry>) {
        val target = dataRoot.outboxFile
        Files.createDirectories(target.parent)
        val temporary = target.resolveSibling("${target.fileName}.tmp")
        Files.write(temporary, entries.map(::formatLine))
        try {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Recovery after an abnormal stop; also re-persists the corrected entries. */
    fun recoverOnStartup(): RecoveryOutcome {
        val outcome = openchat.server.android.lifecycle.OutboxRecovery.recover(load())
        save(outcome.entries)
        return outcome
    }

    fun parseLine(line: String): OutboxEntry? {
        val parts = line.split('|')
        if (parts.size != 3) return null
        val messageId = parts[0].trim()
        if (messageId.isEmpty()) return null
        val state = DeliveryState.entries.firstOrNull { it.name == parts[1].trim() } ?: return null
        val sequence = parts[2].trim().takeIf { it.isNotEmpty() && it != "-" }?.toLongOrNull()
        if (sequence != null && sequence <= 0) return null
        return try {
            OutboxEntry(messageId, state, sequence)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun formatLine(entry: OutboxEntry): String =
        "${entry.messageId}|${entry.state.name}|${entry.serverSequence ?: "-"}"
}
