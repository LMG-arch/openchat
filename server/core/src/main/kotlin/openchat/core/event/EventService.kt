package openchat.core.event

import openchat.contracts.error.OchErrorCode
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.conversation.GroupMembershipQuery
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.infra.wire
import openchat.core.servermeta.ServerIdentityUnavailableException
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * 离线事件保留窗口策略（CFG-17 `OCH_EVENT_RETENTION_DAYS` & CFG-18 `OCH_EVENT_RETENTION_MAX_PER_ACCOUNT` / KI-018）。
 *
 * 严格尊重 M023 `event` 表不可变触发器（零 DELETE），在读与补拉路径按「天数上限与单账号条数上限谁先到按谁生效」
 * 计算有效保留窗口下界，超窗游标经 [EventCursorExpiredException]（`OCH-4004`）显式拒绝，绝不伪装成完整历史。
 */
data class EventRetentionPolicy(
    val retentionDays: Int,
    val maxPerAccount: Int,
) {
    init {
        require(retentionDays > 0) {
            "离线事件保留天数（CFG-17 OCH_EVENT_RETENTION_DAYS）必须为正整数: $retentionDays"
        }
        require(maxPerAccount > 0) {
            "每账号离线事件上限（CFG-18 OCH_EVENT_RETENTION_MAX_PER_ACCOUNT）必须为正整数: $maxPerAccount"
        }
    }
}

/** 请求的补拉游标已落在事件保留窗口之外（CFG-17 / CFG-18，对应已登记错误码 `OCH-4004`）。 */
class EventCursorExpiredException(
    val requestedAfterSeq: Long,
    val expiredFloorSeq: Long,
) : RuntimeException(
    "事件游标已超出保留窗口（OCH-4004）：requested_after=$requestedAfterSeq, expired_floor=$expiredFloorSeq",
) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4004
}

/**
 * 不可变事件服务（附录 D / 计划书 4.2 第 7 步 / T-P2-05）。
 *
 * 判据锚点：
 * - 信封字段全集：事件 ID、类型、事件版本、稳定服务器 ID、发生时间、服务端游标、
 *   接收账号 ID、发起账号 ID、source、资源类型与 ID、签名或投递凭证、追踪 ID、可选
 *   业务载荷——每接收账号一行（附录 D Event 模型「接收账号 ID」）；server_seq 继承
 *   产生该事件的标准写在 M018 分配的全局序号（D-A-044：事件游标与业务写同一全局
 *   序号，不另立第二套序号、不二次分配——[serverSeq] 为空时（非标准写的连接层 /
 *   服务器层事实）才在调用方事务内分配一次）；同一写的多个接收账号行共享同一
 *   server_seq，唯一索引 (server_seq, recipient_account_id) 守卫每接收账号每写至多
 *   一个事件；
 * - 事件不可变（附录 F）：event 表触发器拒绝 UPDATE / DELETE，修正历史只能写新事件；
 * - 类型登记封闭（CK-04）：只允许发射 contracts/events.yaml 登记的事件类型
 *   （[EventType] 由契约生成，编译期封闭）；
 * - 投递 fanout（T-P2-08 跨通道策略）：event_delivery 行只服务 Webhook 通道（订阅驱动，
 *   初态 pending，按事件 × 订阅唯一——重复投递不产生新业务副作用，附录 D EventDelivery
 *   判据），event_types 过滤清单只收窄 Webhook 投递面；WebSocket 通道连接驱动直接消费
 *   event 表（T-P2-07），同一接收账号的双通道共用同一事件 ID（附录 D / H20）；同源豁免
 *   （D-A-051 / 054）：Webhook 状态事件不 fanout 到 Webhook 订阅（CrossChannelDeliveryPolicy）；
 * - 签名或投递凭证：本层写空串占位（信封字段在场），Webhook 签名随 T-P2-06 填充，
 *   不在本层发明未登记的签名机制。
 */
