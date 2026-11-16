package openchat.relay

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * 公共中继的额度与滥用控制（T-P7-05 / 规格 10.10「可靠性与滥用控制」777—784 行 / AC-32）。
 *
 * 覆盖规格 782 对公共中继的四项义务里可机械校验的三项（联系方式在启动日志与部署文档）：
 * 注册机制（运营者票据）、滥用封禁（清单 + 连续失败阈值）、流量与速率限制。
 *
 * 判据形状刻意保持「零新增错误码」：封禁复用 `OCH-3005`，额度与速率复用 `OCH-5003`。
 */
class RelayAbuseControlTest {

    private val serverA = "0192f3a4-5b6c-7d8e-9f01-234567890abc"
    private val serverB = "0192f3a4-5b6c-7d8e-9f01-234567890abd"
    private val keyA = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE-fake-identity-public-key"
    private val keyB = "{{SECRET_9jpzwmwu}}"
    private val fingerprint = "sha256:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"

    private fun limits(rate: Long? = null) = RelayLimits(
        maxConnectionsPerServer = 2,
        maxBytesPerServer = 8L * 1024 * 1024,
        leaseSeconds = 60,
        maxBytesPerSecondPerServer = rate,
    )

    // ---------- 1) 滥用封禁：封禁态在所有入口一律拒绝，错误码沿用既有 OCH-3005 ----------

    @Test
    fun `banned server id is rejected on every control and data plane entry`() {
        val abuse = RelayAbuseControl(RelayAbuseLimits(bannedServerIds = setOf(serverA)))
        val registry = RelayRegistry(limits(), abuse = abuse)

        val onRegister = shouldThrow<RelayException> {
            registry.register(serverA, keyA, fingerprint, "self_hosted", null)
        }
        onRegister.code shouldBe "OCH-3005"
        onRegister.httpStatus shouldBe 403

        val onHeartbeat = shouldThrow<RelayException> { registry.heartbeat(serverA) }
        onHeartbeat.code shouldBe "OCH-3005"

        val onEndpoint = shouldThrow<RelayException> { registry.endpoint(serverA) }
        onEndpoint.code shouldBe "OCH-3005"

        val onDeregister = shouldThrow<RelayException> { registry.deregister(serverA) }
        onDeregister.code shouldBe "OCH-3005"

        val onTunnel = shouldThrow<RelayException> { registry.openConnection(serverA, "any-token") }
        onTunnel.code shouldBe "OCH-3005"

        // 封禁只针对该身份，其它身份完全不受影响（不误伤）
        registry.register(serverB, keyB, fingerprint, "official_public", "relay.example.net").serverId shouldBe serverB

        // 审计流水只记连接元数据，且次数与拒绝次数一致
        abuse.countOf(RelayAbuseEvent.Kind.REJECTED_WHILE_BANNED) shouldBe 5
        abuse.auditEvents().all { it.serverId == serverA } shouldBe true
    }

    // ---------- 2) 连续认证失败达阈值自动封禁 ----------

    @Test
    fun `consecutive auth failures auto ban and are recorded in the audit trail`() {
        val abuse = RelayAbuseControl(RelayAbuseLimits(authFailureBanThreshold = 3))
        val registry = RelayRegistry(limits(), abuse = abuse)

        val registration = registry.register(serverA, keyA, fingerprint, "self_hosted", null)
        val realToken = registration.tunnelToken

        repeat(2) {
            shouldThrow<RelayException> { registry.openConnection(serverA, "wrong-token") }.code shouldBe "OCH-2006"
        }
        abuse.isBanned(serverA) shouldBe false

        // 第三次错误票据触发自动封禁
        shouldThrow<RelayException> { registry.openConnection(serverA, "wrong-token") }.code shouldBe "OCH-2006"
        abuse.isBanned(serverA) shouldBe true
        abuse.countOf(RelayAbuseEvent.Kind.AUTO_BANNED) shouldBe 1

        // 封禁后即使出示正确的隧道票据也被拒（封禁优先于票据校验）
        shouldThrow<RelayException> { registry.openConnection(serverA, realToken) }.code shouldBe "OCH-3005"

        // 运营者解封后恢复正常，且失败计数一并清零
        abuse.unban(serverA)
        abuse.isBanned(serverA) shouldBe false
        registry.openConnection(serverA, realToken).serverId shouldBe serverA
        abuse.countOf(RelayAbuseEvent.Kind.UNBANNED) shouldBe 1
    }

