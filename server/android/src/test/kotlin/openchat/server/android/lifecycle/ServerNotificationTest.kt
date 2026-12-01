package openchat.server.android.lifecycle

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ServerNotificationTest {
    private val address = ServerAddress("192.168.1.20", 8080)

    private fun state(phase: ServerPhase, bound: ServerAddress? = null) = ServerLifecycleState(
        phase = phase,
        requested = address,
        bound = bound,
    )

    @Test
    fun `stopped server has no notification`() {
        val model = ServerNotifications.forState(state(ServerPhase.STOPPED))
        assertFalse(model.visible)
    }

    @Test
    fun `running server shows access address and stays ongoing`() {
        val model = ServerNotifications.forState(state(ServerPhase.RUNNING, bound = address))

        assertTrue(model.visible)
        assertTrue(model.ongoing)
        assertEquals(ServerNotifications.CHANNEL_ID, model.channelId)
        assertEquals(ServerNotifications.NOTIFICATION_ID, model.notificationId)
        assertEquals(ServerNotificationAction.STOP, model.action)
        assertTrue(model.text.contains("192.168.1.20:8080"))
    }

    @Test
    fun `starting shows requested address`() {
        val model = ServerNotifications.forState(state(ServerPhase.STARTING))
        assertTrue(model.visible)
        assertTrue(model.text.contains("正在启动"))
        assertTrue(model.text.contains("192.168.1.20:8080"))
    }

    @Test
    fun `stopping offers no action`() {
        val model = ServerNotifications.forState(state(ServerPhase.STOPPING))
        assertEquals(ServerNotificationAction.NONE, model.action)
    }

    @Test
    fun `failed server offers restart and states data is retained`() {
        val model = ServerNotifications.forState(state(ServerPhase.FAILED))

        assertEquals(ServerNotificationAction.RESTART, model.action)
        assertTrue(model.visible)
        assertTrue(model.text.contains("数据与未确认队列已保留"))
        assertTrue(model.text.contains("服务端确认前不视为已送达"))
    }

    @Test
    fun `no visible state claims a message was delivered`() {
        val models = listOf(ServerPhase.STARTING, ServerPhase.RUNNING, ServerPhase.STOPPING, ServerPhase.FAILED)
            .map { ServerNotifications.forState(state(it, bound = address)) }

        models.forEach { model ->
            assertFalse(model.title.contains("消息已送达"), "title must not claim delivery: ${model.title}")
            assertFalse(model.text.contains("消息已送达"), "text must not claim delivery: ${model.text}")
        }
        // The failed state may mention the phrase only to deny it.
        assertFalse(models[1].text.contains("已送达"))
        assertFalse(models[2].text.contains("已送达"))
    }

    @Test
    fun `address notice is carried into the model`() {
        val notice = "网络地址 192.168.1.20:8080 已不可用"
        val model = ServerNotifications.forState(state(ServerPhase.RUNNING, bound = address), notice)
        assertEquals(notice, model.addressNotice)
    }

    @Test
    fun `hidden model is not ongoing`() {
        val hidden = ServerNotificationModel.HIDDEN
        assertFalse(hidden.visible)
        assertFalse(hidden.ongoing)
        assertEquals(ServerNotificationAction.NONE, hidden.action)
    }

    @Test
    fun `failure notification carries this start's reason as its notice`() {
        val reason = "启动失败：端口 8080 已被占用"
        val model = ServerNotifications.forFailure(state(ServerPhase.FAILED), reason)

        assertEquals(reason, model.addressNotice)
        assertEquals(ServerNotificationAction.RESTART, model.action)
        assertTrue(model.visible)
        assertTrue(model.text.contains("数据与未确认队列已保留"))
    }

    @Test
    fun `failure reason replaces a stale address notice`() {
        val stale = "网络地址 192.168.1.20:8080 已不可用"
        val reason = "监听地址无效或缺失，无法启动"
        // The earlier notice is not an input: forFailure only ever shows this reason.
        val model = ServerNotifications.forFailure(state(ServerPhase.FAILED), reason)

        assertEquals(reason, model.addressNotice)
        assertNotEquals(stale, model.addressNotice)
    }

    @Test
    fun `failure notification for a non-failed phase matches the plain state model`() {
        val reason = "服务模块尚未装配，无法启动（模式入口尚未接入）"
        val expected = ServerNotifications.forState(state(ServerPhase.STARTING), addressNotice = reason)

        assertEquals(expected, ServerNotifications.forFailure(state(ServerPhase.STARTING), reason))
    }

    @Test
    fun `pre-start failure stays visible although the lifecycle is still stopped`() {
        // An invalid/missing listen address fails before lifecycle.start, so the phase is
        // still STOPPED. Its state model is hidden; posting it would cancel the startup
        // notice and hide the only diagnostic from the user (D-A-466).
        val reason = "监听地址无效或缺失，无法启动"
        val model = ServerNotifications.forFailure(state(ServerPhase.STOPPED), reason)

        assertFalse(ServerNotifications.forState(state(ServerPhase.STOPPED)).visible)
        assertTrue(model.visible)
        assertTrue(model.ongoing)
        assertNotEquals(ServerNotificationModel.HIDDEN, model)
        assertEquals(reason, model.addressNotice)
    }

    @Test
    fun `pre-start failure offers restart and names the problem without claiming success`() {
        val model = ServerNotifications.forFailure(state(ServerPhase.STOPPED), "监听地址无效或缺失，无法启动")

        assertEquals(ServerNotificationAction.RESTART, model.action)
        assertTrue(model.title.contains("启动失败"))
        assertTrue(model.text.contains("监听地址"))
        assertFalse(model.text.contains("已送达"))
    }

    @Test
    fun `startup notice is visible before any state is loaded`() {
        val model = ServerNotifications.forStartup()

        assertTrue(model.visible)
        assertTrue(model.ongoing)
        assertEquals(ServerNotificationAction.STOP, model.action)
        assertEquals(ServerNotifications.NOTIFICATION_ID, model.notificationId)
        assertEquals(null, model.addressNotice)
        assertTrue(model.text.contains("正在启动"))
    }

    @Test
    fun `startup notice stays visible even though a fresh process is stopped`() {
        // A start command arrives while the in-memory lifecycle is still STOPPED; posting
        // that state model would only cancel the notification and never call
        // startForeground before the state/outbox I/O (D-A-464).
        assertFalse(ServerNotifications.forState(state(ServerPhase.STOPPED)).visible)
        assertTrue(ServerNotifications.forStartup().visible)

        assertTrue(ServerNotifications.forCommand(state(ServerPhase.STOPPED), startsServer = true).visible)
        assertFalse(ServerNotifications.forCommand(state(ServerPhase.STOPPED), startsServer = false).visible)
    }

    @Test
    fun `stopped phase never refreshes the notification`() {
        assertFalse(ServerNotifications.shouldRefreshNotification(ServerPhase.STOPPED, explicitlyStopped = false))
        assertFalse(ServerNotifications.shouldRefreshNotification(ServerPhase.STOPPED, explicitlyStopped = true))
    }

    @Test
    fun `failed phase still refreshes while the user has not stopped it`() {
        // D-A-460: a connectivity callback must be able to re-render the failure notice
        // (with its preserved reason) while the failed server is still on screen.
        assertTrue(ServerNotifications.shouldRefreshNotification(ServerPhase.FAILED, explicitlyStopped = false))
    }

    @Test
    fun `explicit stop suppresses refreshes in the failed phase`() {
        // handleStop keeps the FAILED state for the next start, so without this guard a
        // late connectivity callback would startForeground the notification back into the
        // shade after the user explicitly stopped the server (D-A-465).
        assertFalse(ServerNotifications.shouldRefreshNotification(ServerPhase.FAILED, explicitlyStopped = true))
    }

    @Test
    fun `explicit stop suppresses refreshes while running and starting`() {
        assertFalse(ServerNotifications.shouldRefreshNotification(ServerPhase.RUNNING, explicitlyStopped = true))
        assertFalse(ServerNotifications.shouldRefreshNotification(ServerPhase.STARTING, explicitlyStopped = true))
    }

    @Test
    fun `live phases refresh while no explicit stop happened`() {
        assertTrue(ServerNotifications.shouldRefreshNotification(ServerPhase.STARTING, explicitlyStopped = false))
        assertTrue(ServerNotifications.shouldRefreshNotification(ServerPhase.RUNNING, explicitlyStopped = false))
        // STOPPING is transient inside handleStop; before an explicit stop it may refresh.
        assertTrue(ServerNotifications.shouldRefreshNotification(ServerPhase.STOPPING, explicitlyStopped = false))
    }

    @Test
    fun `destroying service never refreshes the notification`() {
        // onDestroy flips the lifecycle to FAILED after an abnormal stop. A connectivity
        // callback already in flight can still run after unregisterNetworkCallback, so the
        // destroying flag must suppress refreshes in every phase (D-A-469).
        ServerPhase.entries.forEach { phase ->
            assertFalse(
                ServerNotifications.shouldRefreshNotification(
                    phase,
                    explicitlyStopped = false,
                    destroying = true,
                ),
                "destroying service must not refresh $phase",
            )
        }
    }

    @Test
    fun `refresh decision follows model visibility unless the user stopped the server`() {
        listOf(
            ServerPhase.STOPPED,
            ServerPhase.STARTING,
            ServerPhase.RUNNING,
            ServerPhase.STOPPING,
            ServerPhase.FAILED,
        ).forEach { phase ->
            val visible = ServerNotifications.forState(state(phase, bound = address)).visible
            assertEquals(
                visible,
                ServerNotifications.shouldRefreshNotification(phase, explicitlyStopped = false),
                "refresh must follow visibility before an explicit stop for $phase",
            )
            assertFalse(
                ServerNotifications.shouldRefreshNotification(phase, explicitlyStopped = true),
                "no refresh after an explicit stop for $phase",
            )
        }
    }

    @Test
    fun `notification channel name is stable and distinct from other ids`() {
        assertTrue(ServerNotifications.CHANNEL_NAME.isNotBlank())
        assertNotEquals("", ServerNotifications.CHANNEL_ID)
        assertTrue(ServerNotifications.NOTIFICATION_ID > 0)
    }
}
