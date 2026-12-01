package openchat.client.android.mode

import android.Manifest
import android.os.Build

/**
 * The runtime permission the ongoing phone-server notification needs (D-A-463).
 *
 * Android 13 (API 33) introduced `POST_NOTIFICATIONS`. Without it the foreground service
 * still runs, but its on-going notification is not shown, so the user loses the visible
 * run state and the stop / restart actions required by AC-24. Before 33 posting needs no
 * runtime grant, so there is nothing to request.
 */
object ServerNotificationPermission {
    fun requiredPermission(sdkInt: Int): String? =
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null
}
