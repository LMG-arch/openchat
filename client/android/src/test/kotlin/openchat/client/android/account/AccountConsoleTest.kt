package openchat.client.android.account

import openchat.contracts.model.AccountDeletionView
import openchat.contracts.model.AccountStatusView
import openchat.contracts.model.DeletionConfirmationIssued
import openchat.contracts.model.DeletionStatus
import openchat.contracts.model.PresenceState
import openchat.contracts.model.Source
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccountConsoleTest {
    private fun status(
        state: PresenceState,
        visible: Boolean = state == PresenceState.ONLINE,
        source: Source = Source.APP,
    ) = AccountStatusView(
        accountId = "account-1",
        status = state,
        visible = visible,
        source = source,
        changedAt = "2026-11-20T00:00:00Z",
    )

    private fun deletion(
        state: DeletionStatus,
        remaining: Long? = null,
        notice: String? = null,
    ) = AccountDeletionView(
        status = state,
        startedAt = if (state == DeletionStatus.NONE) null else "2026-11-20T00:00:00Z",
        cooldownEndsAt = if (state == DeletionStatus.COOLING) "2026-11-21T00:00:00Z" else null,
        cooldownSeconds = if (state == DeletionStatus.NONE) null else 86_400,
        remainingSeconds = remaining,
        completedAt = if (state == DeletionStatus.COMPLETED) "2026-11-21T00:00:00Z" else null,
        irreversibleNotice = notice,
    )

    @Test
    fun deactivatingIsNotAUserSelectablePresence() {
        assertNull(AccountStatusConsole.choiceOf(PresenceState.DEACTIVATING))
        assertEquals(PresenceChoice.ONLINE, AccountStatusConsole.choiceOf(PresenceState.ONLINE))
        assertEquals(PresenceChoice.OFFLINE, AccountStatusConsole.choiceOf(PresenceState.OFFLINE))
        assertEquals(PresenceChoice.INVISIBLE, AccountStatusConsole.choiceOf(PresenceState.INVISIBLE))
        assertFalse(
            AccountStatusConsole.selectableChoices.any {
                it.wire.name == PresenceState.DEACTIVATING.name
            },
        )
        assertEquals(3, AccountStatusConsole.selectableChoices.size)
    }

    @Test
    fun offlineAndInvisibleShareTheSameExternalStory() {
        val offline = AccountStatusConsole.visibilityNotice(status(PresenceState.OFFLINE, visible = false))
        val invisible = AccountStatusConsole.visibilityNotice(status(PresenceState.INVISIBLE, visible = false))
        assertTrue(offline.contains("不可区分"))
        assertTrue(invisible.contains("不可区分"))
        assertTrue(offline.contains("保留"))
        assertTrue(invisible.contains("保留"))
        assertTrue(
            AccountStatusConsole.visibilityNotice(status(PresenceState.ONLINE)).contains("在线"),
        )
    }

    @Test
    fun onlyDeactivatingDisablesStatusControls() {
        assertFalse(AccountStatusConsole.controlsEnabled(status(PresenceState.DEACTIVATING)))
        assertTrue(AccountStatusConsole.controlsEnabled(status(PresenceState.ONLINE)))
        assertTrue(AccountStatusConsole.controlsEnabled(status(PresenceState.OFFLINE)))
        assertTrue(AccountStatusConsole.controlsEnabled(status(PresenceState.INVISIBLE)))
    }

    @Test
    fun sourceLabelsAreHumanReadable() {
        assertEquals("App", AccountStatusConsole.sourceLabel(Source.APP))
        assertEquals("Agent", AccountStatusConsole.sourceLabel(Source.AGENT))
        assertEquals("Web", AccountStatusConsole.sourceLabel(Source.WEB))
        assertEquals("管理员", AccountStatusConsole.sourceLabel(Source.ADMIN))
    }

    @Test
    fun remainingTimeIsFormattedAndNeverNegative() {
        assertEquals("剩余时间以服务器返回为准", AccountDeletionConsole.formatRemaining(null))
        assertEquals("冷却已结束，即将完成注销", AccountDeletionConsole.formatRemaining(0))
        assertEquals("冷却已结束，即将完成注销", AccountDeletionConsole.formatRemaining(-5))
        assertEquals("1 小时 1 分 1 秒", AccountDeletionConsole.formatRemaining(3_661))
        assertEquals("1 天 1 小时 0 分 0 秒", AccountDeletionConsole.formatRemaining(90_000))
    }

    @Test
    fun noneStatusRequiresNoticeBeforeConfirmationAndShowsFallbackWhenServerOmits() {
        val flow = DeletionFlow()
        val idlePage = AccountDeletionConsole.page(deletion(DeletionStatus.NONE), flow.state)
        assertFalse(idlePage.canRequestConfirmation)
        assertFalse(idlePage.canConfirm)
        assertFalse(idlePage.noticeFromServer)
        assertEquals(AccountDeletionConsole.FALLBACK_NOTICE, idlePage.irreversibleNotice)

        flow.showNotice("服务端提示原文")
        val noticed = AccountDeletionConsole.page(deletion(DeletionStatus.NONE), flow.state)
        assertTrue(noticed.canRequestConfirmation)
        assertFalse(noticed.canConfirm)
        assertEquals("服务端提示原文", noticed.irreversibleNotice)
        assertTrue(noticed.noticeFromServer)
    }

    @Test
    fun serverNoticeWinsOnCoolingPageAndUndoIsAvailable() {
        val flow = DeletionFlow().apply { showNotice("提示") }
        val page = AccountDeletionConsole.page(
            deletion(DeletionStatus.COOLING, remaining = 3_661, notice = "服务端不可恢复提示"),
            flow.state,
        )
        assertTrue(page.cooling)
        assertTrue(page.canCancel)
        assertFalse(page.canConfirm)
        assertFalse(page.canRequestConfirmation)
        assertEquals("服务端不可恢复提示", page.irreversibleNotice)
        assertEquals("1 小时 1 分 1 秒", page.remainingLabel)
    }

    @Test
    fun completedStatusIsReadOnlyTerminalState() {
        val flow = DeletionFlow()
        val page = AccountDeletionConsole.page(deletion(DeletionStatus.COMPLETED), flow.state)
        assertTrue(page.completed)
        assertFalse(page.canCancel)
        assertFalse(page.canConfirm)
        assertEquals("2026-11-21T00:00:00Z", page.completedAt)
        assertNull(page.remainingLabel)
    }

    @Test
    fun tokenCannotBeIssuedBeforeNoticeIsShown() {
        val flow = DeletionFlow()
        val issued = DeletionConfirmationIssued(
            confirmationToken = "abc123",
            expiresAt = "2026-11-20T00:05:00Z",
            irreversibleNotice = "不可恢复",
            affectedScope = listOf("profile", "messages"),
        )
        assertFalse(flow.issue(issued))
        assertNull(flow.token)
        flow.showNotice("不可恢复")
        assertTrue(flow.issue(issued))
        assertEquals("abc123", flow.token)
        assertTrue(flow.state is DeletionFlowState.TokenIssued)
    }

    @Test
    fun submittingRequiresHeldToken() {
        val flow = DeletionFlow()
        assertFalse(flow.markSubmitting())
        flow.showNotice("不可恢复")
        flow.issue(
            DeletionConfirmationIssued(
                confirmationToken = "tok",
                expiresAt = "2026-11-20T00:05:00Z",
                irreversibleNotice = "不可恢复",
                affectedScope = emptyList(),
            ),
        )
        assertTrue(flow.markSubmitting())
        assertTrue(flow.state is DeletionFlowState.Submitting)
    }

    @Test
    fun settlingReflectsServerView() {
        val flow = DeletionFlow()
        flow.settle(deletion(DeletionStatus.COOLING, remaining = 60))
        assertEquals(DeletionFlowState.Cooling(60, "2026-11-21T00:00:00Z"), flow.state)
        flow.settle(deletion(DeletionStatus.COMPLETED))
        assertEquals(DeletionFlowState.Completed, flow.state)
        flow.settle(deletion(DeletionStatus.NONE))
        assertTrue(flow.state is DeletionFlowState.NoticeShown)
    }

    @Test
    fun failedFlowKeepsReasonVisible() {
        val flow = DeletionFlow()
        flow.fail("确认凭证已过期")
        assertEquals(DeletionFlowState.Failed("确认凭证已过期"), flow.state)
    }
}
