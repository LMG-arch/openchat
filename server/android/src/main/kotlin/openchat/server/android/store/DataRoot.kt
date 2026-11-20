package openchat.server.android.store

import java.nio.file.Path
import java.nio.file.Paths

class DataRootViolation(message: String) : IllegalArgumentException(message)

/**
 * The single persistent root for the phone server (AC-24): every persisted file must
 * live below it, nothing may be written beside it. Only fixed child names are exposed,
 * so no caller can escape the root through `..`, separators or absolute paths.
 */
class DataRoot private constructor(val root: Path) {
    private val normalized: Path = root.normalize()

    init {
        if (!root.isAbsolute) throw DataRootViolation("data root must be an absolute path: $root")
        if (normalized.nameCount == 0) throw DataRootViolation("data root must not be a filesystem root: $root")
    }

    /** Validates a caller-supplied name as a direct child of the root. */
    fun resolve(name: String): Path {
        if (name.isBlank()) throw DataRootViolation("child name must not be blank")
        if (name == "." || name == ".." || name.contains("..")) {
            throw DataRootViolation("child name must not traverse: $name")
        }
        if (name.contains('/') || name.contains('\\')) {
            throw DataRootViolation("child name must not contain a path separator: $name")
        }
        val candidate = normalized.resolve(name).normalize()
        if (candidate.parent != normalized) throw DataRootViolation("child escapes data root: $name")
        return candidate
    }

    /** True when [candidate] is strictly inside the root. */
    fun contains(candidate: Path): Boolean {
        val absolute = candidate.normalize()
        return absolute != normalized && absolute.startsWith(normalized)
    }

    val serverDirectory: Path = resolve("server")
    val databaseDirectory: Path = resolve("database")
    val mediaDirectory: Path = resolve("media")
    val logsDirectory: Path = resolve("logs")

    val stateFile: Path = serverDirectory.resolve("state.properties")
    val outboxFile: Path = serverDirectory.resolve("outbox.txt")

    companion object {
        const val DIRECTORY_SERVER = "server"
        const val DIRECTORY_DATABASE = "database"
        const val DIRECTORY_MEDIA = "media"
        const val DIRECTORY_LOGS = "logs"
        const val STATE_FILE = "state.properties"
        const val OUTBOX_FILE = "outbox.txt"

        fun of(raw: String): DataRoot {
            if (raw.isBlank()) throw DataRootViolation("data root must not be blank")
            return DataRoot(Paths.get(raw))
        }

        fun of(path: Path): DataRoot = DataRoot(path)
    }
}
