package openchat.server.android.lifecycle

/** Network address the phone server binds to. */
data class ServerAddress(val host: String, val port: Int) {
    init {
        require(host.isNotBlank()) { "host must not be blank" }
        require(port in 1..65535) { "port must be within 1..65535" }
    }

    val display: String get() = "$host:$port"

    override fun toString(): String = display

    companion object {
        /** Parses `host:port`; returns null instead of throwing so callers can surface a readable error. */
        fun parse(raw: String): ServerAddress? {
            val trimmed = raw.trim()
            val separator = trimmed.lastIndexOf(':')
            if (separator <= 0 || separator == trimmed.length - 1) return null
            val port = trimmed.substring(separator + 1).toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            val host = trimmed.substring(0, separator).trim()
            if (host.isEmpty()) return null
            return ServerAddress(host, port)
        }
    }
}

enum class ServerPhase { STOPPED, STARTING, RUNNING, STOPPING, FAILED }

/** Why a lifecycle transition was refused. Never throws; the caller decides how to surface it. */
sealed interface TransitionRejection {
    /** Android 12+ forbids starting a foreground service from the background: a visible page must trigger it. */
    data object NotUserInitiated : TransitionRejection
    data object AlreadyActive : TransitionRejection
    data object NotStoppable : TransitionRejection
    data class UnexpectedPhase(val phase: ServerPhase, val expected: Set<ServerPhase>) : TransitionRejection
}

data class ServerLifecycleState(
    val phase: ServerPhase = ServerPhase.STOPPED,
    val requested: ServerAddress? = null,
    val bound: ServerAddress? = null,
    val lastError: String? = null,
    val userStopped: Boolean = false,
    val generation: Long = 0,
) {
    val isActive: Boolean get() = phase == ServerPhase.STARTING || phase == ServerPhase.RUNNING
}

sealed interface LifecycleChange {
    val state: ServerLifecycleState

    data class Applied(override val state: ServerLifecycleState) : LifecycleChange

    data class Rejected(
        override val state: ServerLifecycleState,
        val reason: TransitionRejection,
    ) : LifecycleChange
}

/**
 * Foreground-service lifecycle. Pure Kotlin so the rules are unit-testable without Android:
 * a crash always lands in [ServerPhase.FAILED] and never leaves the server looking alive,
 * and only a user-initiated start may bring it up.
 */
class ServerLifecycle(initial: ServerLifecycleState = ServerLifecycleState()) {
    /**
     * D-A-515: network callbacks read this snapshot off the main thread while commands
     * transition it, so the reference must be volatile. Without visibility a callback can
     * still evaluate against a pre-FAILED phase after the failure reason was published and
     * clear it again; the notice holder only serializes the read-modify-write itself.
     */
    @Volatile
    var state: ServerLifecycleState = initial
        private set

    fun start(address: ServerAddress, userInitiated: Boolean): LifecycleChange {
        if (!userInitiated) return reject(TransitionRejection.NotUserInitiated)
        if (state.phase == ServerPhase.STARTING ||
            state.phase == ServerPhase.RUNNING ||
            state.phase == ServerPhase.STOPPING
        ) {
            return reject(TransitionRejection.AlreadyActive)
        }
        state = state.copy(
            phase = ServerPhase.STARTING,
            requested = address,
            bound = null,
            lastError = null,
            userStopped = false,
            generation = state.generation + 1,
        )
        return LifecycleChange.Applied(state)
    }

    fun started(bound: ServerAddress): LifecycleChange {
        if (state.phase != ServerPhase.STARTING) {
            return reject(TransitionRejection.UnexpectedPhase(state.phase, setOf(ServerPhase.STARTING)))
        }
        state = state.copy(phase = ServerPhase.RUNNING, bound = bound, lastError = null)
        return LifecycleChange.Applied(state)
    }

    fun startFailed(reason: String): LifecycleChange {
        if (state.phase != ServerPhase.STARTING) {
            return reject(TransitionRejection.UnexpectedPhase(state.phase, setOf(ServerPhase.STARTING)))
        }
        state = state.copy(phase = ServerPhase.FAILED, bound = null, lastError = reason, userStopped = false)
        return LifecycleChange.Applied(state)
    }

    fun stop(): LifecycleChange {
        if (state.phase != ServerPhase.STARTING && state.phase != ServerPhase.RUNNING) {
            return reject(TransitionRejection.NotStoppable)
        }
        state = state.copy(phase = ServerPhase.STOPPING, userStopped = true)
        return LifecycleChange.Applied(state)
    }

    fun stopped(): LifecycleChange {
        if (state.phase != ServerPhase.STOPPING) {
            return reject(TransitionRejection.UnexpectedPhase(state.phase, setOf(ServerPhase.STOPPING)))
        }
        state = state.copy(phase = ServerPhase.STOPPED, bound = null)
        return LifecycleChange.Applied(state)
    }

    /** Abnormal stop (process death, engine fault). Queue and data stay on disk for recovery. */
    fun crash(reason: String): LifecycleChange {
        if (state.phase != ServerPhase.STARTING && state.phase != ServerPhase.RUNNING) {
            return reject(
                TransitionRejection.UnexpectedPhase(
                    state.phase,
                    setOf(ServerPhase.STARTING, ServerPhase.RUNNING),
                ),
            )
        }
        state = state.copy(phase = ServerPhase.FAILED, bound = null, lastError = reason, userStopped = false)
        return LifecycleChange.Applied(state)
    }

    private fun reject(reason: TransitionRejection): LifecycleChange.Rejected =
        LifecycleChange.Rejected(state, reason)
}
