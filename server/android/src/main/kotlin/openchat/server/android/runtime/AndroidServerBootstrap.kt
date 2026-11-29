package openchat.server.android.runtime

import android.content.Context
import android.util.Log
import openchat.server.android.identity.IdentityStoreException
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
    private const val TAG = "OpenchatIdentity"

    /**
     * Why the phone server could not be installed, or null (D-A-420).
     *
     * A broken identity must not rotate the trust root and must not crash the whole client
     * app in [android.app.Application.onCreate]. The server stays uninstalled (no module, no
     * phantom server), the client remains usable, and this message is the surface a future
     * diagnostics screen can read.
     */
    @Volatile
    var identityFailure: String? = null
        private set

    fun install(
        context: Context,
        displayName: String = DISPLAY_NAME,
        serverVersion: String = "0.1.0",
    ) {
        val identity = try {
            ServerIdentityStore(File(context.filesDir, IDENTITY_DIRECTORY)).loadOrCreate()
        } catch (failure: IdentityStoreException) {
            identityFailure = failure.message
            Log.e(TAG, "phone-server identity unavailable: ${failure.message}")
            return
        }
        identityFailure = null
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
