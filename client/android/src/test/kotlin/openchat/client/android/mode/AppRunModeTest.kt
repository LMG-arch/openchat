package openchat.client.android.mode

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * T-P7-03 judgement: all three modes are runnable and each maps to exactly one
 * start/client combination (spec C31 / C34).
 */
class AppRunModeTest {

    @Test
    fun `client only starts no server and keeps the client enabled`() {
        val plan = AppRunMode.CLIENT_ONLY.plan()
        plan.startsLocalServer shouldBe false
        plan.clientEnabled shouldBe true
        plan.loopbackBaseUrl shouldBe null
        plan.bindHost shouldBe null
    }

    @Test
    fun `server only starts the server on the wildcard and disables the client`() {
        val plan = AppRunMode.SERVER_ONLY.plan()
        plan.startsLocalServer shouldBe true
        plan.clientEnabled shouldBe false
        plan.loopbackBaseUrl shouldBe null
        plan.bindHost shouldBe WILDCARD_HOST
    }

    @Test
    fun `combined starts both and talks to itself over loopback`() {
        val plan = AppRunMode.COMBINED.plan()
        plan.startsLocalServer shouldBe true
        plan.clientEnabled shouldBe true
        plan.loopbackBaseUrl shouldBe "http://127.0.0.1:17650"
        plan.bindHost shouldBe LoopbackEndpoint.HOST
    }

    @Test
    fun `combined mode honours a custom port`() {
        AppRunMode.COMBINED.plan(port = 18080).loopbackBaseUrl shouldBe "http://127.0.0.1:18080"
    }

    @Test
    fun `only explicit loopback URLs are accepted`() {
        LoopbackEndpoint.isLoopback("http://127.0.0.1:17650") shouldBe true
        LoopbackEndpoint.isLoopback("http://127.0.0.1") shouldBe true
        LoopbackEndpoint.isLoopback("http://localhost:17650") shouldBe false
        LoopbackEndpoint.isLoopback("http://192.168.1.10:17650") shouldBe false
        LoopbackEndpoint.isLoopback("https://127.0.0.1:17650") shouldBe false
        LoopbackEndpoint.isLoopback("127.0.0.1:17650") shouldBe false
        LoopbackEndpoint.parseHost("http://10.0.0.2:1234/x") shouldBe "10.0.0.2"
    }

    @Test
    fun `a non-loopback URL cannot be smuggled into a plan`() {
        shouldThrow<IllegalArgumentException> {
            RunModePlan(
                mode = AppRunMode.COMBINED,
                startsLocalServer = true,
                clientEnabled = true,
                loopbackBaseUrl = "http://192.168.1.10:17650",
                bindHost = LoopbackEndpoint.HOST,
            )
        }
    }

    @Test
    fun `a client only plan cannot start a server`() {
        shouldThrow<IllegalArgumentException> {
            RunModePlan(
                mode = AppRunMode.CLIENT_ONLY,
                startsLocalServer = true,
                clientEnabled = true,
                loopbackBaseUrl = null,
            )
        }
    }

    @Test
    fun `unknown or missing persisted mode falls back to client only`() {
        AppRunMode.parse(null) shouldBe AppRunMode.CLIENT_ONLY
        AppRunMode.parse("") shouldBe AppRunMode.CLIENT_ONLY
        AppRunMode.parse("WHATEVER") shouldBe AppRunMode.CLIENT_ONLY
        AppRunMode.parse("COMBINED") shouldBe AppRunMode.COMBINED
    }

    @Test
    fun `port bounds are enforced`() {
        shouldThrow<IllegalArgumentException> { LoopbackEndpoint(0) }
        shouldThrow<IllegalArgumentException> { LoopbackEndpoint(65536) }
    }

    @Test
    fun `every init status has a readable label`() {
        ModeInitStatus.entries.forEach { it.label.isNotBlank() shouldBe true }
    }
}
