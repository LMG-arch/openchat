package openchat.server

import io.ktor.server.netty.Netty
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.servermeta.ServerMetadataService
import openchat.core.servermeta.ServerMetadataSettings
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import java.nio.file.Path

/**
 * 服务端启动入口（server-jvm / T-P1-07 起步 / T-P1-08 写基础设施装配）：
 * 读取部署配置 → 打开统一数据根目录（CFG-64，迁移自动执行）→ 播种稳定身份（M001）→
 * 装配元信息领域服务与标准写操作管线（认证 / 幂等 / 限流 / 审计 / 服务端序号）→
 * 监听 CFG-01 端口成分。统一 Web 平台静态资源（/console，T-P1-10）由本进程 classpath 提供。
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

    // ---- 标准写操作基础设施（计划书 4.2 / T-P1-08）----
    // P2 起的写路由经 WriteRoutes.executeStandardWrite 接入本管线；
    // 此处装配即完成 CFG-31 / 34 / 41 的启动期校验（缺失或非法直接启动失败）。
    val rateLimiter = RateLimiter(config.rateLimitRequestsPerMinute)
    val writePipeline = WritePipeline(
        db = db,
        authResolver = CallerAuthResolver(AgentCredentialService(db), DeviceSessionService(db)),
        idempotency = WriteIdempotencyService(db),
        audit = ApiRequestAuditWriter(),
        rateLimiter = rateLimiter,
        protectionBus = ResourceProtectionBus(),
        idempotencyTtlSeconds = config.idempotencyResultTtlSeconds,
        retryAfterSeconds = config.retryAfterSeconds,
        sourceTagEnabled = config.auditSourceTagEnabled,
    )

    val server = embeddedServer(Netty, port = config.listenPort) {
        routing {
            consoleAssets()
            serverV1(metadataService)
        }
    }
    println(
        "openchat server listening on :${config.listenPort} (base_url=${config.baseUrl}, data=${dataRoot.path}) " +
            "write-infrastructure ready (rate_limit=${config.rateLimitRequestsPerMinute}/min, " +
            "idempotency_ttl=${config.idempotencyResultTtlSeconds}s, " +
            "source_tag=${config.auditSourceTagEnabled})",
    )
    server.start(wait = true)
}
