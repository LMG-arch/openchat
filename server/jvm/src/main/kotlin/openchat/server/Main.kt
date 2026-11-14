package openchat.server

import io.ktor.server.netty.Netty
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import openchat.core.servermeta.ServerMetadataService
import openchat.core.servermeta.ServerMetadataSettings
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import java.nio.file.Path

/**
 * 服务端启动入口（server-jvm / T-P1-07 起步）：
 * 读取部署配置 → 打开统一数据根目录（CFG-64，迁移自动执行）→ 播种稳定身份（M001）→
 * 装配元信息领域服务 → 监听 CFG-01 端口成分。
 *
 * 启动失败即进程失败（配置缺失 / 身份私钥缺失 / 迁移失败），禁止带病服务。
 */
fun main() {
    val config = OchRuntimeConfig.fromEnv(System.getenv()::get)
    val dataRoot = DataRoot.of(Path.of(config.dataDir), resolvedFrom = "OCH_DATA_DIR")
    val db = SqliteDatabase.open(dataRoot)
    ServerIdentityBootstrap.ensure(db, config.identityKeyPath)

    val metadataService = ServerMetadataService(
        db,
        ServerMetadataSettings(
            baseUrl = config.baseUrl,
            displayName = config.displayName,
            serverVersion = ServerVersions.SERVER_VERSION,
            contractVersion = openchat.contracts.ApiVersions.CONTRACT_VERSION,
            federationNoticeEnabled = config.federationNoticeEnabled,
            selfRegistrationEnabled = config.selfRegistrationEnabled,
            registrationMethod = config.registrationMethod,
            registrationDailyQuota = config.registrationDailyQuota,
            mediaMaxFileBytes = config.mediaMaxFileBytes,
            mediaMaxVoiceSeconds = config.mediaMaxVoiceSeconds,
            storageBytesPerAccount = config.storageBytesPerAccount,
            transcribeAdapter = config.transcribeAdapter,
            pushAdapter = config.pushAdapter,
            relayType = config.relayType,
            relayUrl = config.relayUrl,
        ),
    )

    val server = embeddedServer(Netty, port = config.listenPort) {
        routing { serverV1(metadataService) }
    }
    println("openchat server listening on :${config.listenPort} (base_url=${config.baseUrl}, data=${dataRoot.path})")
    server.start(wait = true)
}
