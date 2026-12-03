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
        } catch (error: IllegalArgumentException) {
            // Properties.load rejects malformed \\uXXXX escapes with an unchecked
            // IllegalArgumentException (D-A-454). load() runs inside Service callbacks,
            // so letting it escape would crash the process instead of reporting FAILED.
            return ServerLifecycleState(lastError = "读取服务状态失败：${error.message}")
        } catch (error: SecurityException) {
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
        try {
            Files.newOutputStream(temporary).use { properties.store(it, "openchat phone server state") }
            moveAtomically(temporary, target)
        } catch (failure: Throwable) {
            // D-A-525: do not leave orphaned .tmp files behind on write/move failure.
            runCatching { Files.deleteIfExists(temporary) }
            throw failure
        }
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
 * What reading the durable outbox produced (D-A-403). "Does not exist yet" and
 * "exists but cannot be read" must never collapse into the same empty queue: the
 * caller is allowed to overwrite the former, never the latter.
 */
sealed interface OutboxLoad {
    data object Missing : OutboxLoad
    data class Loaded(val entries: List<OutboxEntry>) : OutboxLoad
    data class Unreadable(val reason: String) : OutboxLoad
}

/**
 * Minimal durable outbox: `messageId|state|serverSequence` per line. Recovery runs before
 * the server accepts traffic again, so no entry can be reported delivered on a guess.
 *
 * [readLines] is the file-read boundary so the unreadable path can be exercised on the
 * JVM; production keeps [Files.readAllLines].
 */
class OutboxStore(
    private val dataRoot: DataRoot,
    private val readLines: (Path) -> List<String> = { Files.readAllLines(it) },
    private val writeLines: (Path, List<String>) -> Unit = { path, lines -> Files.write(path, lines) },
) {
    /**
     * Distinguishes a missing outbox from one that exists but could not be read.
     *
     * D-A-419: a readable file whose lines do not all decode is **not** a valid
     * queue. Dropping undecodable lines and then re-persisting the truncated
     * queue on recovery would erase the unconfirmed entries silently (AC-24);
     * the unreadable path instead keeps the file byte-identical and makes the
     * service refuse to start so an operator can repair it. Blank lines are
     * ignored because they carry no entry and are common in hand-edited files.
     *
     * D-A-455: the same reasoning applies to a repeated message id. The id is
     * the queue's key, so two lines for one message are an ambiguous queue —
     * replaying both could send twice under one idempotency key while merging
     * them would drop an entry. Treat the duplicate as unreadable instead of
     * silently picking one interpretation.
     */
    fun inspect(): OutboxLoad {
        val file = dataRoot.outboxFile
        if (!Files.isRegularFile(file)) return OutboxLoad.Missing
        return try {
            val entries = mutableListOf<OutboxEntry>()
            val seenIds = mutableSetOf<String>()
            var malformed = 0
            var firstMalformedLine = 0
            var duplicate = 0
            var firstDuplicateLine = 0
            var duplicateId = ""
            readLines(file).forEachIndexed { index, line ->
                if (line.isBlank()) return@forEachIndexed
                val entry = parseLine(line)
                if (entry == null) {
                    malformed += 1
                    if (firstMalformedLine == 0) firstMalformedLine = index + 1
                } else {
                    if (!seenIds.add(entry.messageId)) {
                        duplicate += 1
                        if (firstDuplicateLine == 0) {
                            firstDuplicateLine = index + 1
                            duplicateId = entry.messageId
                        }
                    }
                    entries += entry
                }
            }
            if (malformed > 0) {
                OutboxLoad.Unreadable(
                    "未确认队列存在 $malformed 行无法解析（首个第 $firstMalformedLine 行）；" +
                        "拒绝按部分队列恢复并保持文件原样",
                )
            } else if (duplicate > 0) {
                OutboxLoad.Unreadable(
                    "未确认队列存在 $duplicate 行重复消息号（首个第 $firstDuplicateLine 行，消息号 $duplicateId）；" +
                        "拒绝按含歧义的队列恢复并保持文件原样",
                )
            } else {
                OutboxLoad.Loaded(entries)
            }
        } catch (error: IOException) {
            OutboxLoad.Unreadable(error.message ?: error.javaClass.simpleName)
        } catch (error: SecurityException) {
            OutboxLoad.Unreadable(error.message ?: error.javaClass.simpleName)
        }
    }

    fun load(): List<OutboxEntry> = when (val loaded = inspect()) {
        is OutboxLoad.Loaded -> loaded.entries
        OutboxLoad.Missing, is OutboxLoad.Unreadable -> emptyList()
    }

    fun save(entries: List<OutboxEntry>) {
        val target = dataRoot.outboxFile
        Files.createDirectories(target.parent)
        val temporary = target.resolveSibling("${target.fileName}.tmp")
        try {
            writeLines(temporary, entries.map(::formatLine))
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (failure: Throwable) {
            // D-A-525: clean up partial .tmp file on write/move failure.
            runCatching { Files.deleteIfExists(temporary) }
            throw failure
        }
    }

    /**
     * Recovery after an abnormal stop; also re-persists the corrected entries.
     *
     * An unreadable outbox is never re-persisted (D-A-403): returning an empty queue
     * and saving it would erase every unconfirmed message on a transient read error.
     * The outcome carries [RecoveryOutcome.readError] so the service can refuse to start.
     */
    fun recoverOnStartup(): RecoveryOutcome = when (val loaded = inspect()) {
        is OutboxLoad.Unreadable -> RecoveryOutcome(
            entries = emptyList(),
            resetInFlight = 0,
            downgradedUnacked = 0,
            readError = loaded.reason,
        )

        OutboxLoad.Missing -> RecoveryOutcome(
            entries = emptyList(),
            resetInFlight = 0,
            downgradedUnacked = 0,
        )

        is OutboxLoad.Loaded -> {
            val outcome = openchat.server.android.lifecycle.OutboxRecovery.recover(loaded.entries)
            // A failed rewrite must not escape into the service callback (D-A-453):
            // Service.onStartCommand runs on the main thread, so an IOException here
            // would crash the process instead of surfacing the usual FAILED state.
            // Reuse the unreadable-queue channel: refuse to start, keep the disk
            // file as it was, and let handleStart report the failure.
            val writeError = runCatching { save(outcome.entries) }.exceptionOrNull()
            if (writeError == null) {
                outcome
            } else {
                openchat.server.android.lifecycle.RecoveryOutcome(
                    entries = emptyList(),
                    resetInFlight = 0,
                    downgradedUnacked = 0,
                    readError = "未确认队列无法重写，已停止启动以保护数据：" +
                        (writeError.message ?: writeError.javaClass.simpleName),
                )
            }
        }
    }

    fun parseLine(line: String): OutboxEntry? {
        val parts = line.split('|')
        if (parts.size != 3) return null
        val messageId = parts[0].trim()
        if (messageId.isEmpty()) return null
        val state = DeliveryState.entries.firstOrNull { it.name == parts[1].trim() } ?: return null
        val rawSequence = parts[2].trim()
        val sequence = if (rawSequence.isEmpty() || rawSequence == "-") {
            null
        } else {
            // D-A-525: a non-numeric or non-positive sequence token is file corruption,
            // never a valid "absent sequence" (preserves D-A-419 fail-closed recovery).
            val parsed = rawSequence.toLongOrNull() ?: return null
            if (parsed <= 0) return null
            parsed
        }
        return try {
            OutboxEntry(messageId, state, sequence)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun formatLine(entry: OutboxEntry): String =
        "${entry.messageId}|${entry.state.name}|${entry.serverSequence ?: "-"}"
}
