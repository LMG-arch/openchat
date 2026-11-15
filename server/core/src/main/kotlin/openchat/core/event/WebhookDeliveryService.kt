package openchat.core.event

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.conversation.GroupMembershipQuery
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.core.event.WebhookSignature.signedIdentity
import java.net.URI
import java.time.Instant

/** 单次 HTTP 投递结果（传输实现侧产出；success=false 时 detail 记失败原因摘要）。 */
data class WebhookTransportResult(val success: Boolean, val detail: String? = null)

/**
 * Webhook 传输接口（core 定义，jvm 以 java.net.http 实现并持有 CFG-14 超时）。
 * 实现必须遵守单次投递超时上限，禁止不限时等待（规格 I.6 CFG-14）。
 */
fun interface WebhookTransport {
    fun post(url: String, body: String): WebhookTransportResult
}

/** 已领取的待投递行（phase 1 事务内快照：事件 + 订阅目标 + 已累计尝试次数）。 */
private data class ClaimedDelivery(
    val eventId: String,
    val subscriptionId: String,
    val attempts: Int,
    val event: EventRow,
    val targetUrl: String?,
)

/**
 * Webhook 投递服务（T-P2-06 / 附录 E Webhook 投递状态机 / 手册 FG-15）。
 *
 * 状态机：pending / requeued → delivering → confirmed / retrying → dead（→ 手工补投 requeued）。
 * 判据锚点：
 * - 重复投递不产生新业务副作用：投递行按 (event_id, subscription_id) 主键去重（M023），
 *   补投重发同一事件 ID、同一信封内容（H20：接收方按 event_id 去重）；
 * - 乱序安全：同订阅候选按 event.server_seq 升序选取（事件流 = 全局全序，D-A-044）；
 *   补投重发的旧事件落在新事件之后属预期，接收方按 server_cursor 排序（手册 2.11）；
 * - 超时 / 退避 / 死信：传输失败按指数退避（基数 = CFG-35 建议退避秒数，附录 I 明文把
 *   Webhook 重试与死信策略列入其生效与影响；D-A-048：倍率 2^(n-1)、上限与最大尝试次数
 *   为代码常量，附录 I 无对应登记变量，不发明 OCH_ 变量）重试，预算耗尽进死信；
 * - 死信不可自动复活：恢复只有手工补投一条路（requeue 重置尝试预算，可审计）；
 * - 队列不被单 Agent 拖死（FG-15 边界）：逐投递行故障隔离——一行抛异常只记该行失败，
 *   其余行照常推进；投递目标配置非法视为不可恢复错误直接死信，不烧重试预算（D-A-050）；
 * - H07 / FR-ACC-014：接收账号的全部 Agent 凭证停用 / 吊销 / 过期后立即停止投递——
 *   候选选取直接跳过该账号（投递行留在原状态，凭证恢复后续投）；
 * - HTTP 调用不进写临界区（D-A-049）：选取 + 标记 delivering 在持锁事务内完成，
 *   HTTP POST 在锁外执行，结果推进走独立小事务；崩溃遗留的 delivering 行由下一轮
 *   dispatchDue 重投（at-least-once，接收方按 event_id 去重兜底）；
 * - 投递状态事件（T-P2-08 / D-A-051 接线）：转入死信与手工补投（dead → requeued）时
 *   同事务发射 agent.webhook_status_changed（转换驱动，dead 冻结不重复发射）；事件经
 *   [CrossChannelDeliveryPolicy] 同源豁免——不 fanout 到 Webhook 订阅（防自指死信循环），
 *   仍落 event 表由 WebSocket 通道与断线补拉消费（H20 同一事件 ID）。
 */
