package openchat.server.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import android.os.IBinder
import openchat.server.android.lifecycle.AddressChangeDetector
import openchat.server.android.lifecycle.AddressNoticeHolder
import openchat.server.android.lifecycle.LifecycleChange
import openchat.server.android.lifecycle.nextAddressNotice
import openchat.server.android.lifecycle.startAddressNotice
import openchat.server.android.lifecycle.startedAddressNotice
import openchat.server.android.lifecycle.NetworkSnapshot
import openchat.server.android.lifecycle.ServerAddress
import openchat.server.android.lifecycle.ServerLifecycle
import openchat.server.android.lifecycle.ServerNotificationAction
import openchat.server.android.lifecycle.ServerNotifications
import openchat.server.android.lifecycle.ServerPhase
import openchat.server.android.lifecycle.ServerStopPolicy
import openchat.server.android.runtime.AndroidServerRuntime
import openchat.server.android.runtime.KtorAndroidServerRuntime
import openchat.server.android.runtime.ServerMetadataRuntime
import openchat.server.android.runtime.ServerModuleRegistry
import openchat.server.android.runtime.ServerStartResult
import openchat.server.android.store.DataRoot
import openchat.server.android.store.DataRootSelection
import openchat.server.android.store.OutboxStore
import openchat.server.android.store.ServerStateStore
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/**
 * Visible, user-controlled phone server (AC-24). Android 12+ forbids starting a foreground
 * service from the background, so every start carries an explicit user-initiated flag and
 * the service refuses starts that do not. The persistent notification is posted before any
 * work happens, and the outbox is recovered before traffic is accepted so an interrupted
 * send is never reported as delivered.
 */
class OpenchatServerService : Service() {
    private val lifecycle = ServerLifecycle()
    private val runtime: AndroidServerRuntime = KtorAndroidServerRuntime()

    private lateinit var dataRoot: DataRoot
    private lateinit var stateStore: ServerStateStore
    private lateinit var outboxStore: OutboxStore

    /** True when this command's root is explicit or already known in this process (D-A-452). */
    private var stopMayPersist = false

    /**
     * The user explicitly stopped the server. The FAILED state is kept for the next start,
     * so connectivity callbacks must not render it again (D-A-465).
     */
    private var explicitlyStopped = false

    /**
     * The service is being destroyed. Connectivity callbacks run on another thread and an
     * already-dispatched one survives [unregisterNetworkCallback], so refreshes must be
     * refused before the teardown work starts (D-A-469).
     */
    @Volatile
    private var destroying = false

    private var notificationManager: NotificationManager? = null