    /** 认证成功清零失败计数：间歇性失败不会累积成封禁（避免运维误伤）。 */
    @Test
    fun `successful authentication resets the failure counter`() {
        val abuse = RelayAbuseControl(RelayAbuseLimits(authFailureBanThreshold = 2))
        val registry = RelayRegistry(limits(), abuse = abuse)
        val token = registry.register(serverA, keyA, fingerprint, "self_hosted", null).tunnelToken

        repeat(3) {
            shouldThrow<RelayException> { registry.openConnection(serverA, "wrong") }
            registry.openConnection(serverA, token).let { registry.closeConnection(it) }
        }
        abuse.isBanned(serverA) shouldBe false
        abuse.countOf(RelayAbuseEvent.Kind.AUTO_BANNED) shouldBe 0
    }

    // ---------- 3) 速率闸：超限显式拒绝（可重试），不静默丢弃、不误伤既有连接 ----------

    @Test
    fun `rate limit throttles explicitly and never silently drops bytes`() {
        var now = Instant.parse("2026-11-16T00:00:00Z")
        val abuse = RelayAbuseControl(
            RelayAbuseLimits(maxBytesPerSecondPerServer = 100),
            clock = { now },
        )
        val registry = RelayRegistry(limits(rate = 100), abuse = abuse)

        // 同一秒内前 100 字节放行，第 101 字节被显式拒绝（同一秒窗）
        registry.admitBytes(serverA, 60) shouldBe RelayRateDecision.Allowed
        registry.admitBytes(serverA, 40) shouldBe RelayRateDecision.Allowed
        val throttled = registry.admitBytes(serverA, 1)
        (throttled is RelayRateDecision.Throttled) shouldBe true
        throttled as RelayRateDecision.Throttled
        throttled.retryAfterSeconds shouldBe 1
        throttled.limitBytesPerSecond shouldBe 100

        // 拒绝必须留审计（手册 2.10「不得静默丢弃」）
        abuse.countOf(RelayAbuseEvent.Kind.RATE_LIMITED) shouldBe 1

        // 下一秒窗重新计数：上一秒的拒绝不冻结后续流量
        now = now.plusSeconds(1)
        registry.admitBytes(serverA, 100) shouldBe RelayRateDecision.Allowed

        // 另有身份的窗口独立（不因别人超限被误伤）
        registry.admitBytes(serverB, 100) shouldBe RelayRateDecision.Allowed
    }

    /** 未配置速率闸（自部署默认）时永不拒绝：速率是可选的公共资源保护，不是普遍限制。 */
    @Test
    fun `self hosted relay without a rate limit never throttles`() {
        val registry = RelayRegistry(limits(rate = null))
        registry.admitBytes(serverA, Long.MAX_VALUE / 4) shouldBe RelayRateDecision.Allowed
    }

    // ---------- 4) 注册机制与额度：官方公共 / 自部署同表可接入（AC-32 第一段） ----------

    @Test
    fun `official public and self hosted relays both work on the same registry`() {
        val registry = RelayRegistry(limits())

        val official = registry.register(serverA, keyA, fingerprint, "official_public", "relay.openchat.example")
        val selfHosted = registry.register(serverB, keyB, fingerprint, "self_hosted", "relay.lan.internal")
        official.serverId shouldBe serverA
        selfHosted.serverId shouldBe serverB

        registry.heartbeat(serverA).state shouldBe RelayState.ONLINE
        registry.heartbeat(serverB).state shouldBe RelayState.ONLINE

        registry.endpoint(serverA).relayType shouldBe "official_public"
        registry.endpoint(serverB).relayType shouldBe "self_hosted"

        // 注销其中一个不影响另一个（组件可替换、互不牵连）
        registry.deregister(serverA) shouldBe true
        registry.endpoint(serverA).state shouldBe RelayState.UNREGISTERED
        registry.endpoint(serverB).state shouldBe RelayState.ONLINE
    }

    /** 「明文转发」不是合法中继类型：白名单硬门禁在注册表这一层也要挡住（规格 1954）。 */
    @Test
    fun `plaintext relay type is not a legal relay type`() {
        val registry = RelayRegistry(limits())
        val error = shouldThrow<RelayException> {
            registry.register(serverA, keyA, fingerprint, "plaintext_forward", null)
        }
        error.code shouldBe "OCH-1007"
        error.message shouldNotBe null
        RelayRegistry.KNOWN_RELAY_TYPES shouldBe setOf("official_public", "self_hosted", "third_party_compatible")
        RelayRegistry.KNOWN_RELAY_TYPES.none { it.contains("plain") } shouldBe true
        RelayRegistry.KNOWN_RELAY_TYPES shouldContain "official_public"
    }
}
