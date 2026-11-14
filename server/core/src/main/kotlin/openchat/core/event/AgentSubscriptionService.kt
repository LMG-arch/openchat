package openchat.core.event

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7

/**
 * Agent 订阅领域服务（附录 F AgentSubscription / T-P2-05）。
 *
 * 订阅绑定账号（一份订阅只属于一个账号）；channel 首版登记 webhook / websocket 两通道
 * （T-P2-06 / T-P2-07 分别投递）；event_types 为登记事件 id 的过滤 JSON 数组（null 或空
 * 数组 = 全部登记类型）；状态 active / paused / removed（removed 终态不可复活，配置
 * 变更走重新创建，可审计）。HTTP 路由随 T-P2-09 契约登记接入。
 */
class AgentSubscriptionService(private val db: SqliteDatabase) {

    /**
     * 创建订阅：channel 必须是登记通道，event_types 必须全部是登记事件 id（CK-04，
     * 过滤清单不改变可发射集合，只收窄投递面）。webhook 通道创建侧强制 url 且 https
     * （D-A-050 补齐：T-P2-09 路由接线，规格 7.8——Webhook 面向具有公网 HTTPS 服务的
     * Agent；非法目标首投即死信的运行期兜底不变）。返回创建后的订阅行。
     */
    fun create(
        accountId: String,
        channel: String,
        targetConfig: String,
        eventTypes: List<String>?,
        version: Long = 1,
        now: String = UtcClock.now(),
    ): SubscriptionRow {
        require(channel in CHANNEL_ENUM) { "订阅通道非法（契约登记）: $channel" }
        require(version >= 1) { "订阅版本非法（必须为正）: $version" }
        require(targetConfig.trim().startsWith("{")) { "订阅目标配置必须为 JSON 对象: $targetConfig" }
        if (channel == "webhook") requireWebhookUrl(targetConfig)
        eventTypes?.forEach { type ->
            EventType.entries.firstOrNull { it.id == type }
                ?: throw SubscriptionEventTypeInvalidException(type)
        }
        val subscriptionId = UuidV7.generate()
        val filtered = eventTypes?.takeIf { it.isNotEmpty() }
        db.connection.prepareStatement(
            "INSERT INTO agent_subscription (subscription_id, account_id, channel, target_config, " +
                "event_types, version, status, created_at, updated_at, row_version) " +
                "VALUES (?, ?, ?, ?, ?, ?, 'active', ?, ?, 0)",
        ).use { statement ->
            statement.setString(1, subscriptionId)
            statement.setString(2, accountId)
            statement.setString(3, channel)
            statement.setString(4, targetConfig)
            statement.setString(5, filtered?.let { types -> types.joinToString(",", "[", "]") { "\"$it\"" } })
            statement.setLong(6, version)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
        return byId(subscriptionId)
    }

    /** 状态变更（active / paused）；removed 是终态（D-A-045：不可复活，重新创建走新订阅）。 */
    fun setStatus(subscriptionId: String, status: String, now: String = UtcClock.now()): SubscriptionRow {
        require(status in STATUS_ENUM) { "订阅状态非法（契约登记）: $status" }
        val current = byId(subscriptionId)
        if (current.status == "removed") throw SubscriptionRemovedException(subscriptionId)
        db.connection.prepareStatement(
            "UPDATE agent_subscription SET status = ?, updated_at = ?, row_version = row_version + 1 " +
                "WHERE subscription_id = ?",
        ).use { statement ->
            statement.setString(1, status)
            statement.setString(2, now)
            statement.setString(3, subscriptionId)
            statement.executeUpdate()
        }
        return byId(subscriptionId)
    }

    fun byId(subscriptionId: String): SubscriptionRow =
        db.connection.prepareStatement(
            "SELECT subscription_id, account_id, channel, target_config, event_types, version, " +
                "status, created_at, updated_at, row_version FROM agent_subscription " +
                "WHERE subscription_id = ?",
        ).use { statement ->
            statement.setString(1, subscriptionId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw SubscriptionNotFoundException(subscriptionId)
                mapRow(rs)
            }
        }

    /** 账号在指定通道上的 active 订阅（投递 fanout 数据源）。 */
    fun activeFor(accountId: String, channel: String): List<SubscriptionRow> =
        db.connection.prepareStatement(
            "SELECT subscription_id, account_id, channel, target_config, event_types, version, " +
                "status, created_at, updated_at, row_version FROM agent_subscription " +
                "WHERE account_id = ? AND channel = ? AND status = 'active' ORDER BY created_at",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.setString(2, channel)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<SubscriptionRow>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }

    /** 账号名下全部订阅（订阅管理查询面，T-P2-09：含 paused / removed，按创建时间升序，subscription_id 为同刻稳定决胜）。 */
    fun forAccount(accountId: String): List<SubscriptionRow> =
        db.connection.prepareStatement(
            "SELECT subscription_id, account_id, channel, target_config, event_types, version, " +
                "status, created_at, updated_at, row_version FROM agent_subscription " +
                "WHERE account_id = ? ORDER BY created_at, subscription_id",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<SubscriptionRow>()
                while (rs.next()) out.add(mapRow(rs))
                out
            }
        }

    /**
     * webhook 通道目标配置校验（D-A-050 创建侧补齐）：url 字段必填且必须 https。
     * 非法目标抛 [WebhookTargetInvalidException]（OCH-1007，422）。
     */
    private fun requireWebhookUrl(targetConfig: String) {
        val url = try {
            kotlinx.serialization.json.Json.parseToJsonElement(targetConfig)
                .jsonObject["url"]?.jsonPrimitive?.content
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        if (url.isNullOrEmpty() || !url.startsWith("https://")) {
            throw WebhookTargetInvalidException(
                "webhook 订阅目标 url 必填且必须以 https:// 开头（D-A-050，规格 7.8）",
            )
        }
    }

    private fun mapRow(rs: java.sql.ResultSet): SubscriptionRow = SubscriptionRow(
        subscriptionId = rs.getString("subscription_id"),
        accountId = rs.getString("account_id"),
        channel = rs.getString("channel"),
        targetConfig = rs.getString("target_config"),
        eventTypes = rs.getString("event_types")?.let { json ->
            Regex("\"([^\"]+)\"").findAll(json).map { it.groupValues[1] }.toList()
        },
        version = rs.getLong("version"),
        status = rs.getString("status"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    companion object {
        val CHANNEL_ENUM = setOf("webhook", "websocket")
        val STATUS_ENUM = setOf("active", "paused", "removed")
    }
}
