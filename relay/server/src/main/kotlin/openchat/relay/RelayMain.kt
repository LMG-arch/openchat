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
 * | `RELAY_MAX_BYTES_PER_SECOND_PER_SERVER` | 单身份每秒转发字节上限（CFG-52 语义） | 否，默认不限 |
 * | `RELAY_BANNED_SERVER_IDS` | 运营者封禁清单（逗号分隔的稳定服务器 ID） | 否 |
 * | `RELAY_AUTH_FAILURE_BAN_THRESHOLD` | 连续认证失败自动封禁阈值（0 = 关闭自动封禁） | 否，默认 5 |
 * | `RELAY_OPERATOR_CONTACT` | 运营者联系方式（规格 10.10 公共中继四项义务之一） | 公共中继必填 |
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
        maxConnectionsPerServer = envPositiveInt("RELAY_MAX_CONNECTIONS_PER_SERVER", 4),
        maxBytesPerServer = envPositive("RELAY_MAX_BYTES_PER_SERVER", 64L * 1024 * 1024),
        leaseSeconds = envPositiveInt("RELAY_LEASE_SECONDS", 90),
        maxBytesPerSecondPerServer = envOptionalPositive("RELAY_MAX_BYTES_PER_SECOND_PER_SERVER"),
    )

    // 滥用控制三件套（T-P7-05 / 规格 10.10 可靠性与滥用控制段）
    val abuseLimits = RelayAbuseLimits(
        bannedServerIds = envCsv("RELAY_BANNED_SERVER_IDS"),
        authFailureBanThreshold = envNonNegative("RELAY_AUTH_FAILURE_BAN_THRESHOLD", 5),
        maxBytesPerSecondPerServer = limits.maxBytesPerSecondPerServer,
    )
    val abuse = RelayAbuseControl(abuseLimits)
    val operatorContact = System.getenv("RELAY_OPERATOR_CONTACT")?.trim().orEmpty()

    // 数据面地址在监听后才确定，用可变持有者延迟绑定（不猜测端口）
    var announcedEndpoint: String = ""
    val registry = RelayRegistry(
        limits = limits,
        abuse = abuse,
        dataEndpoint = { announcedEndpoint },
    )

    val tunnel = RelayTunnelServer(
        registry = registry,
        tunnelPort = envPositiveInt("RELAY_TUNNEL_PORT", 0),
        publicPort = envPositiveInt("RELAY_PUBLIC_PORT", 0),
    )
    tunnel.start()
    announcedEndpoint = "tcp://127.0.0.1:${tunnel.boundTunnelPort}"

    val controlPort = envPositiveInt("RELAY_CONTROL_PORT", 8088)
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
            "max_bytes_per_second_per_server=${limits.maxBytesPerSecondPerServer ?: "unlimited"} " +
            "auth_failure_ban_threshold=${abuseLimits.authFailureBanThreshold} " +
            "banned_server_ids=${abuse.bannedCount()} " +
            "operator_contact=${if (operatorContact.isEmpty()) "<未配置>" else operatorContact} " +
            "(端到端 TLS 透传；中继不持有任何私钥、无解密路径；" +
            "注册机制=运营者签发票据，滥用封禁=清单+连续失败阈值，流量与速率上限见上，联系方式见 operator_contact)",
    )

    Runtime.getRuntime().addShutdownHook(
        Thread {
            runCatching { control.stop(1_000, 3_000) }
            runCatching { tunnel.stop() }
        },
    )
    Thread.currentThread().join()
}

/** 可选正整数：未配置返回 null（表示不设该上限）；非法值启动失败并点名。 */
private fun envOptionalPositive(name: String): Long? =
    System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        it.toLongOrNull()?.takeIf { v -> v > 0 }
            ?: run {
                System.err.println("relay: $name 必须为正整数或留空，实际为「$it」")
                exitProcess(2)
            }
    }

/** 非负整数（允许 0 表示「关闭」某道闸）。 */
private fun envNonNegative(name: String, default: Int): Int =
    System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        it.toIntOrNull()?.takeIf { v -> v >= 0 }
            ?: run {
                System.err.println("relay: $name 必须为非负整数，实际为「$it」")
                exitProcess(2)
            }
    } ?: default

/** 逗号分隔清单（去空白、去空项）。 */
private fun envCsv(name: String): Set<String> =
    System.getenv(name)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        ?: emptySet()

/**
 * 解析必须落在 Int 范围的正整数（D-A-391）：`envPositive` 返回 Long，直接 `.toInt()` 时
 * 超界值静默截断（`RELAY_TUNNEL_PORT=4294967296` → 0，悄悄变成临时端口）。纯函数便于判据。
 */
internal fun positiveIntOrNull(raw: String?): Int? =
    raw?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()
        ?.takeIf { it > 0 && it <= Int.MAX_VALUE }
        ?.toInt()

/** Int 版本的环境正整数：缺失用默认值；非正 / 非数 / 超 Int 范围点名并以退出码 2 失败。 */
private fun envPositiveInt(name: String, default: Int): Int =
    System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        positiveIntOrNull(it) ?: run {
            System.err.println("relay: $name 必须为正整数且不超过 ${Int.MAX_VALUE}，实际为「$it」")
            exitProcess(2)
        }
    } ?: default

private fun envPositive(name: String, default: Long): Long =
    System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let {
        it.toLongOrNull()?.takeIf { v -> v > 0 }
            ?: run {
                System.err.println("relay: $name 必须为正整数，实际为「$it」")
                exitProcess(2)
            }
    } ?: default
