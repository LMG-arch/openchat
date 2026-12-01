package openchat.server.android.lifecycle

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerStopPolicyTest {
    @Test
    fun `stopping the latest start removes the foreground notification`() {
        assertTrue(ServerStopPolicy.removeForegroundNotification(stopSelfResult = true))
    }

    @Test
    fun `stop deferred to a queued start keeps the foreground notification`() {
        assertFalse(ServerStopPolicy.removeForegroundNotification(stopSelfResult = false))
    }
}
