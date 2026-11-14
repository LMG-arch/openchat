package openchat.mockagent

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * mock-agent 文字闭环核心逻辑单元测试（T-P2-10）：信封判定（去重 H20 / 类型过滤 /
 * 自回环守卫）与回复请求体构造。端到端全链路验收（真实进程 + 真实 TCP）在
 * server-jvm MockAgentLoopE2ETest，本测试只锁纯函数语义。
 */
class AgentLoopTest {

    private fun options(accountId: String = "agent-1") = Options(
        baseUrl = "http://127.0.0.1:7000",
        token = "token",
        accountId = accountId,
        replyText = "已收到",
        channel = Options.Channel.BOTH,
        callbackPort = 8443,
        callbackHost = "127.0.0.1",
        callbackKeyPemPath = null,
        callbackCertPemPath = null,
    )

    private fun loop(accountId: String = "agent-1"): AgentLoop =
        AgentLoop(options(accountId), PrintStream(ByteArrayOutputStream()))

    private fun envelope(
        eventId: String,
        eventType: String = "message.created",
        actor: String? = "human-1",
    ): String = buildString {
        append("{")
        append("\"event_id\":\"$eventId\"")
        append(",\"event_type\":\"$eventType\"")
        if (actor != null) append(",\"actor_account_id\":\"$actor\"")
        append("}")
    }

    @Test
    fun `message created from another account asks for a reply`() {
        loop().decide(envelope("evt-1")).shouldBeInstanceOf<AgentLoop.Decision.Reply>()
            .toAccountId shouldBe "human-1"
    }

    @Test
    fun `same event id is deduplicated regardless of arriving channel`() {
        val agent = loop()
        agent.decide(envelope("evt-1")).shouldBeInstanceOf<AgentLoop.Decision.Reply>()
        agent.decide(envelope("evt-1")).shouldBeInstanceOf<AgentLoop.Decision.Duplicate>()
    }

    @Test
    fun `events from self are ignored to bound the reply loop`() {
        loop().decide(envelope("evt-2", actor = "agent-1"))
            .shouldBeInstanceOf<AgentLoop.Decision.Ignore>()
            .reason shouldBe "actor 是自身（回环守卫）"
    }

    @Test
    fun `non message events are seen but not replied`() {
        loop().decide(envelope("evt-3", eventType = "message.recalled"))
            .shouldBeInstanceOf<AgentLoop.Decision.Ignore>()
    }

    @Test
    fun `malformed envelopes are rejected without crashing the loop`() {
        val agent = loop()
        agent.decide("not-json").shouldBeInstanceOf<AgentLoop.Decision.Malformed>()
        agent.decide("""{"event_type":"message.created"}""").shouldBeInstanceOf<AgentLoop.Decision.Malformed>()
        // 坏信封不得消耗合法事件的去重资格（各自独立判定）
        agent.decide(envelope("evt-4")).shouldBeInstanceOf<AgentLoop.Decision.Reply>()
    }

    @Test
    fun `reply request body carries recipient and content in contract shape`() {
        AgentLoop.replyRequestBody("已收到", "human-1") shouldBe
            """{"to_account_id":"human-1","content":"已收到"}"""
        // 正文中的引号必须转义，产出仍是合法 JSON
        val body = AgentLoop.replyRequestBody("说\"你好\"", "human-1")
        kotlinx.serialization.json.Json.parseToJsonElement(body)
    }

    @Test
    fun `media payload yields media ref and text payload yields null`() {
        // 媒体消息载荷（CHG-011 MessageCreatedPayload）：信封 payload 字段携带 media 段
        val mediaEnvelope = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"event_id":"evt-9","event_type":"message.created","actor_account_id":"human-1",""" +
                """"payload":{"message_id":"m-1","type":"image","server_seq":7,"media":{""" +
                """"media_id":"md-1","media_type":"image","format":"png","byte_size":33,""" +
                """"position":0,"sha256":"abc123"}}}""",
        ).jsonObject
        AgentLoop.mediaRefOf(mediaEnvelope) shouldBe AgentLoop.MediaRef("md-1", "abc123")

        // 文字消息：无 media 段 → null（不触发媒体读取）
        val textEnvelope = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"event_id":"evt-9","event_type":"message.created","actor_account_id":"human-1",""" +
                """"payload":{"message_id":"m-1","type":"text","server_seq":7}}""",
        ).jsonObject
        AgentLoop.mediaRefOf(textEnvelope) shouldBe null

        // 缺 payload / 缺 media_id：null（不崩溃不误读）
        AgentLoop.mediaRefOf(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"event_id":"evt-9","event_type":"message.created"}""",
        ).jsonObject) shouldBe null
        val brokenMedia = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"event_id":"evt-9","payload":{"type":"image","media":{}}}""",
        ).jsonObject
        AgentLoop.mediaRefOf(brokenMedia) shouldBe null
    }

    @Test
    fun `pem body strips armor lines and keeps base64 content`() {
        val begin = "-".repeat(5) + "BEGIN CERTIFICATE" + "-".repeat(5)
        val end = "-".repeat(5) + "END CERTIFICATE" + "-".repeat(5)
        CallbackServer.pemBody("$begin\nAAEC\n\nQQID\n$end\n") shouldBe "AAECQQID"
    }

    @Test
    fun `ws url rewrites scheme and keeps path`() {
        options().wsUrl("/ws/agent/v1") shouldBe "ws://127.0.0.1:7000/ws/agent/v1"
        options().callbackUrl() shouldBe "https://127.0.0.1:8443/callback"
    }
}
