package openchat.core.event

import kotlinx.serialization.json.Json
import openchat.contracts.model.EventEnvelope

/**
 * 事件信封线格式（Webhook 与 WebSocket 共用，T-P2-06 / T-P2-07 / 手册 2.11「一个字节都
 * 不允许各写一套」）：同一事件在双通道中事件 ID、类型、版本与去重语义完全一致（H20）。
 * [signature] 为本次投递的签名字段值（Webhook：`t=…,v1=…`，D-A-047；WebSocket 同口径）。
 */
fun eventEnvelopeJson(event: EventRow, signature: String): String =
    Json.encodeToString(
        EventEnvelope.serializer(),
        EventEnvelope(
            eventId = event.eventId,
            eventType = event.eventType,
            eventVersion = event.eventVersion.toLong(),
            serverId = event.serverId,
            occurredAt = event.occurredAt,
            serverCursor = event.serverSeq,
            recipientAccountId = event.recipientAccountId,
            actorAccountId = event.actorAccountId,
            source = event.source,
            resourceType = event.resourceType,
            resourceId = event.resourceId,
            signature = signature,
            traceId = event.traceId,
            payload = event.payload?.let { Json.parseToJsonElement(it) },
        ),
    )
