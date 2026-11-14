package openchat.core.infra

import openchat.contracts.OpenchatJson
import openchat.contracts.event.EventType
import openchat.contracts.model.RateLimitInfo
import openchat.core.event.EventService
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 资源保护事件落库（手册 2.10「写入资源保护事件，不静默丢弃」/ T-P5-03）。
 *
 * 订阅 [ResourceProtectionBus]，把触发事实写为契约登记的
 * `error.resource_protection_triggered` 不可变事件行（接收账号 = 被限流账号自身，
 * 事件与业务写同库事务口径、独立事务落库——触发点可能在业务事务回滚之后）。
 * 事件载荷携带触发类别 / 登记限额（RateLimitInfo 形态，手册 2.10 meta.rate_limit
 * 同源）与触发端点；投递失败逐监听器隔离并回传失败清单（R13，与总线同口径）。
 */
class ResourceProtectionEventWriter(
    private val db: SqliteDatabase,
    private val events: EventService,
) : ResourceProtectionBus.Listener {

    override fun onProtectionTriggered(triggered: ResourceProtectionBus.ProtectionTriggered) {
        val payload = buildJsonObject {
            put("kind", triggered.kind)
            triggered.endpoint?.let { put("endpoint", it) }
            if (triggered.limit != null || triggered.retryAfterSeconds != null) {
                put(
                    "rate_limit",
                    OpenchatJson.encodeToJsonElement(
                        RateLimitInfo.serializer(),
                        RateLimitInfo(
                            limit = triggered.limit ?: 0,
                            remaining = 0,
                            retryAfterSeconds = triggered.retryAfterSeconds,
                        ),
                    ),
                )
            }
        }.toString()
        db.transaction { connection ->
            events.append(
                connection = connection,
                type = EventType.ERROR_RESOURCE_PROTECTION_TRIGGERED,
                actorAccountId = triggered.accountId,
                source = triggered.source,
                resourceType = triggered.kind,
                resourceId = UuidV7.generate(),
                recipientAccountIds = listOf(triggered.accountId),
                payload = payload,
                now = triggered.occurredAt,
            )
        }
    }
}
