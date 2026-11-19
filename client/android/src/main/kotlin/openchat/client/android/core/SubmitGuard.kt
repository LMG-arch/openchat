package openchat.client.android.core

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Duplicate-submit protection for editing pages (appendix G).
 *
 * The first caller wins the compare-and-set; every concurrent or repeated
 * submit while the first is still running is rejected. The flag is always
 * released in [run]'s finally block, including on cancellation and failure.
 */
class SubmitGuard {
    private val inFlight = AtomicBoolean(false)

    val isSubmitting: Boolean get() = inFlight.get()

    /** @return true when this caller acquired the submit slot. */
    fun tryBegin(): Boolean = inFlight.compareAndSet(false, true)

    fun end() {
        inFlight.set(false)
    }

    suspend fun <T> run(block: suspend () -> T): T {
        if (!tryBegin()) throw DuplicateSubmitBlocked()
        try {
            return block()
        } finally {
            end()
        }
    }
}
