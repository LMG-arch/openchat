package openchat.server.android.store

import java.nio.file.Path

/**
 * Chooses the data root for one service command (D-A-449).
 *
 * A command that carries no explicit root must not silently fall back to the default
 * root once one has already been chosen. Notification actions do carry the extra, but
 * `stopIntent` / `restartIntent` callers (and any command redelivered without it) may
 * not; falling back would re-point the state and outbox stores at another directory
 * while the live runtime keeps the original one. The lifecycle state would then be
 * persisted into the wrong root (leaving the real root with a stale "still running"
 * record that the next launch reads as an abnormal stop) and the outbox of the wrong
 * root could be recovered/overwritten.
 *
 * Precedence: explicit non-blank [requested] > already configured [current] > [defaultPath].
 */
object DataRootSelection {
    fun choose(requested: String?, current: Path?, defaultPath: String): DataRoot {
        val explicit = requested?.takeIf { it.isNotBlank() }
        return DataRoot.of(explicit ?: current?.toString() ?: defaultPath)
    }
}
