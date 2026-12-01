package openchat.server.android.lifecycle

/**
 * Whether a stop command may tear the foreground notification down.
 *
 * `Service.stopSelfResult(startId)` answers `true` only while the stop command is still
 * the most recent start request. A `false` answer means a newer start command is already
 * queued — for example a fast CLIENT_ONLY → COMBINED mode switch — and that command owns
 * the service from here on: it will post its own startup notice on the next main-thread
 * turn, so the stop must leave the foreground status and notification in place instead of
 * removing them under it (D-A-472).
 */
object ServerStopPolicy {
    fun removeForegroundNotification(stopSelfResult: Boolean): Boolean = stopSelfResult
}
