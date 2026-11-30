package openchat.server.android.runtime

import android.content.Context
import android.util.Log
import openchat.server.android.identity.IdentityStoreException
import openchat.server.android.identity.ServerIdentity
import openchat.server.android.identity.ServerIdentityStore
import java.io.File

/**
 * Outcome of acquiring identity material at process start (D-A-427).
 *
 * Identity acquisition is the first thing `Application.onCreate` does for the phone server;
 * it must never throw for an ordinary failure (missing directory, read-only storage, full
 * disk), only report the reason so the server can stay uninstalled while the client runs.
 */
internal sealed interface IdentityAcquisition {
    data class Ready(val identity: ServerIdentity) : IdentityAcquisition

    data class Unavailable(val reason: String) : IdentityAcquisition
}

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
        val acquisition = acquireIdentity(
            load = {
                ServerIdentityStore(File(context.filesDir, IDENTITY_DIRECTORY)).loadOrCreate()
            },
            logger = { Log.e(TAG, it) },
        )
        when (acquisition) {
            is IdentityAcquisition.Unavailable -> {
                identityFailure = acquisition.reason
                return
            }
            is IdentityAcquisition.Ready -> {
                identityFailure = null
                ServerModuleRegistry.install {
                    MetadataServerModule(
                        identity = acquisition.identity,
                        config = ServerMetadataConfig(
                            displayName = displayName,
                            serverVersion = serverVersion,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Loads or creates the phone-server identity without ever letting an ordinary failure
     * escape (D-A-427).
     *
     * `ServerIdentityStore.loadOrCreate()` reports a broken existing identity through
     * [IdentityStoreException], but first-install creation can also fail with an
     * [java.io.IOException] (full disk, read-only directory) or a plain
     * [IllegalStateException] (`mkdirs` failure). Both used to propagate straight into
     * `Application.onCreate` and crash the client. Every [Exception] is now logged and
     * reported as [IdentityAcquisition.Unavailable]; [Error] is deliberately not caught.
     */
    internal fun acquireIdentity(
        load: () -> ServerIdentity,
        logger: (String) -> Unit,
    ): IdentityAcquisition {
        val identity = try {
            load()
        } catch (failure: Exception) {
            val reason = failure.message?.takeIf { it.isNotBlank() }
                ?: "身份初始化失败（${failure::class.java.simpleName}）"
            val detail = if (failure is IdentityStoreException) {
                "phone-server identity unavailable: $reason"
            } else {
                "phone-server identity initialization failed: $reason"
            }
            logger(detail)
            return IdentityAcquisition.Unavailable(reason)
        }
        return IdentityAcquisition.Ready(identity)
    }
}
