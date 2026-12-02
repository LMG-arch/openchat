package openchat.server.android.service

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * D-A-483: the service-owned live fact must start false and follow the only two
 * transitions the service performs — bound and stopped/failed.
 */
class ServerLiveStateTest {
    @Test
    fun `live state follows the service transitions`() {
        ServerLiveState.markStopped()
        ServerLiveState.running.value shouldBe false

        ServerLiveState.markRunning()
        ServerLiveState.running.value shouldBe true

        ServerLiveState.markStopped()
        ServerLiveState.running.value shouldBe false
    }
}
