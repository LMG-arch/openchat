package openchat.server.android.lifecycle

enum class DeliveryState { PENDING, SENDING, DELIVERED, FAILED }

/**
 * One queued outgoing message. [serverSequence] is the only proof of acceptance:
 * it is assigned by the server after persistence, so a client must never infer
 * "delivered" from having sent bytes.
 */
data class OutboxEntry(
    val messageId: String,
    val state: DeliveryState,
    val serverSequence: Long? = null,
) {
    init {
        require(messageId.isNotBlank()) { "messageId must not be blank" }
        require(serverSequence == null || serverSequence > 0) { "serverSequence must be positive" }
    }

    val confirmedDelivered: Boolean
        get() = state == DeliveryState.DELIVERED && serverSequence != null
}

data class RecoveryOutcome(
    val entries: List<OutboxEntry>,
    val resetInFlight: Int,
    val downgradedUnacked: Int,
    /**
     * Non-null when the durable outbox existed but could not be read (D-A-403).
     *
     * [entries] is then empty **for safety only**: the on-disk file must not be
     * overwritten and the server must refuse to start, otherwise a transient read
     * failure would silently erase the unconfirmed queue (AC-24).
     */
    val readError: String? = null,
) {
    val confirmedDelivered: Int = entries.count { it.confirmedDelivered }
}

/**
 * Recovery after an abnormal stop (AC-24). An entry interrupted mid-send is in an
 * unknown state, not a delivered state, so it goes back to PENDING. A DELIVERED entry
 * without a server sequence is likewise a claim the device cannot support and is
 * downgraded. Both cases may lead to a retry with the same idempotency key; they never
 * produce a false "delivered" report.
 */
object OutboxRecovery {
    fun recover(entries: List<OutboxEntry>): RecoveryOutcome {
        var reset = 0
        var downgraded = 0
        val recovered = entries.map { entry ->
            when {
                entry.state == DeliveryState.SENDING -> {
                    reset++
                    entry.copy(state = DeliveryState.PENDING)
                }

                entry.state == DeliveryState.DELIVERED && entry.serverSequence == null -> {
                    downgraded++
                    entry.copy(state = DeliveryState.PENDING)
                }

                else -> entry
            }
        }
        return RecoveryOutcome(recovered, reset, downgraded)
    }

    fun canReportDelivered(entry: OutboxEntry): Boolean = entry.confirmedDelivered
}
