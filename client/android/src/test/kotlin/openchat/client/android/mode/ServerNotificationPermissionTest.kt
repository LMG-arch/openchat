package openchat.client.android.mode

import android.Manifest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ServerNotificationPermissionTest {
    @Test
    fun `platforms before android 13 need no notification permission`() {
        assertNull(ServerNotificationPermission.requiredPermission(32))
    }

    @Test
    fun `android 13 and later require the post notifications permission`() {
        // Without the grant the foreground-service notification is hidden, which would
        // remove the visible state and stop action AC-24 requires (D-A-463).
        assertEquals(
            Manifest.permission.POST_NOTIFICATIONS,
            ServerNotificationPermission.requiredPermission(33),
        )
        assertEquals(
            Manifest.permission.POST_NOTIFICATIONS,
            ServerNotificationPermission.requiredPermission(36),
        )
    }
}
