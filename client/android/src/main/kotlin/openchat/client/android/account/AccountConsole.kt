package openchat.client.android.account

import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.DeletionConfirmationIssued
import openchat.contracts.model.DeletionStatus
import openchat.contracts.model.PresenceState
import openchat.contracts.model.PresenceUpdateState
import openchat.contracts.model.Source

/**
 * Presence values a client may set. `deactivating` is server-driven by the
 * deletion state machine and is deliberately absent here (FR-STS-001).
 */
enum class PresenceChoice(
    val wire: PresenceUpdateState,
    val label: String,
) {
    ONLINE(PresenceUpdateState.ONLINE, "在线"),
    OFFLINE(PresenceUpdateState.OFFLINE, "离线"),
    INVISIBLE(PresenceUpdateState.INVISIBLE, "隐身"),
}

/** Pure presentation rules for the account-status page (FR-STS-001 / 002). */
object AccountStatusConsole {
    val selectableChoices: List<PresenceChoice> = PresenceChoice.entries

    fun choiceOf(state: PresenceState): PresenceChoice? = when (state) {
        PresenceState.ONLINE -> PresenceChoice.ONLINE
        PresenceState.OFFLINE -> PresenceChoice.OFFLINE
        PresenceState.INVISIBLE -> PresenceChoice.INVISIBLE
        PresenceState.DEACTIVATING -> null
    }

    /** Offline and invisible are indistinguishable to other accounts. */
    fun visibilityNotice(view: AccountStatusView): String = when (view.status) {
        PresenceState.ONLINE -> "当前对外显示为在线。"
        PresenceState.OFFLINE -> "当前对外不可见；其他人不可区分离线与隐身。资料、关系、消息与动态均保留。"
        PresenceState.INVISIBLE -> "当前对外不可见；其他人不可区分隐身与离线。资料、关系、消息与动态均保留。"
        PresenceState.DEACTIVATING -> "账号处于注销冷却期，在线状态由注销流程维护，不能手动修改。"
    }

    fun sourceLabel(source: Source): String = when (source) {
        Source.APP -> "App"
        Source.AGENT -> "Agent"
        Source.WEB -> "Web"
        Source.ADMIN -> "管理员"
    }

    fun controlsEnabled(view: AccountStatusView): Boolean =
        view.status != PresenceState.DEACTIVATING
}

/**
 * Page model derived from the server's deletion view. The server remains the
 * source of truth for status, remaining seconds and the irreversible notice.
 */
data class DeletionPage(
    val status: DeletionStatus,
    val canRequestConfirmation: Boolean,
    val canConfirm: Boolean,
    val canCancel: Boolean,
    val irreversibleNotice: String,
    val noticeFromServer: Boolean,
    val remainingLabel: String?,
    val cooldownEndsAt: String?,
    val completedAt: String?,
) {
    val completed: Boolean get() = status == DeletionStatus.COMPLETED
    val cooling: Boolean get() = status == DeletionStatus.COOLING
}

/**
 * Two-step deletion flow (FR-STS-004 / H15 / CFG-29):
 * notice → one-time confirmation token → cooling. The token is only ever
 * submitted by this object, and only after it was issued for the same flow.
 */
sealed interface DeletionFlowState {
    data object Idle : DeletionFlowState

    data class NoticeShown(
        val notice: String,
        val affectedScope: List<String> = emptyList(),
    ) : DeletionFlowState

    data class TokenIssued(
        val token: String,
        val expiresAt: String,
        val notice: String,
        val affectedScope: List<String>,
    ) : DeletionFlowState

    data object Submitting : DeletionFlowState

    data class Cooling(
        val remainingSeconds: Long?,
        val cooldownEndsAt: String?,
    ) : DeletionFlowState

    data object Completed : DeletionFlowState

    data class Failed(val message: String) : DeletionFlowState
}

class DeletionFlow {
    var state: DeletionFlowState = DeletionFlowState.Idle
        private set