    /**
     * Notification subtext shared with the network callback thread (D-A-515). A plain var
     * let a callback that read the old notice overwrite a failure reason published by the
     * main thread, so every read-transform-write goes through this holder's monitor.
     */
    private val addressNotice = AddressNoticeHolder()
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createChannel()
        registerNetworkCallback()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val command = intent
        // A process restart or a background caller can deliver START without the user
        // opening the management page; Android 12+ would reject the FGS anyway, so check.
        if (command == null || !command.getBooleanExtra(EXTRA_USER_INITIATED, false)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        configureStore(command)
        // Must post the foreground notification promptly, before any I/O or socket work.
        // A fresh process is STOPPED, whose state model is hidden, so a start command
        // would not call startForeground until after state/outbox I/O — past the
        // platform's foreground-start window on a slow device. Start commands therefore
        // get the explicit visible startup notice (D-A-464); other actions keep the
        // state model so stop still removes a running notification.
        val startsServer = command.action == ACTION_START || command.action == ACTION_RESTART
        // A new start attempt re-enables notification refreshes after an explicit stop.
        if (startsServer) explicitlyStopped = false
        postNotification(ServerNotifications.forCommand(lifecycle.state, startsServer))

        return when (command.action) {
            ACTION_START -> handleStart(command)
            ACTION_RESTART -> handleRestart(command)
            ACTION_STOP -> handleStop(startId)
            else -> {
                stopSelf(startId)
                START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        // Refuse refreshes first, then stop the callback source, then do the blocking
        // teardown. An in-flight callback can outlive unregisterNetworkCallback, but it
        // will see destroying and leave the notification alone (D-A-469).
        destroying = true
        // D-A-483: no listener can belong to this service once teardown starts.
        ServerLiveState.markStopped()
        unregisterNetworkCallback()
        if (lifecycle.state.isActive) {
            runtime.stop()
            lifecycle.crash("前台服务被系统终止，数据与未确认队列已保留")
            if (::stateStore.isInitialized) persistState()
        }
        super.onDestroy()
    }

    /**
     * D-A-525: Android 15+ enforces a time quota on `dataSync` foreground services
     * and invokes [onTimeout] before throwing a fatal `RemoteServiceException`.
     * Stop the listener cleanly, persist state and call [stopSelf] so the process
     * never crashes and the outbox stays intact.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        explicitlyStopped = true
        runtime.stop()
        ServerLiveState.markStopped()
        if (lifecycle.state.isActive) {
            lifecycle.crash("系统限制前台服务运行超时，服务已优雅停止并保留数据")
            if (::stateStore.isInitialized) persistState()
        }
        removeForegroundNotification()
        stopSelf(startId)
    }

    private fun handleStart(intent: Intent): Int {
        // D-A495: a new attempt supersedes the previous failure. Without this, a retry
        // that fails with the same reason is deduped by the failure state flow and the
        // status page stays on the transient "starting" label.
        ServerLiveState.clearFailure()
        if (lifecycle.state.phase == ServerPhase.RUNNING) {
            // D-A-483: an ignored repeat start still means the existing listener is live.
            ServerLiveState.markRunning()
            refreshNotification()
            return START_NOT_STICKY
        }

        val restored = stateStore.load()
        // Recovery happens before any traffic is accepted: SENDING and unacknowledged
        // DELIVERED entries go back to PENDING and can only be re-reported after an ack.
        // A read failure is carried along and refuses the start below; it must never be
        // mistaken for an empty queue and overwritten (D-A-403).
        val recovery = outboxStore.recoverOnStartup()
        // Only a previous FAILED run carries a notice; any other phase clears one left
        // by an earlier command so it cannot describe this run's address (D-A-456).
        addressNotice.set(startAddressNotice(restored))

        val address = parseAddress(intent) ?: run {
            enterFailed("监听地址无效或缺失，无法启动")
            return START_NOT_STICKY
        }

        // Publish the bound address for the metadata module before the socket opens.
        ServerMetadataRuntime.updateFor(address)
        val change = lifecycle.start(address, userInitiated = true)
        if (change is LifecycleChange.Rejected) {
            enterFailed("当前状态不允许启动：${lifecycle.state.phase}")
            return START_NOT_STICKY
        }
        // Refuse to accept traffic with a queue whose contents are unknown: starting
        // anyway would let the phone report on top of data it cannot read, and any
        // later save would erase it. STARTING -> FAILED keeps the failure visible.
        recovery.readError?.let { reason ->
            enterFailed("未确认队列无法读取，已停止启动以保护数据：$reason")
            return START_NOT_STICKY
        }
        persistState()
        postNotification(ServerNotifications.forState(lifecycle.state, addressNotice.value))

        val module = ServerModuleRegistry.current()
        if (module == null) {
            enterFailed("服务模块尚未装配，无法启动（模式入口尚未接入）")
            return START_NOT_STICKY
        }

        return when (val result = runtime.start(address, module)) {
            is ServerStartResult.Started -> {
                lifecycle.started(result.address)
                // D-A-483: the socket is bound; this is the only positive evidence the UI
                // may render as "listening".
                ServerLiveState.markRunning()
                // A notice inherited from the failed previous attempt no longer describes
                // the server that just bound successfully; drop it before re-rendering
                // so the RUNNING notification does not keep showing that error (D-A-462).
                addressNotice.set(startedAddressNotice(addressNotice.value))
                persistState()
                refreshNotification()
                START_NOT_STICKY
            }

            is ServerStartResult.Failed -> {
                enterFailed("启动失败：${result.reason}")
                START_NOT_STICKY
            }
        }
    }

    private fun handleRestart(intent: Intent): Int {
        when (lifecycle.state.phase) {
            ServerPhase.RUNNING -> {
                runtime.stop()
                lifecycle.crash("用户请求重启，旧实例已停止")
            }

            ServerPhase.STARTING -> {
                runtime.stop()
                lifecycle.startFailed("用户请求重启，旧实例已停止")
            }

            else -> Unit
        }
        // A restart re-uses the address that was requested originally unless the intent
        // carries a new one; the server identity itself is unchanged.
        val previous = lifecycle.state.requested ?: lifecycle.state.bound
        val restartIntent = Intent(intent).apply {
            action = ACTION_START
            if (!hasExtra(EXTRA_ADDRESS) && previous != null) {
                putExtra(EXTRA_ADDRESS, previous.display)
            }
        }
        return handleStart(restartIntent)
    }

    private fun handleStop(startId: Int): Int {
        // Set before any callback can run: the FAILED phase below survives the stop, and a
        // connectivity callback must not post its model back into the notification shade.
        explicitlyStopped = true
        runtime.stop()
        // D-A-483: the notification STOP action reaches only the service, so the live
        // fact must be cleared here for the UI to stop naming an address.
        ServerLiveState.markStopped()
        when (lifecycle.state.phase) {
            ServerPhase.STARTING, ServerPhase.RUNNING -> {
                lifecycle.stop()
                lifecycle.stopped()
            }

            ServerPhase.FAILED -> {
                // Already failed; persisting the token state keeps the next start honest.
            }

            else -> Unit
        }
        // A fresh process receiving a stop command without a root must not invent one
        // (D-A-452): the write would land in the default root while the real root keeps
        // its stale RUNNING record. Only clean up the notification in that case.
        if (stopMayPersist) persistState()
        // stopSelfResult only ends the service while this stop is still the latest start
        // request. A newer start already queued (fast mode switch) owns the service and
        // needs the foreground status it is about to re-render, so the foreground
        // notification is only removed when the service is really ending (D-A-472).
        if (ServerStopPolicy.removeForegroundNotification(stopSelfResult(startId))) {
            removeForegroundNotification()
        }
        return START_NOT_STICKY
    }

    private fun removeForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        notificationManager?.cancel(ServerNotifications.NOTIFICATION_ID)
    }

    private fun enterFailed(reason: String) {
        runtime.stop()
        // D-A-483: a bind failure must retract any optimistic "start accepted" claim.
        // D-A-494: a boolean cannot distinguish this failure from a pending start, so
        // publish the reason for the in-app status page instead of only the notification.
        ServerLiveState.markFailed(reason)
        when (lifecycle.state.phase) {
            ServerPhase.STARTING -> lifecycle.startFailed(reason)
            ServerPhase.RUNNING -> lifecycle.crash(reason)
            else -> Unit
        }
        persistState()
        // This failure's reason is the only diagnostic the user sees: it must replace any
        // address notice left by an earlier command and must survive later network
        // callbacks, which re-render the notification from the field (D-A-460/D-A-461).
        addressNotice.set(reason)
        // Keep the foreground notification visible with a restart action so the user sees
        // the failure; the service stays alive only until the user stops it.
        postNotification(ServerNotifications.forFailure(lifecycle.state, reason))
    }

    private fun configureStore(intent: Intent) {
        // A command without EXTRA_DATA_ROOT must keep the root already in use
        // (D-A-449): stopIntent / redelivered commands may omit it, and falling
        // back to the default root would persist state and recover the outbox in
        // a different directory than the live runtime uses.
        val requested = intent.getStringExtra(EXTRA_DATA_ROOT)
        val current = if (::dataRoot.isInitialized) dataRoot.root else null
        stopMayPersist = DataRootSelection.stopMayPersist(requested, current)
        val root = DataRootSelection.choose(
            requested = requested,
            current = current,
            defaultPath = File(filesDir, DEFAULT_DATA_DIRECTORY).absolutePath,
        )
        dataRoot = root
        root.root.toFile().mkdirs()
        stateStore = ServerStateStore(root)
        outboxStore = OutboxStore(root)
    }

    private fun parseAddress(intent: Intent): ServerAddress? {
        val raw = intent.getStringExtra(EXTRA_ADDRESS)
            ?: stateStore.load().requested?.display
            ?: return null
        return ServerAddress.parse(raw)
    }

    private fun persistState() {
        runCatching { stateStore.save(lifecycle.state) }
    }

    private fun createChannel() {
        val manager = notificationManager ?: return
        val channel = NotificationChannel(
            ServerNotifications.CHANNEL_ID,
            ServerNotifications.CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "手机服务器运行状态"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun postNotification(model: openchat.server.android.lifecycle.ServerNotificationModel) {
        val manager = notificationManager ?: return
        if (!model.visible) {
            manager.cancel(ServerNotifications.NOTIFICATION_ID)
            return
        }
        val builder = Notification.Builder(this, model.channelId)
            .setContentTitle(model.title)
            .setContentText(model.text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(model.ongoing)
            .setOnlyAlertOnce(true)
        model.addressNotice?.let { builder.setSubText(it) }
        launchIntent()?.let { content ->
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this,
                    REQUEST_CONTENT,
                    content,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        when (model.action) {
            ServerNotificationAction.STOP -> builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "停止",
                    actionPendingIntent(ACTION_STOP, REQUEST_STOP),
                ).build(),
            )

            ServerNotificationAction.RESTART -> builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_media_play),
                    "重新启动",
                    actionPendingIntent(ACTION_RESTART, REQUEST_RESTART),
                ).build(),
            )

            ServerNotificationAction.NONE -> Unit
        }
        val notification = builder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                ServerNotifications.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(ServerNotifications.NOTIFICATION_ID, notification)
        }
    }

    private fun actionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, OpenchatServerService::class.java).apply {
            this.action = action
            putExtra(EXTRA_USER_INITIATED, true)
            putExtra(EXTRA_DATA_ROOT, dataRoot.root.toString())
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun launchIntent(): Intent? =
        packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun registerNetworkCallback() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refreshNetwork()

            override fun onLost(network: Network) = refreshNetwork()

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                refreshNetwork()
        }
        networkCallback = callback
        runCatching { manager.registerDefaultNetworkCallback(callback) }
    }

    private fun unregisterNetworkCallback() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    private fun refreshNetwork() {
        // None clears the subtext: a recovered interface must not keep showing the old
        // "address unavailable" notice (D-A-456). Only a live run owns this subtext; in
        // FAILED it is the failure reason and must survive network callbacks (D-A-460).
        val evaluated = AddressChangeDetector.evaluate(lifecycle.state.bound, networkSnapshot())
        addressNotice.update { current ->
            // Read the phase inside the holder's monitor: a transition published before
            // this point is visible here and keeps a FAILED run's reason intact
            // (D-A-460/D-A-515). A stale pre-transition phase evaluated outside the lock
            // could otherwise clear the notice the main thread just published.
            nextAddressNotice(
                phase = lifecycle.state.phase,
                current = current,
                evaluated = evaluated,
            )
        }
        refreshNotification()
    }

    private fun networkSnapshot(): NetworkSnapshot = NetworkSnapshot(
        bound = lifecycle.state.bound,
        localAddresses = localAddresses(),
    )

    private fun localAddresses(): Set<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .toSet()
    }.getOrDefault(emptySet())

    private fun refreshNotification() {
        val phase = lifecycle.state.phase
        if (!ServerNotifications.shouldRefreshNotification(phase, explicitlyStopped, destroying)) return
        postNotification(ServerNotifications.forState(lifecycle.state, addressNotice.value))
    }

    companion object {
        const val ACTION_START = "openchat.server.action.START"
        const val ACTION_STOP = "openchat.server.action.STOP"
        const val ACTION_RESTART = "openchat.server.action.RESTART"

        const val EXTRA_ADDRESS = "openchat.server.extra.ADDRESS"
        const val EXTRA_DATA_ROOT = "openchat.server.extra.DATA_ROOT"
        const val EXTRA_USER_INITIATED = "openchat.server.extra.USER_INITIATED"

        /** Fixed child of the app files directory; all server data stays below it (AC-24). */
        const val DEFAULT_DATA_DIRECTORY = "openchat"

        private const val REQUEST_CONTENT = 0x0C10
        private const val REQUEST_STOP = 0x0C11
        private const val REQUEST_RESTART = 0x0C12

        /** Intent that a visible management page uses to start the server. */
        fun startIntent(context: Context, address: ServerAddress, dataRoot: String? = null): Intent =
            Intent(context, OpenchatServerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ADDRESS, address.display)
                putExtra(EXTRA_USER_INITIATED, true)
                dataRoot?.let { putExtra(EXTRA_DATA_ROOT, it) }
            }

        fun stopIntent(context: Context): Intent =
            Intent(context, OpenchatServerService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_USER_INITIATED, true)
            }

        fun restartIntent(context: Context, address: ServerAddress? = null, dataRoot: String? = null): Intent =
            Intent(context, OpenchatServerService::class.java).apply {
                action = ACTION_RESTART
                putExtra(EXTRA_USER_INITIATED, true)
                address?.let { putExtra(EXTRA_ADDRESS, it.display) }
                dataRoot?.let { putExtra(EXTRA_DATA_ROOT, it) }
            }
    }
}
