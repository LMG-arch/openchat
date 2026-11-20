package openchat.client.android.mode

/**
 * Single-APK run modes (T-P7-03 / spec C31, C34).
 *
 * The same APK can run as a client, as a phone server, or as both at once. The mode is a
 * runtime choice, not a build flavour: the release still produces exactly one APK (C34).
 */
enum class AppRunMode(val label: String, val description: String) {
    CLIENT_ONLY(
        label = "仅客户端",
        description = "只使用远程服务器；本机不监听任何端口。",
    ),
    SERVER_ONLY(
        label = "仅手机服务器",
        description = "本机作为服务器，其他设备连接这里；本机客户端界面不启用。",
    ),
    COMBINED(
        label = "组合模式",
        description = "本机同时运行服务器与客户端，客户端通过回环地址连接本机服务器。",
    );

    companion object {
        /** Unknown or missing persisted values fall back to the conservative client-only mode. */
        fun parse(raw: String?): AppRunMode = entries.firstOrNull { it.name == raw } ?: CLIENT_ONLY
    }
}

/**
 * Combined-mode loopback endpoint (spec 10.7: same-device servers default to listening on
 * the loopback interface only). The host is fixed: an arbitrary LAN address would widen the
 * reachable surface without the user asking for it.
 */
data class LoopbackEndpoint(val port: Int = DEFAULT_PORT) {
    init {
        require(port in 1..65535) { "port must be within 1..65535" }
    }

    val host: String get() = HOST
    val baseUrl: String get() = "http://$HOST:$port"
    val display: String get() = "$HOST:$port"

    companion object {
        const val HOST = "127.0.0.1"
        const val DEFAULT_PORT = 17650

        /** Only an explicit loopback URL counts; anything else is rejected. */
        fun isLoopback(baseUrl: String): Boolean = parseHost(baseUrl) == HOST

        fun parseHost(baseUrl: String): String? {
            val trimmed = baseUrl.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true)) return null
            val authority = trimmed.substring("http://".length).substringBefore('/')
            if (authority.isEmpty()) return null
            val host = when {
                authority.startsWith("[") -> authority.substringBefore(']') + "]"
                ':' in authority -> authority.substringBefore(':')
                else -> authority
            }
            return host.takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * What a chosen mode means for the process. Serving the UI from this plan keeps the
 * decision in one tested place instead of scattering mode checks through screens.
 */
data class RunModePlan(
    val mode: AppRunMode,
    val startsLocalServer: Boolean,
    val clientEnabled: Boolean,
    val loopbackBaseUrl: String?,
    /** Address the local server binds; null when this mode starts no server. */
    val bindHost: String? = null,
) {
    init {
        if (startsLocalServer) {
            require(mode != AppRunMode.CLIENT_ONLY) { "client-only mode must not start a local server" }
        }
        if (!clientEnabled) {
            require(loopbackBaseUrl == null) { "a disabled client has no loopback server to talk to" }
        }
        if (loopbackBaseUrl != null) {
            require(LoopbackEndpoint.isLoopback(loopbackBaseUrl)) {
                "loopback base URL must point at ${LoopbackEndpoint.HOST}"
            }
        }
    }
}

/** Wildcard bind host used by server-only mode so other devices can reach this phone. */
const val WILDCARD_HOST = "0.0.0.0"

fun AppRunMode.plan(port: Int = LoopbackEndpoint.DEFAULT_PORT): RunModePlan = when (this) {
    AppRunMode.CLIENT_ONLY -> RunModePlan(
        mode = this,
        startsLocalServer = false,
        clientEnabled = true,
        loopbackBaseUrl = null,
    )
    AppRunMode.SERVER_ONLY -> RunModePlan(
        mode = this,
        startsLocalServer = true,
        clientEnabled = false,
        loopbackBaseUrl = null,
        // Server-only exists so other devices can connect; the LAN wildcard is the point.
        bindHost = WILDCARD_HOST,
    )
    AppRunMode.COMBINED -> RunModePlan(
        mode = this,
        startsLocalServer = true,
        clientEnabled = true,
        loopbackBaseUrl = LoopbackEndpoint(port).baseUrl,
        // Same-device default: listen on loopback only (spec 10.7).
        bindHost = LoopbackEndpoint.HOST,
    )
}

/** Initialization state shown on the mode-selection and phone-server pages (spec 9.2). */
enum class ModeInitStatus(val label: String) {
    IDLE("未启动"),
    STARTING("启动中"),
    READY("就绪"),
    FAILED("启动失败"),
}
