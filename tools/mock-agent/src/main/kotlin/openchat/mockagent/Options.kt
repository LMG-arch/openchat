package openchat.mockagent

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * mock-agent 启动参数（T-P2-10 / AC-03 外部文字闭环）。
 *
 * 口径：
 * - mock-agent 只通过开放的 HTTP / WS 接口工作（计划书 3.3：不依赖 App 内部代码）——
 *   认证用 Agent 凭证令牌，事件经 Webhook HTTPS 回调与 / 或 WebSocket 双通道接收
 *   （同一事件 ID 去重，H20），回复走 REST `POST /api/agent/v1/messages`；
 * - 参数解析失败打印用法并以退出码 2 结束（与 openchatctl CLI 同纪律）；
 * - HTTPS 回调证书由调用方注入（`--callback-key-pem` / `--callback-cert-pem`，PKCS#8 EC
 *   私钥 + X.509 证书 PEM）：mock-agent 是测试工具，不自签发证书、不生成临时密钥蒙混
 *   （对齐规格 I.5 纪律）；服务端信任面由装配侧决定（D-A-058），mock-agent 不放宽任何校验。
 */
data class Options(
    val baseUrl: String,
    val token: String,
    val accountId: String,
    val replyText: String,
    val channel: Channel,
    val callbackPort: Int?,
    val callbackHost: String,
    val callbackKeyPemPath: String?,
    val callbackCertPemPath: String?,
) {
    enum class Channel(val wire: String) { WEBHOOK("webhook"), WS("ws"), BOTH("both") }

    val wantsWebhook: Boolean get() = channel != Channel.WS
    val wantsWs: Boolean get() = channel != Channel.WEBHOOK

    /** REST / WS 统一走 base_url（CFG-01 语义）：回复与订阅都发到这里。 */
    fun apiUrl(path: String): String = baseUrl.trimEnd('/') + path

    /** WebSocket 事件通道地址：http → ws（https → wss），同主机同端口（T-P2-07 通道）。 */
    fun wsUrl(path: String): String {
        val uri = URI(baseUrl)
        val scheme = when (uri.scheme) {
            "https" -> "wss"
            "http" -> "ws"
            else -> error("base_url 必须是 http(s) URL: $baseUrl")
        }
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        return "$scheme://${uri.host}$portPart${path}"
    }

    /** Webhook 回调地址（D-A-050：投递目标必须 https，订阅创建侧强制校验）。 */
    fun callbackUrl(): String {
        val port = requireNotNull(callbackPort) { "callbackPort 未配置" }
        return "https://$callbackHost:$port/callback"
    }

    companion object {
        const val USAGE = "usage: mock-agent --base-url URL --token TOKEN --account-id ID " +
            "--reply-text TEXT [--channel webhook|ws|both] --callback-port N " +
            "[--callback-host HOST] --callback-key-pem PATH --callback-cert-pem PATH"

        fun parse(args: List<String>): Options {
            var baseUrl: String? = null
            var token: String? = null
            var accountId: String? = null
            var replyText: String? = null
            var channel = Channel.BOTH
            var callbackPort: Int? = null
            var callbackHost = "127.0.0.1"
            var keyPem: String? = null
            var certPem: String? = null

            var i = 0
            fun next(flag: String): String =
                args.getOrNull(++i)?.takeIf { !it.startsWith("--") }
                    ?: failUsage("$flag 缺少参数值")
            while (i < args.size) {
                when (val flag = args[i]) {
                    "--base-url" -> baseUrl = next(flag)
                    "--token" -> token = next(flag)
                    "--account-id" -> accountId = next(flag)
                    "--reply-text" -> replyText = next(flag)
                    "--channel" -> {
                        // 先取值再匹配：谓词不得有推进游标的副作用（枚举逐项求值会多次取值）
                        val value = next(flag)
                        channel = Channel.entries.firstOrNull { it.wire == value }
                            ?: failUsage("--channel 未登记: $value（可用值: webhook / ws / both）")
                    }
                    "--callback-port" -> callbackPort = next(flag).toIntOrNull()
                        ?.takeIf { it > 0 } ?: failUsage("--callback-port 必须为正整数")
                    "--callback-host" -> callbackHost = next(flag)
                    "--callback-key-pem" -> keyPem = next(flag)
                    "--callback-cert-pem" -> certPem = next(flag)
                    else -> failUsage("未知参数: $flag")
                }
                i += 1
            }
            val problems = mutableListOf<String>()
            if (baseUrl.isNullOrEmpty()) problems.add("--base-url 必填")
            if (token.isNullOrEmpty()) problems.add("--token 必填")
            if (accountId.isNullOrEmpty()) problems.add("--account-id 必填")
            if (replyText.isNullOrEmpty()) problems.add("--reply-text 必填")
            if (baseUrl != null) {
                try {
                    val uri = URI(baseUrl)
                    if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrEmpty()) {
                        problems.add("--base-url 必须是带主机的 http(s) URL: $baseUrl")
                    }
                } catch (exc: Exception) {
                    problems.add("--base-url 不是合法 URL: $baseUrl")
                }
            }
            if (channel != Channel.WS) {
                if (callbackPort == null) problems.add("--callback-port 必填（webhook 通道）")
                if (keyPem.isNullOrEmpty()) problems.add("--callback-key-pem 必填（webhook 通道）")
                if (certPem.isNullOrEmpty()) problems.add("--callback-cert-pem 必填（webhook 通道）")
            }
            if (problems.isNotEmpty()) failUsage(problems.joinToString("; "))
            keyPem?.let { requirePemFile(it, "--callback-key-pem") }
            certPem?.let { requirePemFile(it, "--callback-cert-pem") }
            return Options(
                baseUrl = baseUrl!!,
                token = token!!,
                accountId = accountId!!,
                replyText = replyText!!,
                channel = channel,
                callbackPort = callbackPort,
                callbackHost = callbackHost,
                callbackKeyPemPath = keyPem,
                callbackCertPemPath = certPem,
            )
        }

        private fun requirePemFile(path: String, flag: String) {
            val file = Path.of(path)
            if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
                failUsage("$flag 指向的文件不存在或不可读: $path")
            }
        }

        private fun failUsage(message: String): Nothing {
            System.err.println("mock-agent: $message")
            System.err.println(USAGE)
            kotlin.system.exitProcess(2)
        }
    }
}