class EventService(
    private val db: SqliteDatabase,
    private val retentionPolicy: EventRetentionPolicy? = null,
) {

    /**
     * 追加事件：必须在与业务写同一事务的连接内调用（计划书 4.2 第 6—7 步；事件与业务
     * 写原子生效，业务回滚不留孤儿事件）。为每个接收账号各写一行（[serverSeq] 缺省时
     * 在调用方事务内分配一次全局序号），并为每个接收账号的 active 订阅 fanout 投递行。
     */
    fun append(
        connection: java.sql.Connection,
        type: EventType,
        actorAccountId: String,
        source: Source,
        resourceType: String,
        resourceId: String,
        recipientAccountIds: List<String>,
        traceId: String = UuidV7.generate(),
        serverSeq: Long? = null,
        payload: String? = null,
        now: String = UtcClock.now(),
    ): List<EventRow> {
        require(recipientAccountIds.isNotEmpty()) { "事件至少需要一个接收账号" }
        require(recipientAccountIds.toSet().size == recipientAccountIds.size) {
            "接收账号不得重复: $recipientAccountIds"
        }
        val serverId = serverId()
        // 一次事件发射 = 一个逻辑事件事实 = 一个全局序号（各接收账号行共享，D-A-044）
        val seq = serverSeq ?: ServerSequenceAllocator.next(connection, now)
        return recipientAccountIds.map { recipient ->
            val eventId = UuidV7.generate()
            connection.prepareStatement(
                "INSERT INTO event (event_id, event_type, event_version, server_id, occurred_at, " +
                    "server_seq, recipient_account_id, actor_account_id, source, resource_type, " +
                    "resource_id, signature, trace_id, payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '', ?, ?)",
            ).use { statement ->
                statement.setString(1, eventId)
                statement.setString(2, type.id)
                statement.setInt(3, type.version)
                statement.setString(4, serverId)
                statement.setString(5, now)
                statement.setLong(6, seq)
                statement.setString(7, recipient)
                statement.setString(8, actorAccountId)
                statement.setString(9, source.wire())
                statement.setString(10, resourceType)
                statement.setString(11, resourceId)
                statement.setString(12, traceId)
                statement.setString(13, payload)
                statement.executeUpdate()
            }
            fanoutDeliveries(connection, eventId, recipient, type, now)
            EventRow(
                eventId = eventId,
                eventType = type.id,
                eventVersion = type.version,
                serverId = serverId,
                occurredAt = now,
                serverSeq = seq,
                recipientAccountId = recipient,
                actorAccountId = actorAccountId,
                source = source,
                resourceType = resourceType,
                resourceId = resourceId,
                signature = "",
                traceId = traceId,
                payload = payload,
            )
        }
    }

    /** 接收账号当前最大全局序号（无事件返回 0；WebSocket 连接建立时确定实时推送起点）。 */
    fun latestSeqForAccount(accountId: String): Long =
        db.connection.prepareStatement(
            "SELECT COALESCE(MAX(server_seq), 0) FROM event WHERE recipient_account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    /**
     * 计算某账号在保留策略（CFG-17 天数上限 vs CFG-18 条数上限，先到者生效）下
     * 已被淘汰的最高 `server_seq`（无被淘汰事件或未配置策略返回 0）。
     */
    fun retentionExpiredFloorSeq(accountId: String, now: String = UtcClock.now()): Long {
        val policy = retentionPolicy ?: return 0L
        val cutoffInstant = Instant.parse(now).minus(Duration.ofDays(policy.retentionDays.toLong()))
        val cutoffIso = RETENTION_UTC_FMT.format(cutoffInstant)

        // 1. 时间窗口淘汰：occurred_at < cutoffIso 的最高 server_seq
        val timeExpiredSeq = db.connection.prepareStatement(
            "SELECT COALESCE(MAX(server_seq), 0) FROM event WHERE recipient_account_id = ? AND occurred_at < ?",
        ).use { st ->
            st.setString(1, accountId)
            st.setString(2, cutoffIso)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

        // 2. 单账号条数窗口淘汰：最新 maxPerAccount 条之外的最高 server_seq
        val countExpiredSeq = db.connection.prepareStatement(
            "SELECT server_seq FROM event WHERE recipient_account_id = ? " +
                "ORDER BY server_seq DESC LIMIT 1 OFFSET ?",
        ).use { st ->
            st.setString(1, accountId)
            st.setInt(2, policy.maxPerAccount)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

        return maxOf(timeExpiredSeq, countExpiredSeq)
    }

    /**
     * 接收账号在全局序号之后的事件（游标补拉；升序、limit 截取，事件流 = 全序）。
     *
     * 投递时刻逐项校验（T-P6-03 / AC-20）：群消息与群会话事件只有在该账号**此刻**仍是
     * 该群 active 成员时才进入补拉与 WebSocket 推送（[GroupMembershipQuery.deliverablePredicate]
     * 与 `GroupAccessGuard.deliverableTo` 同一语义）——被移除 / 已退出成员即使事件行在写入
     * 时刻已指向该账号，也不再获得交付。一对一会话 / 账号级事件口径零变化。
     *
     * 若配置了 [retentionPolicy]（CFG-17 / CFG-18），自动滤除已超保留窗口的历史事件。
     */
    fun eventsAfter(
        accountId: String,
        afterServerSeq: Long,
        limit: Int,
        now: String = UtcClock.now(),
    ): List<EventRow> {
        require(limit > 0) { "事件补拉 limit 必须为正" }
        if (afterServerSeq < 0) {
            throw IllegalArgumentException("事件游标非法（不能为负）: $afterServerSeq")
        }
        val floorSeq = retentionExpiredFloorSeq(accountId, now)
        val effectiveAfter = maxOf(afterServerSeq, floorSeq)
        return db.connection.prepareStatement(
            "SELECT e.event_id, e.event_type, e.event_version, e.server_id, e.occurred_at, e.server_seq, " +
                "e.recipient_account_id, e.actor_account_id, e.source, e.resource_type, e.resource_id, " +
                "e.signature, e.trace_id, e.payload FROM event e WHERE e.recipient_account_id = ? " +
                "AND e.server_seq > ? AND " +
                GroupMembershipQuery.deliverablePredicate("e", "e.recipient_account_id") + " " +
                "ORDER BY e.server_seq ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setLong(2, effectiveAfter)
            statement.setInt(3, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<EventRow>()
                while (rs.next()) out.add(mapEventRow(rs))
                out
            }
        }
    }

    /** 一个事件的全部投递行（投递服务 / 排障读取；按订阅稳定排序）。 */
    fun deliveriesFor(eventId: String): List<DeliveryRow> =
        db.connection.prepareStatement(
            "SELECT event_id, subscription_id, status, attempts, next_retry_at, error, " +
                "created_at, updated_at FROM event_delivery WHERE event_id = ? ORDER BY subscription_id",
        ).use { statement ->
            statement.setString(1, eventId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<DeliveryRow>()
                while (rs.next()) out.add(mapDelivery(rs))
                out
            }
        }

    /** 按事件 × 订阅主键取一行投递记录；不存在返回 null。 */
    fun delivery(eventId: String, subscriptionId: String): DeliveryRow? =
        db.connection.prepareStatement(
            "SELECT event_id, subscription_id, status, attempts, next_retry_at, error, " +
                "created_at, updated_at FROM event_delivery WHERE event_id = ? AND subscription_id = ?",
        ).use { statement ->
            statement.setString(1, eventId)
            statement.setString(2, subscriptionId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) null else mapDelivery(rs)
            }
        }

    /**
     * 账号名下全部 webhook 订阅的投递记录（T-P2-09 投递管理查询面）：经订阅表过滤到
     * 本人（服务端过滤，无跨账号枚举面），联事件行取类型与全局序号——按事件 server_seq
     * 升序 keyset 分页（afterServerSeq 位点之后，limit 截取；H20 同一事件 ID）。
     */
    fun deliveriesForAccount(accountId: String, afterServerSeq: Long, limit: Int): List<AccountDeliveryRow> {
        require(limit > 0) { "投递查询 limit 必须为正" }
        if (afterServerSeq < 0) {
            throw IllegalArgumentException("投递查询游标非法（不能为负）: $afterServerSeq")
        }
        return db.connection.prepareStatement(
            "SELECT d.event_id, d.subscription_id, d.status, d.attempts, d.next_retry_at, d.error, " +
                "d.created_at, d.updated_at, e.server_seq, e.event_type " +
                "FROM event_delivery d " +
                "JOIN agent_subscription s ON s.subscription_id = d.subscription_id AND s.account_id = ? " +
                "JOIN event e ON e.event_id = d.event_id AND e.recipient_account_id = s.account_id " +
                "WHERE e.server_seq > ? ORDER BY e.server_seq ASC LIMIT ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setLong(2, afterServerSeq)
            statement.setInt(3, limit)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<AccountDeliveryRow>()
                while (rs.next()) {
                    out.add(
                        AccountDeliveryRow(
                            serverSeq = rs.getLong("server_seq"),
                            eventType = rs.getString("event_type"),
                            delivery = mapDelivery(rs),
                        ),
                    )
                }
                out
            }
        }
    }

    /**
     * fanout 投递行（T-P2-08 跨通道策略 / D-A-054）：event_delivery 行是 Webhook 通道
     * 的投递机制（订阅驱动 + 附录 E 状态机），只为 Webhook 订阅写出；WebSocket 通道
     * 连接驱动、直接消费 event 表（T-P2-07），不写投递行——杜绝 websocket 订阅的
     * 永久 pending 死行。同源豁免（D-A-051 / 054）：Webhook 状态事件不经 Webhook 通道
     * 投递（防自指死信循环），仍落 event 表由 WS 通道与补拉消费。
     */
    private fun fanoutDeliveries(
        connection: java.sql.Connection,
        eventId: String,
        recipient: String,
        type: EventType,
        now: String,
    ) {
        if (!CrossChannelDeliveryPolicy.webhookDeliveryAllowed(type)) return
        subscriptionService.activeFor(recipient, "webhook").forEach { subscription ->
            val allowed = subscription.eventTypes
            if (allowed != null && type.id !in allowed) return@forEach
            connection.prepareStatement(
                "INSERT OR IGNORE INTO event_delivery (event_id, subscription_id, status, attempts, " +
                    "created_at, updated_at) VALUES (?, ?, 'pending', 0, ?, ?)",
            ).use { statement ->
                statement.setString(1, eventId)
                statement.setString(2, subscription.subscriptionId)
                statement.setString(3, now)
                statement.setString(4, now)
                statement.executeUpdate()
            }
        }
    }

    private val subscriptionService: AgentSubscriptionService = AgentSubscriptionService(db)

    private fun serverId(): String =
        db.connection.prepareStatement(
            "SELECT server_id FROM server_identity WHERE id = 1 AND status = 'active'",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                if (!rs.next()) {
                    throw ServerIdentityUnavailableException(
                        "事件发射失败：服务器身份未初始化或已退役（M001 server_identity）",
                    )
                }
                rs.getString(1)
            }
        }

    private fun mapDelivery(rs: java.sql.ResultSet): DeliveryRow = DeliveryRow(
        eventId = rs.getString("event_id"),
        subscriptionId = rs.getString("subscription_id"),
        status = rs.getString("status"),
        attempts = rs.getInt("attempts"),
        nextRetryAt = rs.getString("next_retry_at"),
        error = rs.getString("error"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
    )
}

private val RETENTION_UTC_FMT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** event 表行映射（EventService 与投递服务共用；source 线格式反解一处定义）。 */
internal fun mapEventRow(rs: java.sql.ResultSet): EventRow = EventRow(
    eventId = rs.getString("event_id"),
    eventType = rs.getString("event_type"),
    eventVersion = rs.getInt("event_version"),
    serverId = rs.getString("server_id"),
    occurredAt = rs.getString("occurred_at"),
    serverSeq = rs.getLong("server_seq"),
    recipientAccountId = rs.getString("recipient_account_id"),
    actorAccountId = rs.getString("actor_account_id"),
    source = sourceFromWire(rs.getString("source")),
    resourceType = rs.getString("resource_type"),
    resourceId = rs.getString("resource_id"),
    signature = rs.getString("signature"),
    traceId = rs.getString("trace_id"),
    payload = rs.getString("payload"),
)

/** source 线格式 → 枚举（ApiRequestAuditWriter.wire 的反向映射，同一值清单）。 */
internal fun sourceFromWire(wire: String): Source = when (wire) {
    "app" -> Source.APP
    "agent" -> Source.AGENT
    "web" -> Source.WEB
    "admin" -> Source.ADMIN
    else -> throw IllegalStateException("source 枚举非法: $wire")
}
