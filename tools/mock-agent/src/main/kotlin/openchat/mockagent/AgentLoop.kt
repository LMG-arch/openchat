package openchat.mockagent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * mock-agent 文字闭环（T-P2-10 / AC-03）：收事件 → 按事件 ID 去重（H20）→ 对他人发来的
 * `message.created` 经 REST `POST /api/agent/v1/messages` 文字回复。
 *
 * 口径：
 * - 双通道（Webhook / WebSocket）同时收事件：投递是 at-least-once（D-A-049 / D-A-053），
 *   接收方按 event_id 去重兜底（H20 / AC-18 口径）——本类以单线程处理队列保证去重判定
 *   顺序化，同事件第二通道到达只记 DUP 不重复回复；
 * - 回复幂等键 = `reply-<event_id>`（写管线幂等语义，服务端重放返回首次结果）；
 * - 自回环守卫：`actor_account_id == 自身账号` 的事件直接忽略（自己回复产生的
 *   message.created 不会再触发回复，闭环有界）；
 * - REST 客户端为 JDK 内置 java.net.http（无第三方 SDK），认证 = Agent 凭证 Bearer
 *   （T-P2-09 / D-A-056：Agent 面仅 Agent 凭证）。
 */
class AgentLoop(
    private val options: Options,
    private val log: PrintStream,
    /** REST 面（main 装配阶段创建 Webhook 订阅复用同一客户端与凭证口径）。 */
    val rest: RestClient = RestClient(options.baseUrl),
) {
    private val processedEventIds = LinkedHashSet<String>()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mock-agent-loop").apply { isDaemon = true }
    }
    private val queue = ConcurrentLinkedQueue<Receipt>()

    /** 一条待处理的事件信封（channel 只用于日志归因，处理语义两通道完全一致）。 */
    data class Receipt(val channel: String, val envelopeText: String)

    /** 信封判定结果（纯函数便于单元测试；执行副作用由 [process] 承担）。 */
    sealed class Decision {
        /** 首次见到且需要文字回复：data = 回复目标账号（事件的 actor）。 */
        data class Reply(val toAccountId: String) : Decision()

        /** 同事件 ID 再次到达（另一通道或重投）：不重复回复（H20）。 */
        data object Duplicate : Decision()

        /** 见过但无需动作：非 message.created，或 actor 是自己。 */
        data class Ignore(val reason: String) : Decision()

        /** 信封不是合法 JSON 对象或缺关键字段：记日志后丢弃。 */
        data class Malformed(val reason: String) : Decision()
    }

    /**
     * 信封判定：去重（H20）→ 类型过滤（只对 message.created 回复）→ 自回环守卫。
     * 判定与登记在同一同步块内完成：Webhook 与 WS 到达可能交错，必须以 event_id
     * 为唯一门槛，首个到达者获得回复权。
     */
    fun decide(envelopeText: String): Decision = synchronized(processedEventIds) {
        val envelope = try {
            Json.parseToJsonElement(envelopeText).jsonObject
        } catch (exc: Exception) {
            return@synchronized Decision.Malformed("不是合法 JSON 对象")
        }
        val eventId = envelope.str("event_id")
            ?: return@synchronized Decision.Malformed("缺少 event_id")
        val eventType = envelope.str("event_type")
            ?: return@synchronized Decision.Malformed("缺少 event_type")
        val actor = envelope.str("actor_account_id")
        if (!processedEventIds.add(eventId)) return@synchronized Decision.Duplicate
        when {
            eventType != "message.created" -> Decision.Ignore("事件类型 $eventType 不在回复面")
            actor == null -> Decision.Ignore("message.created 缺少 actor_account_id")
            actor == options.accountId -> Decision.Ignore("actor 是自身（回环守卫）")
            else -> Decision.Reply(actor)
        }
    }

    /** 双通道入口：入队即返回（回调线程不得阻塞投递响应），处理在单线程执行器内顺序化。 */
    fun enqueue(receipt: Receipt) {
        queue.add(receipt)
        executor.execute { drain() }
    }

    private fun drain() {
        while (true) {
            val receipt = queue.poll() ?: return
            process(receipt)
        }
    }

    private fun process(receipt: Receipt) {
        val envelope = try {
            Json.parseToJsonElement(receipt.envelopeText).jsonObject
        } catch (exc: Exception) {
            log.println("MOCKAGENT ERROR channel=${receipt.channel} reason=信封解析失败")
            return
        }
        val eventId = envelope.str("event_id") ?: "(missing)"
        val eventType = envelope.str("event_type") ?: "(missing)"
        when (val decision = decide(receipt.envelopeText)) {
            is Decision.Reply -> {
                log.println(
                    "MOCKAGENT EVENT channel=${receipt.channel} event_id=$eventId " +
                        "type=$eventType actor=${decision.toAccountId}",
                )
                // 媒体消息（FR-MED-006 / 规格 211 行 / AC-04 场景 B）：载荷 media 段给出
                // 受控访问方式与必要元数据——按引用派生授权经 GET /media/{media_id}/content
                // 读取，并以载荷 SHA-256 与 X-Openchat-Media-Sha256 同源校验值核对完整性。
                mediaRefOf(envelope)?.let { ref -> fetchMedia(eventId, ref) }
                reply(eventId, decision.toAccountId)
            }
            Decision.Duplicate ->
                log.println("MOCKAGENT DUP channel=${receipt.channel} event_id=$eventId")
            is Decision.Ignore ->
                log.println(
                    "MOCKAGENT IGNORED channel=${receipt.channel} event_id=$eventId " +
                        "reason=${decision.reason}",
                )
            is Decision.Malformed ->
                log.println(
                    "MOCKAGENT MALFORMED channel=${receipt.channel} reason=${decision.reason}",
                )
        }
    }

    /** 文字回复：REST POST /api/agent/v1/messages（幂等键 reply-<event_id>）。 */
    private fun reply(eventId: String, toAccountId: String) {
        val body = replyRequestBody(options.replyText, toAccountId)
        val result = rest.post(
            path = "/api/agent/v1/messages",
            token = options.token,
            idempotencyKey = "reply-$eventId",
            body = body,
        )
        if (result.isSuccess) {
            log.println("MOCKAGENT REPLIED event_id=$eventId http_status=${result.statusCode}")
        } else {
            log.println(
                "MOCKAGENT REPLY_FAILED event_id=$eventId http_status=${result.statusCode} " +
                    "detail=${result.body?.take(200)}",
            )
        }
    }

    /** 媒体受控读取：GET /api/agent/v1/media/{media_id}/content + 载荷校验值逐字节核对。 */
    private fun fetchMedia(eventId: String, ref: MediaRef) {
        val result = rest.getBytes("/api/agent/v1/media/${ref.mediaId}/content", options.token)
        if (result.statusCode != 200 || result.bytes == null) {
            log.println(
                "MOCKAGENT MEDIA_FETCH_FAILED event_id=$eventId media_id=${ref.mediaId} " +
                    "http_status=${result.statusCode}",
            )
            return
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(result.bytes)
        val hex = digest.joinToString("") { "%02x".format(it) }
        val ok = ref.sha256 != null && hex == ref.sha256
        log.println(
            "MOCKAGENT MEDIA event_id=$eventId media_id=${ref.mediaId} " +
                "bytes=${result.bytes.size} sha256_ok=$ok",
        )
    }

    fun shutdown() {
        executor.shutdown()
        executor.awaitTermination(5, TimeUnit.SECONDS)
    }

    /** 媒体消息载荷引用段（CHG-011 MessageCreatedPayload：仅 image / voice 在场）。 */
    data class MediaRef(val mediaId: String, val sha256: String?)

    companion object {
        /** 回复请求体（契约 message send 形态：to_account_id + content）。 */
        fun replyRequestBody(replyText: String, toAccountId: String): String =
            """{"to_account_id":"$toAccountId","content":"${jsonEscape(replyText)}"}"""

        /**
         * 信封载荷中的媒体引用段（纯函数便于单元测试）：text 消息或缺 media 段返回 null；
         * 媒体消息返回 media_id 与发送时固化的内容校验值。载荷在信封 `payload` 字段
         * （CHG-011 MessageCreatedPayload，附录 D 开式载荷）。
         */
        fun mediaRefOf(envelope: JsonObject): MediaRef? {
            val payload = envelope["payload"] as? JsonObject ?: return null
            if (payload.str("type") == "text") return null
            val media = payload["media"] as? JsonObject ?: return null
            val mediaId = media.str("media_id") ?: return null
            return MediaRef(mediaId, media.str("sha256"))
        }

        private fun jsonEscape(text: String): String =
            text.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun JsonObject.str(field: String): String? =
            this[field]?.jsonPrimitive?.contentOrNull
    }
}

