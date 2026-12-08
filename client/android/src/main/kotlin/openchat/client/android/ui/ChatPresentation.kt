package openchat.client.android.ui

import openchat.contracts.model.ConversationSummary
import openchat.contracts.model.MessageStatus
import openchat.contracts.model.MessageView
import openchat.contracts.model.Source

/**
 * Delivery state of a message written from this device.
 *
 * There is deliberately no READ state: the platform accepting a message is not
 * evidence that the other participant read or understood it (T-P2-11).
 */
enum class OutgoingDelivery { SENDING, ACCEPTED, FAILED }

/** A message sent from this device that is not yet confirmed by a page reload. */
data class OutgoingMessage(
    val localId: String,
    val conversationId: String,
    val content: String,
    val idempotencyKey: String,
    val delivery: OutgoingDelivery,
    val serverMessageId: String? = null,
    /** Registered media asset id; an image travels as its own message (T-P3-02). */
    val mediaId: String? = null,
    /** Registered media kind of [mediaId]: "image" (T-P3-02) or "voice" (T-P3-03). */
    val mediaKind: String? = null,
)

/** One renderable chat row; every field needed for visible provenance is present. */
data class ChatLine(
    val messageId: String,
    val mine: Boolean,
    val content: String,
    val sourceLabel: String,
    val recalled: Boolean,
    val serverSeq: Long,
    val quoteSummary: String?,
    val deliveryLabel: String?,
    /** Media asset referenced by this message, if any. */
    val mediaId: String? = null,
    /** Registered media kind: "image" / "voice" (MessageView.type). */
    val mediaKind: String? = null,
    /** Sender account id, used to distinguish speakers in group chats. */
    val senderAccountId: String = "",
    /** ISO-8601 server creation timestamp, when available. */
    val createdAt: String? = null,
)

const val RECALLED_TEXT = "已撤回"

/** Shown instead of an empty body for a media-only message. */
const val IMAGE_PLACEHOLDER = "[图片]"

/** Voice messages are rendered as a playable row, never as hidden text. */
const val VOICE_PLACEHOLDER = "[语音]"

fun deliveryLabel(delivery: OutgoingDelivery): String = when (delivery) {
    OutgoingDelivery.SENDING -> "发送中…"
    OutgoingDelivery.ACCEPTED -> "已发送（平台已受理）"
    OutgoingDelivery.FAILED -> "发送失败，可重试"
}

/**
 * Visible provenance label. A missing source is rendered explicitly rather
 * than hidden, so the reader can tell an unknown origin from a known one.
 */
fun sourceLabel(source: Source?): String = when (source) {
    Source.APP -> "来源：App"
    Source.AGENT -> "来源：Agent"
    Source.WEB -> "来源：网页"
    Source.ADMIN -> "来源：管理端"
    null -> "来源：未知"
}

fun presentMessage(view: MessageView, selfAccountId: String): ChatLine {
    val recalled = view.status == MessageStatus.RECALLED
    val mine = view.senderAccountId == selfAccountId
    return ChatLine(
        messageId = view.messageId,
        mine = mine,
        // A recalled message never shows its original text (appendix F).
        content = if (recalled) {
            RECALLED_TEXT
        } else {
            view.content.ifBlank {
                if (view.media == null) "" else if (view.type == "voice") VOICE_PLACEHOLDER else IMAGE_PLACEHOLDER
            }
        },
        sourceLabel = sourceLabel(view.source),
        recalled = recalled,
        serverSeq = view.serverSeq,
        quoteSummary = view.quoteSummary,
        deliveryLabel = if (mine && !recalled) {
            deliveryLabel(OutgoingDelivery.ACCEPTED)
        } else {
            null
        },
        mediaId = view.media?.mediaId,
        mediaKind = view.media?.let { view.type },
        senderAccountId = view.senderAccountId,
        createdAt = view.createdAt,
    )
}

/**
 * Monotonic read cursor. The server owns the truth; the local value must never
 * move backwards even if an older page arrives late.
 */
fun advanceReadPosition(current: Long?, candidate: Long?): Long? {
    if (candidate == null) return current
    if (current == null) return candidate.coerceAtLeast(0)
    return maxOf(current, candidate)
}

/** Merge a history page into the loaded list: de-duplicate by id, oldest first. */
fun mergeHistory(current: List<MessageView>, page: List<MessageView>): List<MessageView> {
    val byId = LinkedHashMap<String, MessageView>()
    current.forEach { byId[it.messageId] = it }
    page.forEach { byId[it.messageId] = it }
    return byId.values.sortedWith(compareBy({ it.serverSeq }, { it.messageId }))
}

/** Merge a conversation page into the loaded list, keeping server order. */
fun mergeConversations(
    current: List<ConversationSummary>,
    page: List<ConversationSummary>,
): List<ConversationSummary> {
    val byId = LinkedHashMap<String, ConversationSummary>()
    current.forEach { byId[it.conversationId] = it }
    page.forEach { byId.putIfAbsent(it.conversationId, it) }
    return byId.values.toList()
}

/**
 * Server rows plus local outgoing rows that the server has not confirmed yet.
 * A confirmed outgoing row disappears as soon as its server message arrives.
 */
fun mergeOutgoing(
    messages: List<MessageView>,
    outgoing: List<OutgoingMessage>,
    selfAccountId: String,
    conversationId: String,
): List<ChatLine> {
    val serverIds = messages.mapTo(HashSet()) { it.messageId }
    val serverLines = messages.map { presentMessage(it, selfAccountId) }
    val pendingLines = outgoing
        .filter { it.conversationId == conversationId }
        .filterNot { it.serverMessageId != null && it.serverMessageId in serverIds }
        .sortedBy { it.localId }
        .map {
            ChatLine(
                messageId = it.localId,
                mine = true,
                content = it.content.ifBlank {
                    when {
                        it.mediaId == null -> ""
                        it.mediaKind == "voice" -> VOICE_PLACEHOLDER
                        else -> IMAGE_PLACEHOLDER
                    }
                },
                sourceLabel = sourceLabel(Source.APP),
                recalled = false,
                serverSeq = Long.MAX_VALUE,
                quoteSummary = null,
                deliveryLabel = deliveryLabel(it.delivery),
                mediaId = it.mediaId,
                mediaKind = it.mediaKind,
                senderAccountId = selfAccountId,
            )
        }
    return serverLines + pendingLines
}

/** Rows to render for the currently open chat. */
fun chatLines(state: AppState): List<ChatLine> = mergeOutgoing(
    messages = (state.messages as? openchat.client.android.core.UiState.Content)?.value.orEmpty(),
    outgoing = state.outgoing,
    selfAccountId = state.activeAccount?.key?.accountId.orEmpty(),
    conversationId = state.chat?.conversationId.orEmpty(),
)

fun unreadBadge(count: Long): String? = when {
    count <= 0 -> null
    count > 99 -> "99+"
    else -> count.toString()
}
