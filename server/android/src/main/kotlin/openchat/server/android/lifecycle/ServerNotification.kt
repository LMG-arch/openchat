package openchat.server.android.lifecycle

enum class ServerNotificationAction { NONE, STOP, RESTART }

/**
 * The persistent (non-dismissible) notification shown while the phone server runs.
 * Text must never claim that a message was delivered: delivery is only ever confirmed
 * by the server-side sequence number (see [OutboxRecovery]).
 */
data class ServerNotificationModel(
    val visible: Boolean,
    val title: String,
    val text: String,
    val ongoing: Boolean,
    val channelId: String,
    val notificationId: Int,
    val action: ServerNotificationAction,
    val addressNotice: String? = null,
) {
    companion object {
        val HIDDEN = ServerNotificationModel(
            visible = false,
            title = "",
            text = "",
            ongoing = false,
            channelId = ServerNotifications.CHANNEL_ID,
            notificationId = ServerNotifications.NOTIFICATION_ID,
            action = ServerNotificationAction.NONE,
        )
    }
}

object ServerNotifications {
    const val CHANNEL_ID: String = "openchat_phone_server"
    const val CHANNEL_NAME: String = "手机服务器"
    const val NOTIFICATION_ID: Int = 0x0C01

    fun forState(
        state: ServerLifecycleState,
        addressNotice: String? = null,
    ): ServerNotificationModel = when (state.phase) {
        ServerPhase.STOPPED -> ServerNotificationModel.HIDDEN

        ServerPhase.STARTING -> model(
            title = "星语手机服务器",
            text = "正在启动：${state.requested?.display ?: "地址待定"}",
            action = ServerNotificationAction.STOP,
            addressNotice = addressNotice,
        )

        ServerPhase.RUNNING -> model(
            title = "星语手机服务器运行中",
            text = "访问地址 ${state.bound?.display ?: state.requested?.display ?: "未知"}",
            action = ServerNotificationAction.STOP,
            addressNotice = addressNotice,
        )

        ServerPhase.STOPPING -> model(
            title = "星语手机服务器",
            text = "正在停止，请稍候",
            action = ServerNotificationAction.NONE,
            addressNotice = addressNotice,
        )

        ServerPhase.FAILED -> model(
            title = "星语手机服务器已异常停止",
            text = "数据与未确认队列已保留，可重新启动恢复；服务端确认前不视为已送达",
            action = ServerNotificationAction.RESTART,
            addressNotice = addressNotice,
        )
    }

    /**
     * The notification for a start that did not reach RUNNING. The reason is the only
     * diagnostic the user gets, so it travels in the subText instead of whatever address
     * notice an earlier command left behind (D-A-461).
     */
    fun forFailure(
        state: ServerLifecycleState,
        reason: String,
    ): ServerNotificationModel = forState(state, addressNotice = reason)

    /**
     * The notification posted the instant a start/restart command arrives, before any
     * state or outbox I/O (D-A-464).
     *
     * A fresh process starts in STOPPED, whose state model is hidden, so rendering the
     * current state would cancel the notification and leave the first `startForeground`
     * until after disk work — past the platform's foreground-start window on a slow device.
     */
    fun forStartup(): ServerNotificationModel = model(
        title = "星语手机服务器",
        text = "正在启动，请稍候",
        action = ServerNotificationAction.STOP,
        addressNotice = null,
    )

    /**
     * The notification to post when a service command arrives, before it is handled
     * (D-A-464). Start/restart commands use the visible startup notice even while the
     * lifecycle is still STOPPED; other commands keep the current state model, so a stop
     * still removes any running notification.
     */
    fun forCommand(
        state: ServerLifecycleState,
        startsServer: Boolean,
    ): ServerNotificationModel = if (startsServer) forStartup() else forState(state)

    /**
     * Whether a notification refresh may (re-)post the foreground notification.
     *
     * A stopped lifecycle has no visible model, but an abnormal [ServerPhase.FAILED] state
     * does — and it is deliberately kept on disk after the user stops the server so the next
     * start stays honest. A connectivity callback arriving after the explicit stop would
     * therefore render that state again and `startForeground` the notification the user just
     * dismissed. Refresh is suppressed for the rest of this service instance; only a new
     * start/restart command clears the flag (D-A-465).
     */
    fun shouldRefreshNotification(phase: ServerPhase, explicitlyStopped: Boolean): Boolean =
        !explicitlyStopped && phase != ServerPhase.STOPPED

    private fun model(
        title: String,
        text: String,
        action: ServerNotificationAction,
        addressNotice: String?,
    ) = ServerNotificationModel(
        visible = true,
        title = title,
        text = text,
        ongoing = true,
        channelId = CHANNEL_ID,
        notificationId = NOTIFICATION_ID,
        action = action,
        addressNotice = addressNotice,
    )
}