/** mock-agent 的 REST 客户端（JDK 内置 java.net.http；只覆盖本工具用到的 GET / POST）。 */
class RestClient(private val baseUrl: String) {

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    data class Result(val statusCode: Int, val body: String?) {
        val isSuccess: Boolean get() = statusCode in 200..299
    }

    /** 字节读响应（媒体受控读取用）：仅 2xx 携带字节体。 */
    class ByteResult(val statusCode: Int, val bytes: ByteArray?) {
        val isSuccess: Boolean get() = statusCode in 200..299
    }

    fun get(path: String, token: String): Result =
        exchange(requestBuilder(path).header("Authorization", "Bearer $token").build())

    fun getBytes(path: String, token: String): ByteResult = try {
        val response = client.send(
            requestBuilder(path).header("Authorization", "Bearer $token").build(),
            HttpResponse.BodyHandlers.ofByteArray(),
        )
        ByteResult(response.statusCode(), if (response.statusCode() in 200..299) response.body() else null)
    } catch (exc: Exception) {
        ByteResult(-1, null)
    }

    /**
     * 标准写请求：统一头（Bearer 凭证 / 幂等键；API 版本由 requestBuilder 统一携带）。
     * [idempotencyKey] 为空时不携带（调用方自行承担重放语义）。
     */
    fun post(path: String, token: String, idempotencyKey: String?, body: String): Result {
        val builder = requestBuilder(path)
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
        if (idempotencyKey != null) builder.header("X-Openchat-Idempotency-Key", idempotencyKey)
        return exchange(builder.POST(HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8)).build())
    }

    /** 读请求统一三头（Bearer / API 版本，T-P2-09 路由面口径——GET 同样过版本门）。 */
    private fun requestBuilder(path: String): HttpRequest.Builder =
        HttpRequest.newBuilder()
            .uri(URI.create(baseUrl.trimEnd('/') + path))
            .header("X-Openchat-Api-Version", "v1")

    private fun exchange(request: HttpRequest): Result = try {
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        Result(response.statusCode(), response.body())
    } catch (exc: Exception) {
        Result(-1, "transport exception ${exc.javaClass.simpleName}: ${exc.message ?: "无消息"}")
    }
}
