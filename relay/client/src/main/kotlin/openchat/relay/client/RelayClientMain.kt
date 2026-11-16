package openchat.relay.client

import kotlin.system.exitProcess

/**
 * 隧道客户端入口（部署在服务器侧，把中继公网口接回本地服务端）。
 *
 * | 变量 | 含义 | 必填 |
 * |---|---|---|
 * | `RELAY_SERVER_ID` | 稳定服务器 ID（来自服务器身份，**不随中继地址变化**，AC-27） | 是 |
 * | `RELAY_TUNNEL_TOKEN` | 注册时中继签发的隧道票据 | 是 |
 * | `RELAY_DATA_HOST` / `RELAY_DATA_PORT` | 中继数据面地址（注册响应的 `data_endpoint`） | 是 |
 * | `LOCAL_HOST` / `LOCAL_PORT` | 本地 openchat 服务端 | 否，默认 127.0.0.1:8080 |
 *
 * 启动日志不打印票据；状态变化（connected / retrying）以一行一条打印，便于运维判断可达性。
 */
fun main(args: Array<String>) {
    // 中继配置（CFG-47—52，AC-32）先解析：空配置是**合法降级**，不是错误。
    // 解析失败一律启动失败并点名变量——禁止静默降级成直连（否则运维以为隧道在跑）。
    val endpointConfig = try {
        RelayEndpointConfigParser.parse(System.getenv())
    } catch (e: RelayConfigException) {
        System.err.println("relay-client: 中继配置非法 [${e.code}] ${e.message}")
        exitProcess(2)
    }
    println("relay-client: ${endpointConfig.describe()}")
    if (endpointConfig is RelayEndpointConfig.Disabled &&
        System.getenv("RELAY_SERVER_ID").isNullOrBlank()
    ) {
        // 未启用公网中继且没有直连参数：按合法降级正常退出，不制造「假在线」。
        println("relay-client: 未启用中继，进程退出（同机 / 局域网直连不受影响）")
        return
    }

    val serverId = required("RELAY_SERVER_ID").also {
        if (!UUID_PATTERN.matches(it)) {
            System.err.println("relay-client: RELAY_SERVER_ID 必须是 UUID（稳定服务器 ID），实际为「$it」")
            exitProcess(2)
        }
    }
    val token = required("RELAY_TUNNEL_TOKEN")
    val dataHost = required("RELAY_DATA_HOST")
    val dataPort = required("RELAY_DATA_PORT").toIntOrNull()
        ?: run {
            System.err.println("relay-client: RELAY_DATA_PORT 必须是整数")
            exitProcess(2)
        }
    val localHost = System.getenv("LOCAL_HOST")?.trim()?.takeIf { it.isNotEmpty() } ?: "127.0.0.1"
    val localPort = System.getenv("LOCAL_PORT")?.trim()?.toIntOrNull() ?: 8080

    val client = RelayTunnelClient(
        serverId = serverId,
        tunnelToken = token,
        relayDataHost = dataHost,
        relayDataPort = dataPort,
        localHost = localHost,
        localPort = localPort,
        stateListener = { state ->
            when (state) {
                is TunnelState.Connected -> println("relay-client: connected relay=${state.relayAddress} local=$localHost:$localPort server_id=$serverId")
                is TunnelState.Retrying -> println("relay-client: retrying attempt=${state.attempt} delay_ms=${state.nextDelayMillis} reason=${state.reason} server_id=$serverId")
                TunnelState.Disconnected -> println("relay-client: disconnected server_id=$serverId")
            }
        },
    )

    Runtime.getRuntime().addShutdownHook(Thread { client.stop() })
    client.start().join()
}

private val UUID_PATTERN =
    Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-7[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$")

private fun required(name: String): String =
    System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }
        ?: run {
            System.err.println("relay-client: $name 必填，未配置不得启动（不静默降级为直连）")
            exitProcess(2)
        }
