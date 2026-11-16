package openchat.relay

import kotlin.system.exitProcess

/**
 * 中继进程入口（`relay/server`，规格 10.10 / 1385 行）。
 *
 * 配置全部走**中继运营者自己的环境变量**，与主服务端附录 I 的 `OCH_*` 字典隔离：
 * 中继是独立可替换组件（C37），它的部署参数不挤进业务服务端的配置字典（D-A-132）。
 *
 * | 变量 | 含义 | 必填 |
 * |---|---|---|
 * | `RELAY_CREDENTIAL` | 中继票据（服务器注册时出示） | 是 |
 * | `RELAY_MAX_CONNECTIONS_PER_SERVER` | 单身份并发隧道上限（CFG-51 语义） | 否，默认 4 |
 * | `RELAY_MAX_BYTES_PER_SERVER` | 单身份累计字节上限（CFG-50 语义） | 否，默认 64 MiB |
 * | `RELAY_LEASE_SECONDS` | 注册租约秒数 | 否，默认 90 |
 * | `RELAY_CONTROL_PORT` / `RELAY_TUNNEL_PORT` / `RELAY_PUBLIC_PORT` | 三个监听口 | 否 |
 *
 * 启动日志只打印生效值，**不打印票据**（CK-08）。
 */
fun main(args: Array<String>) {
    val credential = System.getenv("RELAY_CREDENTIAL")?.trim().orEmpty()
    if (credential.isEmpty()) {
        System.err.println("relay: RELAY_CREDENTIAL 缺失；中继票据是认证服务器身份的唯一凭据，禁止空值启动")
        exitProcess(2)
    }

    val limits = RelayLimits(
        maxConnectionsPerServer = envPositive("RELAY_MAX_CONNECTIONS_PER_SERVER", 4L).toInt(),
        maxBytesPerServer = envPositive("RELAY_MAX_BYTES_PER_SERVER", 64L * 1024 * 1024),
        leaseSeconds = envPositive("RELAY_LEASE_SECONDS", 90L).toInt(),
    )

    // 数据面地址在监听后才确定，用可变持有者延迟绑定（不猜测端口）
    var announcedEndpoint: String = ""
    val registry = RelayRegistry(
        limits = limits,
        dataEndpoint = { announcedEndpoint },
    )

    val tunnel = RelayTunnelServer(
        registry = registry,
        tunnelPort = envPositive("RELAY_TUNNEL_PORT", 0).toInt(),
        publicPort = envPositive("RELAY_PUBLIC_PORT", 0).toInt(),
    )
    tunnel.start()
    announcedEndpoint = "tcp://127.0.0.1:${tunnel.boundTunnelPort}"

    val controlPort = envPositive("RELAY_CONTROL_PORT", 8088).toInt()
    val control = startRelayControlPlane(
        registry = registry,
        credential = credential,
        port = controlPort,
        onTokenIssued = { _, _ -> },
    )

    println(
        "relay: started control=$controlPort tunnel=${tunnel.boundTunnelPort} " +
            "public=${tunnel.boundPublicPort} " +
            "max_connections_per_server=${limits.maxConnectionsPerServer} " +
            "max_bytes_per_server=${limits.maxBytesPerServer} " +
            "lease_seconds=${limits.leaseSeconds} " +
            "(端到端 TLS 透传；中继不持有任何私钥、无解密路径)",
    )

    Runtime.getRuntime().addShutdownHook(
        Thread {
            runCatching { control.stop(1_000, 3_000) }
            runCatching { tunnel.stop() }
        },
    )
    Thread.currentThread().join()
}

private fun envPositive(name: String, default: Long): Long =
    System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        it.toLongOrNull()?.takeIf { v -> v > 0 }
            ?: run {
                System.err.println("relay: $name 必须为正整数，实际为「$it」")
                exitProcess(2)
            }
    } ?: default
