package openchat.relay

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * 中继启动参数整数解析（D-A-391）：`envPositive` 返回 Long，旧实现直接 `.toInt()` 会静默截断——
 * `RELAY_TUNNEL_PORT=4294967296` → 0（悄悄变成临时端口）、`RELAY_LEASE_SECONDS=4294967297` → 1。
 * 纯函数 `positiveIntOrNull` 必须拒绝超界 / 非正 / 非数，只放行 `1..Int.MAX_VALUE`。
 */
class RelayConfigParseTest {

    @Test
    fun `positive int parser rejects overflow and non positive values`() {
        positiveIntOrNull("1") shouldBe 1
        positiveIntOrNull("90") shouldBe 90
        positiveIntOrNull(" 90 ") shouldBe 90
        positiveIntOrNull(Int.MAX_VALUE.toString()) shouldBe Int.MAX_VALUE

        // 旧行为会截断成 0 / 1 / 负数，这里必须整体拒绝
        for (bad in listOf(
            "2147483648",          // Int.MAX_VALUE + 1
            "4294967296",          // toInt() = 0
            "4294967297",          // toInt() = 1
            "0",
            "-1",
            "unlimited",
            "",
            "   ",
        )) {
            positiveIntOrNull(bad) shouldBe null
        }
        positiveIntOrNull(null) shouldBe null
    }
}
