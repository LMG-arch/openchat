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

    /**
     * Whether a STOP command's lifecycle write can be trusted to target the root the
     * server actually uses (D-A-452).
     *
     * A fresh service instance (the process was reclaimed, then a stop command arrives)
     * has no configured root and [stopIntent] carries no extra. Falling back to the
     * default root and persisting a synthetic STOPPED state would create a second data
     * root while the real root keeps its stale "still running" record, which the next
     * launch reads back as an abnormal stop. Such a stop may remove the notification but
     * must not write lifecycle state. An explicit root, or a root already configured in
     * this process, is safe to persist.
     */
    fun stopMayPersist(requested: String?, current: Path?): Boolean =
        requested?.isNotBlank() == true || current != null
}
