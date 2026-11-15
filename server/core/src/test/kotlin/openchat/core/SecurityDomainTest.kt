package openchat.core

import io.kotest.matchers.shouldBe
import openchat.core.event.WebhookSignature
import org.junit.jupiter.api.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec

/**
 * 安全测试集的域层断言（T-P5-09 / 规格 14 节 SEC-004，以及 SEC-002 / SEC-018 的域层面）。
 *
 * 落位说明：计划书 9.1 把行为断言放在 `tests/security/`（触发时机 P1 / P5 / P8），
 * 而 `tests/` 下的 Kotlin 域测试按模块归属放 `server/core/src/test`（与既有
 * `server/core/src/test/.../event` 目录同一约定）；覆盖映射表
 * `docs/security/sec-coverage.md` 与守卫 `tests/security/test_sec_coverage.py`
 * 共同登记「SEC-004 的断言在哪个类的哪个用例」。
 */
class SecurityDomainTest {

    private val identity = WebhookSignature.SignedIdentity(
        eventId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0001",
        eventType = "message.created",
        eventVersion = 1,
        serverId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999",
        occurredAt = "2026-11-15T09:00:00.000Z",
        serverCursor = 42,
        recipientAccountId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0002",
        actorAccountId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0003",
        source = "app",
        resourceType = "message",
        resourceId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0004",
        traceId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0005",
    )

    private val keys = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private val signer = WebhookSignature.signerFor(keys.private)
    private val nowSeconds = 1_763_000_000L

    /** SEC-004：签名 / 时间戳 / 防重放三要素齐全时才接受；任一被篡改整体拒绝。 */
    @Test
    fun `sec004 webhook signature verifies only when identity timestamp and freshness all hold`() {
        val signature = signer.sign(nowSeconds, identity)
        // 正例：字段、时间戳、新鲜度全对 → 验签通过
        WebhookSignature.verify(keys.public, identity, signature, nowSeconds) shouldBe true
        // 窗口边界：|now - t| ≤ 300s 仍通过
        WebhookSignature.verify(
            keys.public, identity, signature, nowSeconds + WebhookSignature.REPLAY_WINDOW_SECONDS,
        ) shouldBe true

        // 防重放：超过窗口即拒绝（旧信封不能重放）
        WebhookSignature.verify(
            keys.public, identity, signature, nowSeconds + WebhookSignature.REPLAY_WINDOW_SECONDS + 1,
        ) shouldBe false
        // 时间戳本身被改写（把信封里的 t= 改大 / 改小）：签名串随之改变，验签失败
        val tamperedTimestamp = "t=" + (nowSeconds + 1) + "," + signature.substringAfter(",")
        WebhookSignature.verify(keys.public, identity, tamperedTimestamp, nowSeconds) shouldBe false

        // 身份字段任何一项被篡改即拒绝（伪造作者 / 换投递对象 / 换资源）
        WebhookSignature.verify(keys.public, identity.copy(eventId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9998"), signature, nowSeconds) shouldBe false
        WebhookSignature.verify(keys.public, identity.copy(actorAccountId = identity.recipientAccountId), signature, nowSeconds) shouldBe false
        WebhookSignature.verify(keys.public, identity.copy(recipientAccountId = identity.actorAccountId), signature, nowSeconds) shouldBe false
        WebhookSignature.verify(keys.public, identity.copy(serverCursor = 43), signature, nowSeconds) shouldBe false
        WebhookSignature.verify(keys.public, identity.copy(resourceId = identity.eventId), signature, nowSeconds) shouldBe false

        // 坏格式 / 空值 / 另一把私钥签出的签名：全部 false（不区分失败原因，不泄露细节）
        WebhookSignature.verify(keys.public, identity, "not-a-signature", nowSeconds) shouldBe false
        WebhookSignature.verify(keys.public, identity, "", nowSeconds) shouldBe false
        WebhookSignature.verify(keys.public, identity, "t=abc,v1=zzz", nowSeconds) shouldBe false
        val otherSigner = WebhookSignature.signerFor(
            KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().private,
        )
        WebhookSignature.verify(keys.public, identity, otherSigner.sign(nowSeconds, identity), nowSeconds) shouldBe false
    }

    /** SEC-004：签名串格式固定为 `t=<unix秒>,v1=<base64>`，防重放窗口常量为 300 秒。 */
    @Test
    fun `sec004 signature wire format and replay window are fixed`() {
        WebhookSignature.REPLAY_WINDOW_SECONDS shouldBe 300L
        val signature = signer.sign(nowSeconds, identity)
        val parsed = WebhookSignature.parse(signature)
        parsed shouldBe (nowSeconds to parsed!!.second)
        WebhookSignature.parse("t=1,v1=") shouldBe null
        WebhookSignature.parse("12345") shouldBe null
        WebhookSignature.isFresh(nowSeconds, nowSeconds) shouldBe true
        WebhookSignature.isFresh(nowSeconds, nowSeconds + 301) shouldBe false
        // 规范签名串把身份字段逐行纳入：改任一字段都改变待签名内容
        val canonical = WebhookSignature.signedString(nowSeconds, identity)
        canonical.startsWith("t=$nowSeconds\n") shouldBe true
        canonical.contains(identity.eventId) shouldBe true
        canonical.contains(identity.traceId) shouldBe true
    }
}
