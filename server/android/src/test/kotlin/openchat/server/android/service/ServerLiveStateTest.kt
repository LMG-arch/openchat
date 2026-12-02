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

    @Test
    fun `a failed start retracts the listener and publishes its reason`() {
        ServerLiveState.markRunning()

        ServerLiveState.markFailed("端口已被占用")

        // D-A-494: "failed" is not "still starting", and the UI needs the reason.
        ServerLiveState.running.value shouldBe false
        ServerLiveState.failure.value shouldBe "端口已被占用"
    }

    @Test
    fun `a successful start clears an earlier failure`() {
        ServerLiveState.markFailed("端口已被占用")

        ServerLiveState.markRunning()

        ServerLiveState.running.value shouldBe true
        ServerLiveState.failure.value shouldBe null
    }

    @Test
    fun `a retry that fails for the same reason is observable again`() {
        // D-A495: a StateFlow drops an equal write. The service clears the previous
        // reason when it accepts a new start, so a retry failing for the same cause is
        // still published instead of leaving the page on the transient starting label.
        ServerLiveState.markStopped()
        ServerLiveState.markFailed("端口已被占用")
        ServerLiveState.failure.value shouldBe "端口已被占用"

        ServerLiveState.clearFailure()
        ServerLiveState.failure.value shouldBe null
        // Clearing a failure is not a stop; only a bound socket decides liveness.
        ServerLiveState.running.value shouldBe false

        ServerLiveState.markFailed("端口已被占用")
        ServerLiveState.failure.value shouldBe "端口已被占用"
    }

    @Test
    fun `an explicit stop clears an earlier failure`() {
        ServerLiveState.markFailed("端口已被占用")

        ServerLiveState.markStopped()

        ServerLiveState.running.value shouldBe false
        ServerLiveState.failure.value shouldBe null
    }
}
