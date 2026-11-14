package openchat.mockagent

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.ByteArrayInputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * mock-agent 的 Webhook 回调端点（T-P2-10 / KI-004）：JDK 内置 HttpsServer + TLS，
 * 无第三方依赖。投递目标必须 https（D-A-050，规格 7.8），故 mock-agent 以注入的
 * 自签证书（PKCS#8 EC 私钥 + X.509 证书 PEM）开启 HTTPS；证书信任面由服务端装配侧
 * 决定（D-A-058 走 javax.net.ssl 标准机制），本类不做也不放宽任何校验。
 *
 * 处理纪律：收到投递即读走请求体、立即回应 200（附录 E 状态机的接收方义务——快速
 * 确认，避免服务端传输超时重试），事件交给 [AgentLoop] 异步处理。
 */
class CallbackServer(
    private val options: Options,
    private val log: PrintStream,
    private val onEnvelope: (String) -> Unit,
) {
    private lateinit var server: HttpsServer

    /** 启动并返回回调 URL（https://<host>:<port>/callback）。 */
    fun start(): String {
        val port = requireNotNull(options.callbackPort) { "callbackPort 未配置" }
        val sslContext = buildSslContext()
        server = HttpsServer.create(InetSocketAddress(options.callbackHost, port), 0)
        server.httpsConfigurator = HttpsConfigurator(sslContext)
        server.executor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "mock-agent-callback").apply { isDaemon = true }
        }
        server.createContext("/callback") { exchange -> handle(exchange) }
        server.start()
        val url = options.callbackUrl()
        log.println("MOCKAGENT CALLBACK_STARTED url=$url")
        return url
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            val body = it.requestBody.readAllBytes().toString(Charsets.UTF_8)
            when (it.requestMethod) {
                "POST" -> {
                    onEnvelope(body)
                    it.sendResponseHeaders(200, -1)
                }
                else -> it.sendResponseHeaders(405, -1)
            }
        }
    }

    fun stop() {
        if (::server.isInitialized) server.stop(0)
    }

    /**
     * 从注入的 PEM 构造 TLS 上下文：PKCS#8 EC 私钥 + 自签证书入内存 KeyStore
     * （PKCS12），KeyManagerFactory 提供；TrustManager 用 JDK 默认（回调端不做
     * 客户端证书校验，不是校验放宽——是服务端 TLS 的常规默认语义）。
     */
    private fun buildSslContext(): SSLContext {
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(
            PKCS8EncodedKeySpec(Base64.getDecoder().decode(pemBody(readFile(options.callbackKeyPemPath!!)))),
        )
        val certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(Base64.getDecoder().decode(pemBody(readFile(options.callbackCertPemPath!!)))))
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("mock-agent", privateKey, EMPTY_PASSWORD, arrayOf<Certificate>(certificate))
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, EMPTY_PASSWORD)
        }.keyManagers
        return SSLContext.getInstance("TLS").apply {
            init(keyManagers, null, SecureRandom())
        }
    }

    private fun readFile(path: String): String = java.nio.file.Files.readString(java.nio.file.Path.of(path))

    companion object {
        private val EMPTY_PASSWORD = CharArray(0)

        /**
         * 剥离 PEM 装甲与空白，只保留 base64 正文（装甲行可能带算法名，按前缀识别；
         * 标记常量程序化拼接，避免源码出现完整块标记字面量——对齐 IdentityCert 纪律）。
         */
        internal fun pemBody(pem: String): String {
            val begin = "-".repeat(5) + "BEGIN "
            val end = "-".repeat(5) + "END "
            return pem.lineSequence()
                .map { it.trim() }
                .filter { line -> line.isNotEmpty() && !line.startsWith(begin) && !line.startsWith(end) }
                .joinToString("")
        }
    }
}