    val token: String?
        get() = (state as? DeletionFlowState.TokenIssued)?.token

    fun showNotice(notice: String, affectedScope: List<String> = emptyList()) {
        state = DeletionFlowState.NoticeShown(notice, affectedScope)
    }

    /** Only a shown notice may turn into a token; the token is not invented locally. */
    fun issue(issued: DeletionConfirmationIssued): Boolean {
        val current = state as? DeletionFlowState.NoticeShown ?: return false
        if (issued.confirmationToken.isBlank()) return false
        state = DeletionFlowState.TokenIssued(
            token = issued.confirmationToken,
            expiresAt = issued.expiresAt,
            notice = current.notice,
            affectedScope = issued.affectedScope,
        )
        return true
    }

    /** Returns false when no token is held, so the caller must not call the route. */
    fun markSubmitting(): Boolean {
        if (state !is DeletionFlowState.TokenIssued) return false
        state = DeletionFlowState.Submitting
        return true
    }

    fun fail(message: String) {
        state = DeletionFlowState.Failed(message)
    }

    fun settle(view: AccountDeletionView) {
        state = when (view.status) {
            DeletionStatus.COOLING -> DeletionFlowState.Cooling(
                remainingSeconds = view.remainingSeconds,
                cooldownEndsAt = view.cooldownEndsAt,
            )
            DeletionStatus.COMPLETED -> DeletionFlowState.Completed
            DeletionStatus.NONE -> DeletionFlowState.NoticeShown(
                notice = view.irreversibleNotice ?: AccountDeletionConsole.FALLBACK_NOTICE,
                affectedScope = emptyList(),
            )
        }
    }

    fun reset() {
        state = DeletionFlowState.Idle
    }

    /** Adopts a server-derived state after a reload; never carries a token. */
    fun restore(next: DeletionFlowState) {
        state = next
    }
}

object AccountDeletionConsole {
    /**
     * Conservative fallback used only when the server omitted the notice.
     * The contract requires the server text; the client never hides the risk.
     */
    const val FALLBACK_NOTICE = "注销不可恢复：冷却期结束后，账号资料、关系、消息、动态、媒体、群成员资格与全部凭证将被删除。"

    fun page(view: AccountDeletionView, flow: DeletionFlowState): DeletionPage {
        val serverNotice = view.irreversibleNotice?.takeIf { it.isNotBlank() }
        val flowNotice = when (flow) {
            is DeletionFlowState.NoticeShown -> flow.notice.takeIf { it.isNotBlank() }
            is DeletionFlowState.TokenIssued -> flow.notice.takeIf { it.isNotBlank() }
            else -> null
        }
        val notice = serverNotice ?: flowNotice ?: FALLBACK_NOTICE
        return DeletionPage(
            status = view.status,
            canRequestConfirmation = view.status == DeletionStatus.NONE &&
                flow is DeletionFlowState.NoticeShown,
            canConfirm = view.status == DeletionStatus.NONE &&
                flow is DeletionFlowState.TokenIssued,
            canCancel = view.status == DeletionStatus.COOLING,
            irreversibleNotice = notice,
            noticeFromServer = serverNotice != null || flowNotice != null,
            remainingLabel = if (view.status == DeletionStatus.COOLING) {
                formatRemaining(view.remainingSeconds)
            } else {
                null
            },
            cooldownEndsAt = view.cooldownEndsAt,
            completedAt = view.completedAt,
        )
    }

    /** Human-readable cooldown remainder; never negative. */
    fun formatRemaining(seconds: Long?): String {
        val total = seconds ?: return "剩余时间以服务器返回为准"
        if (total <= 0) return "冷却已结束，即将完成注销"
        val days = total / 86_400
        val hours = (total % 86_400) / 3_600
        val minutes = (total % 3_600) / 60
        val secs = total % 60
        return if (days > 0) {
            "$days 天 $hours 小时 $minutes 分 $secs 秒"
        } else {
            "$hours 小时 $minutes 分 $secs 秒"
        }
    }
}
