package openchat.server.android.runtime

import io.ktor.server.application.Application
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import openchat.server.android.lifecycle.ServerAddress

/**
 * The application wiring the embedded server should install. T-P7-03 supplies the real
 * route module; T-P7-02 only owns the lifecycle around it. Keeping this as an explicit
 * injection point means the runtime never silently starts an empty server and never
 * invents routes that are not registered in `contracts/`.
 */
fun interface ServerModule {
    fun install(application: Application)
}

/** Minimal engine seam so start/stop behaviour is unit-testable without opening a socket. */
interface ServerEngine {
    fun start()
    fun stop()
}

sealed interface ServerStartResult {
    data class Started(val address: ServerAddress) : ServerStartResult
    data class Failed(val reason: String) : ServerStartResult
}

interface AndroidServerRuntime {
    val running: Boolean
    fun start(address: ServerAddress, module: ServerModule): ServerStartResult
    fun stop()
}

/**
 * Registry the single-APK mode entry (T-P7-03) installs once at process start. Until it is
 * installed the foreground service refuses to start instead of reporting a phantom server.
 */
object ServerModuleRegistry {
    @Volatile
    private var provider: (() -> ServerModule)? = null

    fun install(provider: () -> ServerModule) {
        this.provider = provider
    }

    fun clear() {
        provider = null
    }

    fun current(): ServerModule? = provider?.invoke()
}

/**
 * Ktor-backed runtime. The embedded server is only considered running after `start`
 * returns; a throw during startup leaves [running] false so the lifecycle can move to
 * FAILED rather than pretending the phone server is reachable.
 */
class KtorAndroidServerRuntime(
    private val engineFactory: (ServerAddress, ServerModule) -> ServerEngine = ::ktorNettyEngine,
) : AndroidServerRuntime {
    /** D-A-525: serialize start/stop so concurrent calls cannot leak a second engine. */
    private val lock = Any()

    @Volatile
    private var engine: ServerEngine? = null

    override val running: Boolean get() = engine != null

    override fun start(address: ServerAddress, module: ServerModule): ServerStartResult = synchronized(lock) {
        if (engine != null) {
            return@synchronized ServerStartResult.Failed("服务器已在运行，不能重复启动")
        }
        try {
            val created = engineFactory(address, module)
            try {
                created.start()
            } catch (failure: Throwable) {
                // D-A-459: a start that throws may already have bound the port or
                // spawned engine threads before failing (for example during module
                // install). Dropping the reference without stopping would leak them,
                // so every later attempt in this process fails as "address in use".
                runCatching { created.stop() }
                throw failure
            }
            engine = created
            ServerStartResult.Started(address)
        } catch (error: Throwable) {
            engine = null
            ServerStartResult.Failed(error.message ?: error::class.java.simpleName)
        }
    }

    override fun stop() {
        synchronized(lock) {
            val current = engine ?: return
            engine = null
            runCatching { current.stop() }
        }
    }
}

/** Production engine: Ktor Netty bound to the requested local address. */
fun ktorNettyEngine(address: ServerAddress, module: ServerModule): ServerEngine {
    val server = embeddedServer(Netty, host = address.host, port = address.port) {
        module.install(this)
    }
    return object : ServerEngine {
        override fun start() {
            server.start(wait = false)
        }

        override fun stop() {
            server.stop(gracePeriodMillis = 500, timeoutMillis = 3_000)
        }
    }
}
