package openchat.server.android.runtime

import android.content.Context
import openchat.server.android.identity.ServerIdentityStore
import java.io.File

/**
 * Process-start wiring for the single-APK build (T-P7-03).
 *
 * Identity material lives in `filesDir/identity/`, deliberately outside the single data
 * root (`filesDir/openchat-data`) so backups never contain key material. The route module
 * is registered once and read lazily by the foreground service, which keeps the "no module,
 * no phantom server" guard from T-P7-02 intact.
 */
object AndroidServerBootstrap {
    const val IDENTITY_DIRECTORY = "identity"
    const val DISPLAY_NAME = "星语手机服务器"

    fun install(
        context: Context,
        displayName: String = DISPLAY_NAME,
        serverVersion: String = "0.1.0",
    ) {
        val identity = ServerIdentityStore(File(context.filesDir, IDENTITY_DIRECTORY)).loadOrCreate()
        ServerModuleRegistry.install {
            MetadataServerModule(
                identity = identity,
                config = ServerMetadataConfig(
                    displayName = displayName,
                    serverVersion = serverVersion,
                ),
            )
        }
    }
}
