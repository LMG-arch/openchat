package openchat.client.android.ui

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * UI 视觉组件单测（D-A-560）：确保精致矢量菜单图标枚举与双色渐变头像调色板稳定可用。
 */
class WeChatUiKitTest {

    @Test
    fun `ImMenuIconKind 包含全部九个核心矢量图标`() {
        ImMenuIconKind.entries.map { it.name } shouldContainExactlyInAnyOrder listOf(
            "ADD_FRIEND",
            "GROUP",
            "PROFILE",
            "STATUS",
            "AGENT",
            "SERVER",
            "PHONE_SERVER",
            "THEME",
            "DELETE",
        )
    }

    @Test
    fun `avatarGradientFor 对同一 seed 稳定且覆盖多种双色渐变配色`() {
        val g1 = avatarGradientFor("alice-001")
        val g2 = avatarGradientFor("alice-001")
        g1 shouldBe g2
        g1.first shouldBe g1.first
        (g1.first != g1.second) shouldBe true

        val distinctGradients = (0 until 40).map { avatarGradientFor("seed-$it") }.toSet()
        distinctGradients.size shouldBeGreaterThanOrEqual 4
    }
}