class WebhookDeliveryService(
    private val db: SqliteDatabase,
    private val transport: WebhookTransport,
    private val signer: WebhookEnvelopeSigner,
    /** 指数退避基数（秒）= CFG-35 OCH_LIMIT_RETRY_AFTER_SECONDS。 */
    private val backoffBaseSeconds: Long,
    private val maxAttempts: Int = MAX_DELIVERY_ATTEMPTS,
    private val maxBackoffSeconds: Long = MAX_BACKOFF_SECONDS,
    /** 状态事件发射器（注入便于测试断言发射面；缺省为 EventService 同库实例）。 */
    private val events: EventService = EventService(db),

    /** 订阅读取（状态事件的接收账号来源；FK 保证订阅行存在）。 */
    private val subscriptions: AgentSubscriptionService = AgentSubscriptionService(db),
) {
    init {
        require(backoffBaseSeconds > 0) { "Webhook 退避基数（CFG-35）必须为正整数: $backoffBaseSeconds" }
        require(maxAttempts >= 1) { "Webhook 最大尝试次数必须为正: $maxAttempts" }
        require(maxBackoffSeconds >= backoffBaseSeconds) { "Webhook 退避上限不得小于基数: $maxBackoffSeconds" }
    }

    /**
     * 推进一轮投递：选取到期候选（pending / requeued / retrying 到期 / 崩溃遗留的
     * delivering）→ 标记 delivering 并累计尝试次数 → 锁外逐行 HTTP POST → 推进终态。
     * 返回本轮处理的投递行数。
     */
    fun dispatchDue(now: String = UtcClock.now(), maxBatch: Int = 100): Int {
        require(maxBatch >= 1) { "投递批量必须为正: $maxBatch" }
        val claimed = claimDue(now, maxBatch)
        if (claimed.isEmpty()) return 0
        val outcomes = claimed.map { delivery ->
            delivery to deliverOne(delivery, Instant.parse(now).epochSecond)
        }
        settleOutcomes(outcomes, now)
        return claimed.size
    }

    /**
     * 手工补投（FG-15）：只对死信行适用（D-A-048），重置尝试预算后重新入队，
     * 由后续 dispatchDue 按同一事件 ID 重投；投递行仍按主键去重，不产生新投递行。
     */
    fun requeue(eventId: String, subscriptionId: String, now: String = UtcClock.now()) {
        val current = db.connection.prepareStatement(
            "SELECT status FROM event_delivery WHERE event_id = ? AND subscription_id = ?",
        ).use { statement ->
            statement.setString(1, eventId)
            statement.setString(2, subscriptionId)
            statement.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        } ?: throw DeliveryNotFoundException(eventId, subscriptionId)
        if (current != "dead") throw DeliveryNotDeadException(eventId, subscriptionId, current)
        db.transaction { connection ->
            val requeued = connection.prepareStatement(
                "UPDATE event_delivery SET status = 'requeued', attempts = 0, next_retry_at = NULL, " +
                    "error = NULL, updated_at = ? WHERE event_id = ? AND subscription_id = ? AND status = 'dead'",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, eventId)
                statement.setString(3, subscriptionId)
                statement.executeUpdate()
            }
            if (requeued == 1) emitStatusEvent(connection, eventId, subscriptionId, "requeued", null, now)
        }
    }

    /**
     * 按调用账号手工补投（T-P2-09 路由面）：只作用于该账号名下订阅的投递行（经订阅表
     * 服务端过滤，无跨账号操作面），同一事件跨本人多个订阅各一行全部补投（D-A-048 同
     * 口径：只对 dead 适用、重置尝试预算、同一事件 ID 不产生新投递行）。事件不存在本人
     * 投递行抛 [DeliveryNotFoundException]；本人行无死信态抛 [DeliveryNotDeadException]
     * （OCH-4005）。每次 requeue 独立事务并发射 agent.webhook_status_changed（T-P2-08）。
     * 返回本次重置为 requeued 的投递行（联事件行取类型与全局序号，T-P2-09 出参）。
     */
    fun requeueOwned(eventId: String, accountId: String, now: String = UtcClock.now()): List<AccountDeliveryRow> {
        val owned = db.connection.prepareStatement(
            "SELECT d.event_id, d.subscription_id, d.status, d.attempts, d.next_retry_at, d.error, " +
                "d.created_at, d.updated_at, e.server_seq, e.event_type FROM event_delivery d " +
                "JOIN agent_subscription s ON s.subscription_id = d.subscription_id " +
                "JOIN event e ON e.event_id = d.event_id AND e.recipient_account_id = s.account_id " +
                "WHERE d.event_id = ? AND s.account_id = ? ORDER BY d.subscription_id",
        ).use { statement ->
            statement.setString(1, eventId)
            statement.setString(2, accountId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<AccountDeliveryRow>()
                while (rs.next()) out.add(mapOwnedDelivery(rs))
                out
            }
        }
        if (owned.isEmpty()) throw DeliveryNotFoundException(eventId, accountId)
        val dead = owned.filter { it.delivery.status == "dead" }
        if (dead.isEmpty()) {
            throw DeliveryNotDeadException(
                eventId, owned.first().delivery.subscriptionId, owned.first().delivery.status,
            )
        }
        dead.forEach { requeue(eventId, it.delivery.subscriptionId, now) }
        return dead.map { row ->
            row.copy(delivery = events.delivery(eventId, row.delivery.subscriptionId) ?: row.delivery)
        }
    }

    private fun mapOwnedDelivery(rs: java.sql.ResultSet): AccountDeliveryRow = AccountDeliveryRow(
        serverSeq = rs.getLong("server_seq"),
        eventType = rs.getString("event_type"),
        delivery = DeliveryRow(
            eventId = rs.getString("event_id"),
            subscriptionId = rs.getString("subscription_id"),
            status = rs.getString("status"),
            attempts = rs.getInt("attempts"),
            nextRetryAt = rs.getString("next_retry_at"),
            error = rs.getString("error"),
            createdAt = rs.getString("created_at"),
            updatedAt = rs.getString("updated_at"),
        ),
    )

    // ---------- phase 1：持锁事务内选取并标记 delivering ----------

    private fun claimDue(now: String, maxBatch: Int): List<ClaimedDelivery> =
        db.transaction { connection ->
            val candidates = connection.prepareStatement(
                "SELECT d.event_id, d.subscription_id, d.attempts, " +
                    "e.event_type, e.event_version, e.server_id, e.occurred_at, e.server_seq, " +
                    "e.recipient_account_id, e.actor_account_id, e.source, e.resource_type, " +
                    "e.resource_id, e.signature, e.trace_id, e.payload, s.target_config " +
                    "FROM event_delivery d " +
                    "JOIN event e ON e.event_id = d.event_id " +
                    "JOIN agent_subscription s ON s.subscription_id = d.subscription_id " +
                    "WHERE s.channel = 'webhook' AND s.status = 'active' " +
                    "AND (d.status IN ('pending', 'requeued', 'delivering') " +
                    "     OR (d.status = 'retrying' AND d.next_retry_at IS NOT NULL AND d.next_retry_at <= ?)) " +
                    // 投递时刻逐项校验（T-P6-03 / AC-20）：群消息 / 群会话事件只交付给此刻
                    // 仍有效的群成员；被移除成员名下已入队的投递行不再投出（与 eventsAfter 同一谓词）
                    "AND " + GroupMembershipQuery.deliverablePredicate("e", "s.account_id") + " " +
                    "AND EXISTS (SELECT 1 FROM agent_credential c WHERE c.account_id = s.account_id " +
                    "    AND c.revoked_at IS NULL AND c.disabled_at IS NULL " +
                    "    AND (c.expires_at IS NULL OR c.expires_at > ?)) " +
                    "ORDER BY s.subscription_id, e.server_seq ASC LIMIT ?",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, now)
                statement.setInt(3, maxBatch)
                statement.executeQuery().use { rs ->
                    val rows = mutableListOf<ClaimedDelivery>()
                    while (rs.next()) {
                        rows.add(
                            ClaimedDelivery(
                                eventId = rs.getString("event_id"),
                                subscriptionId = rs.getString("subscription_id"),
                                attempts = rs.getInt("attempts") + 1,
                                event = mapEventRow(rs),
                                targetUrl = webhookTargetUrl(rs.getString("target_config")),
                            ),
                        )
                    }
                    rows
                }
            }
            // 游标关闭后再标记 delivering（同一连接上先读后写）
            candidates.forEach { row ->
                connection.prepareStatement(
                    "UPDATE event_delivery SET status = 'delivering', attempts = ?, " +
                        "updated_at = ? WHERE event_id = ? AND subscription_id = ? " +
                        "AND status IN ('pending', 'requeued', 'retrying', 'delivering')",
                ).use { update ->
                    update.setInt(1, row.attempts)
                    update.setString(2, now)
                    update.setString(3, row.eventId)
                    update.setString(4, row.subscriptionId)
                    update.executeUpdate()
                }
            }
            candidates
        }

    // ---------- phase 2：锁外逐行投递（故障隔离：单行异常不扩散） ----------

    private fun deliverOne(delivery: ClaimedDelivery, nowEpochSeconds: Long): WebhookTransportResult {
        val url = delivery.targetUrl
            ?: return WebhookTransportResult(
                success = false,
                detail = "订阅目标配置非法（缺少 webhook.url 或不是 https 地址，D-A-050）",
            )
        val signature = signer.sign(nowEpochSeconds, delivery.event.signedIdentity())
        val body = envelopeJson(delivery.event, signature)
        return try {
            transport.post(url, body)
        } catch (exc: Throwable) {
            WebhookTransportResult(
                success = false,
                detail = "transport exception ${exc.javaClass.simpleName}: ${exc.message ?: "无消息"}",
            )
        }
    }

    /** 信封 JSON（契约 EventEnvelope DTO 产出；signature 字段 = 本次投递签名）。 */
    private fun envelopeJson(event: EventRow, signature: String): String =
        eventEnvelopeJson(event, signature)

    // ---------- phase 3：独立事务推进终态 ----------

    private fun settleOutcomes(
        outcomes: List<Pair<ClaimedDelivery, WebhookTransportResult>>,
        now: String,
    ) {
        outcomes.forEach { (delivery, result) ->
            db.transaction { connection ->
                when {
                    result.success -> connection.prepareStatement(
                        "UPDATE event_delivery SET status = 'confirmed', next_retry_at = NULL, " +
                            "error = NULL, updated_at = ? WHERE event_id = ? AND subscription_id = ?",
                    ).use { statement ->
                        statement.setString(1, now)
                        statement.setString(2, delivery.eventId)
                        statement.setString(3, delivery.subscriptionId)
                        statement.executeUpdate()
                    }
                    // 目标配置非法是不可恢复错误：直接死信，不烧重试预算（D-A-050）
                    delivery.targetUrl == null -> markDeadAndEmit(connection, delivery, result.detail, now)
                    delivery.attempts >= maxAttempts -> markDeadAndEmit(connection, delivery, result.detail, now)
                    else -> {
                        val delaySeconds = backoffSeconds(delivery.attempts)
                        connection.prepareStatement(
                            "UPDATE event_delivery SET status = 'retrying', next_retry_at = ?, " +
                                "error = ?, updated_at = ? WHERE event_id = ? AND subscription_id = ?",
                        ).use { statement ->
                            statement.setString(1, UtcClock.plusSeconds(now, delaySeconds))
                            statement.setString(2, truncateError(result.detail))
                            statement.setString(3, now)
                            statement.setString(4, delivery.eventId)
                            statement.setString(5, delivery.subscriptionId)
                            statement.executeUpdate()
                        }
                    }
                }
            }
        }
    }

    /** 死信推进（同事务发射状态事件，D-A-051）：只在 delivering → dead 实际转换时发射一次。 */
    private fun markDeadAndEmit(
        connection: java.sql.Connection,
        delivery: ClaimedDelivery,
        detail: String?,
        now: String,
    ) {
        val dead = connection.prepareStatement(
            "UPDATE event_delivery SET status = 'dead', next_retry_at = NULL, " +
                "error = ?, updated_at = ? WHERE event_id = ? AND subscription_id = ? " +
                "AND status = 'delivering'",
        ).use { statement ->
            statement.setString(1, truncateError(detail))
            statement.setString(2, now)
            statement.setString(3, delivery.eventId)
            statement.setString(4, delivery.subscriptionId)
            statement.executeUpdate()
        }
        if (dead == 1) {
            emitStatusEvent(
                connection, delivery.eventId, delivery.subscriptionId, "dead",
                truncateError(detail), now,
            )
        }
    }

    /**
     * 发射 agent.webhook_status_changed（T-P2-08 / D-A-051）：必须在与状态推进同一事务内
     * 调用。actor 与接收账号均取订阅所属账号（平台侧转换事实，不冒充其他账号）；
     * source = AGENT（封闭字典内最接近 Agent 域事实的登记值，D-A-055）；事件经
     * [CrossChannelDeliveryPolicy] 同源豁免——不产生 Webhook 投递行，断链循环不可达。
     */
    private fun emitStatusEvent(
        connection: java.sql.Connection,
        deliveredEventId: String,
        subscriptionId: String,
        deliveryState: String,
        detail: String?,
        now: String,
    ) {
        val subscription = subscriptions.byId(subscriptionId)
        val payload = buildJsonObject {
            put("subscription_id", subscriptionId)
            put("delivery_state", deliveryState)
            put("delivered_event_id", deliveredEventId)
            detail?.let { put("detail", it) }
        }.toString()
        events.append(
            connection = connection,
            type = EventType.AGENT_WEBHOOK_STATUS_CHANGED,
            actorAccountId = subscription.accountId,
            source = Source.AGENT,
            resourceType = "agent_subscription",
            resourceId = subscriptionId,
            recipientAccountIds = listOf(subscription.accountId),
            payload = payload,
            now = now,
        )
    }

    /** 指数退避（D-A-048）：delay = min(base × 2^(attempts-1), cap)。 */
    private fun backoffSeconds(attempts: Int): Long {
        var delay = backoffBaseSeconds
        repeat(attempts - 1) {
            delay *= 2
            if (delay >= maxBackoffSeconds) return maxBackoffSeconds
        }
        return delay
    }

    private fun truncateError(detail: String?): String? =
        detail?.take(ERROR_TEXT_MAX_LENGTH)

    /**
     * 解析订阅目标配置中的投递地址（target_config.webhook.url）。
     * 返回 null 表示配置缺失或不是 https 地址——由 settleOutcomes 判死信（D-A-050）。
     */
    private fun webhookTargetUrl(targetConfig: String): String? = try {
        val url = Json.parseToJsonElement(targetConfig).jsonObject["url"]?.jsonPrimitive?.content
        if (url != null && URI(url).scheme == "https") url else null
    } catch (exc: Exception) {
        null
    }

    companion object {
        /** 最大自动尝试次数（附录 I 无对应登记变量，代码常量，D-A-048）。 */
        const val MAX_DELIVERY_ATTEMPTS = 8

        /** 单次重试等待上限（秒），防止指数退避无限膨胀（D-A-048）。 */
        const val MAX_BACKOFF_SECONDS = 3_600L

        /** error 列摘要截断长度（排障可读，避免异常文本无界）。 */
        const val ERROR_TEXT_MAX_LENGTH = 500
    }
}
