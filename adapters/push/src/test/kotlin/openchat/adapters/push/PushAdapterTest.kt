package openchat.adapters.push

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * 推送适配器 SPI / 注册表 / 降级与故障隔离单元测试（T-P5-08 / CFG-45 / CFG-46 / SEC-018）。
 *
 * 判据锚点：
 * - 注册表是 CFG-45 白名单唯一事实源：未登记标识必须失败并列出可用值（禁止偷偷改走其他厂商）；
 * - 未配置 = 合法降级：分发器返回 NotConfigured，不抛异常；
 * - 失败隔离：适配器抛出的任何异常都收敛为 Failed，绝不向上传播（规格 1937 行）；
 * - 凭证脱敏：适配器 / 请求的 toString 不含凭证明文（SEC-018 / SEC-010）。
 */
class PushAdapterTest {

    private fun request(id: String = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0001") = PushDeliveryRequest(
        notificationId = id,
        recipientAccountId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0002",
        title = "新消息",
        body = "有一条新消息",
        data = mapOf("conversation_id" to "c-1"),
    )

    @Test
    fun `registry is the closed whitelist for cfg 45 and lists available values on unknown id`() {
        PushAdapterRegistry.registeredIdentifiers() shouldContainExactly listOf(SimulatedPushAdapter.IDENTIFIER)

        val failure = shouldThrow<IllegalStateException> {
            PushAdapterRegistry.create("fcm", "credential-value")
        }
        failure.message!! shouldContain "OCH_PUSH_ADAPTER 未登记: fcm"
        failure.message!! shouldContain "可用值: simulated"

        PushAdapterRegistry.create(SimulatedPushAdapter.IDENTIFIER, "credential-value").id shouldBe "simulated"
    }

    @Test
    fun `simulated adapter is deterministic and never exposes credential`() {
        val adapter = SimulatedPushAdapter("secret-credential-CFG-04")
        val first = adapter.deliver(request())
        val second = adapter.deliver(request())
        first shouldBe second
        (first as PushDeliveryResult.Delivered).providerMessageId!!.contains("secret-credential") shouldBe false
        adapter.toString().contains("secret-credential") shouldBe false
        adapter.toString() shouldContain "credentialFingerprint="
    }

    @Test
    fun `delivery request toString omits payload values`() {
        val text = request().toString()
        text shouldContain "dataFields=1"
        text shouldNotContain "conversation_id"
        text shouldNotContain "有一条新消息"
    }

    @Test
    fun `unconfigured push is a legal no-op and never throws`() {
        val dispatcher = PushNotificationDispatcher.unconfigured()
        dispatcher.configured shouldBe false
        dispatcher.adapterId shouldBe null
        dispatcher.dispatch(request()) shouldBe PushDispatchOutcome.NotConfigured
        PushNotificationDispatcher.fromEnvironment(null, null) { null }.configured shouldBe false
        dispatcher.toString() shouldContain "not-configured"
    }

    @Test
    fun `configured push assembles from credential env name and delivers`() {
        val dispatcher = PushNotificationDispatcher.fromEnvironment(
            identifier = "simulated",
            credentialEnvName = "OCH_PUSH_TEST_CREDENTIAL",
        ) { name -> if (name == "OCH_PUSH_TEST_CREDENTIAL") "credential-value" else null }
        dispatcher.configured shouldBe true
        dispatcher.adapterId shouldBe "simulated"
        val outcome = dispatcher.dispatch(request())
        outcome::class shouldBe PushDispatchOutcome.Delivered::class
        (outcome as PushDispatchOutcome.Delivered).adapterId shouldBe "simulated"
    }

    @Test
    fun `missing credential env value degrades to unconfigured instead of pretending to work`() {
        // 防御性失败：配置不合法时不得带病启用（启动期由 OchRuntimeConfig 点名拦截）
        PushNotificationDispatcher.fromEnvironment("simulated", "OCH_PUSH_TEST_CREDENTIAL") { null }
            .configured shouldBe false
        PushNotificationDispatcher.fromEnvironment("fcm", "OCH_PUSH_TEST_CREDENTIAL") { "credential-value" }
            .configured shouldBe false
        PushNotificationDispatcher.fromEnvironment("simulated", null) { "credential-value" }
            .configured shouldBe false
    }

    @Test
    fun `adapter failure is isolated and never propagates`() {
        val throwing = object : PushAdapter {
            override val id: String = "throwing"
            override fun deliver(request: PushDeliveryRequest): PushDeliveryResult =
                throw IllegalStateException("provider exploded with credential-value")
        }
        val outcome = PushNotificationDispatcher(throwing).dispatch(request())
        val failed = outcome as PushDispatchOutcome.Failed
        failed.adapterId shouldBe "throwing"
        failed.retryable shouldBe true
        // 稳定文案：不回显异常原文（可能含凭证片段），不带堆栈
        failed.reason shouldContain "推送适配器异常"
        failed.reason.contains("credential-value") shouldBe false

        val retryable = PushNotificationDispatcher(object : PushAdapter {
            override val id: String = "retryable"
            override fun deliver(request: PushDeliveryRequest): PushDeliveryResult =
                PushDeliveryResult.Retryable("限流", retryAfterSeconds = 7)
        }).dispatch(request()) as PushDispatchOutcome.Failed
        retryable.retryable shouldBe true
        retryable.retryAfterSeconds shouldBe 7L

        val rejected = PushNotificationDispatcher(object : PushAdapter {
            override val id: String = "rejected"
            override fun deliver(request: PushDeliveryRequest): PushDeliveryResult =
                PushDeliveryResult.Rejected("目标令牌失效")
        }).dispatch(request()) as PushDispatchOutcome.Failed
        rejected.retryable shouldBe false
    }
}
