package openchat.server.android.lifecycle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OutboxRecoveryTest {
    @Test
    fun `in-flight send returns to pending`() {
        val outcome = OutboxRecovery.recover(listOf(OutboxEntry("msg-1", DeliveryState.SENDING)))

        assertEquals(1, outcome.resetInFlight)
        assertEquals(DeliveryState.PENDING, outcome.entries.single().state)
        assertEquals("msg-1", outcome.entries.single().messageId)
        assertFalse(OutboxRecovery.canReportDelivered(outcome.entries.single()))
    }

    @Test
    fun `delivered without server sequence is downgraded`() {
        val outcome = OutboxRecovery.recover(listOf(OutboxEntry("msg-2", DeliveryState.DELIVERED)))

        assertEquals(1, outcome.downgradedUnacked)
        assertEquals(DeliveryState.PENDING, outcome.entries.single().state)
        assertEquals(0, outcome.confirmedDelivered)
    }

    @Test
    fun `delivered with server sequence stays delivered`() {
        val entry = OutboxEntry("msg-3", DeliveryState.DELIVERED, serverSequence = 42)
        val outcome = OutboxRecovery.recover(listOf(entry))

        assertEquals(DeliveryState.DELIVERED, outcome.entries.single().state)
        assertEquals(42L, outcome.entries.single().serverSequence)
        assertEquals(1, outcome.confirmedDelivered)
        assertTrue(OutboxRecovery.canReportDelivered(outcome.entries.single()))
    }

    @Test
    fun `pending and failed entries are untouched`() {
        val entries = listOf(
            OutboxEntry("msg-4", DeliveryState.PENDING),
            OutboxEntry("msg-5", DeliveryState.FAILED),
        )
        val outcome = OutboxRecovery.recover(entries)

        assertEquals(entries, outcome.entries)
        assertEquals(0, outcome.resetInFlight)
        assertEquals(0, outcome.downgradedUnacked)
    }

    @Test
    fun `recovery is idempotent`() {
        val first = OutboxRecovery.recover(
            listOf(
                OutboxEntry("msg-6", DeliveryState.SENDING),
                OutboxEntry("msg-7", DeliveryState.DELIVERED),
            ),
        )
        val second = OutboxRecovery.recover(first.entries)

        assertEquals(first.entries, second.entries)
        assertEquals(0, second.resetInFlight)
        assertEquals(0, second.downgradedUnacked)
    }

    @Test
    fun `server sequence is required to claim delivery`() {
        assertFalse(OutboxEntry("msg-8", DeliveryState.DELIVERED).confirmedDelivered)
        assertFalse(OutboxEntry("msg-9", DeliveryState.PENDING, serverSequence = 7).confirmedDelivered)
        assertTrue(OutboxEntry("msg-10", DeliveryState.DELIVERED, serverSequence = 7).confirmedDelivered)
    }

    @Test
    fun `blank message id and non positive sequence are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { OutboxEntry(" ", DeliveryState.PENDING) }
        assertThrows(IllegalArgumentException::class.java) {
            OutboxEntry("msg-11", DeliveryState.DELIVERED, serverSequence = 0)
        }
    }

    @Test
    fun `mixed queue keeps one entry per message id`() {
        val outcome = OutboxRecovery.recover(
            listOf(
                OutboxEntry("msg-12", DeliveryState.SENDING),
                OutboxEntry("msg-13", DeliveryState.DELIVERED, serverSequence = 3),
                OutboxEntry("msg-14", DeliveryState.DELIVERED),
            ),
        )

        assertEquals(3, outcome.entries.size)
        assertEquals(3, outcome.entries.map { it.messageId }.distinct().size)
        assertEquals(1, outcome.resetInFlight)
        assertEquals(1, outcome.downgradedUnacked)
        assertEquals(1, outcome.confirmedDelivered)
    }
}
