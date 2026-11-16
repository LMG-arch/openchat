package openchat.relay.client

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * 重连退避判据（规格 10.10「重连」）。
 *
 * 首次重试等 `initialMillis`，之后每次乘 `multiplier`，封顶 `maxMillis`，**永不自弃**
 * （不停机、不把「连不上」伪装成「已连接」）。
 */
class ReconnectPolicyTest {

    @Test
    fun `first retry waits initial delay then doubles up to the cap`() {
        val policy = ReconnectPolicy()
        policy.delayFor(0) shouldBe 1_000
        policy.delayFor(1) shouldBe 1_000
        policy.delayFor(2) shouldBe 2_000
        policy.delayFor(3) shouldBe 4_000
        policy.delayFor(4) shouldBe 8_000
        policy.delayFor(5) shouldBe 16_000
        policy.delayFor(6) shouldBe 30_000
        policy.delayFor(10) shouldBe 30_000
        // 长期断线不自弃：任意大的尝试次数仍给出有上限的退避值
        policy.delayFor(1_000_000) shouldBe 30_000
    }

    @Test
    fun `custom policy honours its own bounds`() {
        val policy = ReconnectPolicy(initialMillis = 200, maxMillis = 640, multiplier = 2)
        policy.delayFor(1) shouldBe 200
        policy.delayFor(2) shouldBe 400
        policy.delayFor(3) shouldBe 640
        policy.delayFor(50) shouldBe 640
    }
}
