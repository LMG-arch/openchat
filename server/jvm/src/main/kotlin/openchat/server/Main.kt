package openchat.server

import io.ktor.server.netty.Netty
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.message.ConversationSyncService
import openchat.core.message.MessageLifecycleService
import openchat.core.message.MessageService
import openchat.core.message.ReadPositionService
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
    val authResolver = CallerAuthResolver(AgentCredentialService(db), DeviceSessionService(db))
    val writePipeline = WritePipeline(
        db = db,
        authResolver = authResolver,
        idempotency = WriteIdempotencyService(db),
        audit = ApiRequestAuditWriter(),
        rateLimiter = rateLimiter,
        protectionBus = ResourceProtectionBus(),
        idempotencyTtlSeconds = config.idempotencyResultTtlSeconds,
        retryAfterSeconds = config.retryAfterSeconds,
        sourceTagEnabled = config.auditSourceTagEnabled,
    )

    // ---- 会话与消息领域服务（T-P2-01 / T-P2-02 / FR-MSG-019）----
    val conversations = ConversationService(db)
    val messages = MessageService(db)
    val readPositions = ReadPositionService(db)
    // 游标签名密钥：服务器身份私钥文件字节（CFG-04 启动时已保证存在），只驻进程内存，
    // 不落数据目录、不进配置（不发明新变量）
    val cursorCodec = OpaqueCursorCodec(java.nio.file.Files.readAllBytes(Path.of(config.identityKeyPath)))

    val server = embeddedServer(Netty, port = config.listenPort) {
        routing {
            consoleAssets()
            serverV1(metadataService)
            appV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                conversations = conversations,
                messages = messages,
                readPositions = readPositions,
                conversationList = ConversationListReadModel(db),
                syncService = ConversationSyncService(db),
                lifecycle = MessageLifecycleService(db),
                cursorCodec = cursorCodec,
                sessionDefaultLimit = config.paginationSessionDefaultLimit,
                searchDefaultLimit = config.paginationSearchDefaultLimit,
                maxLimit = config.paginationMaxLimit,
                recallWindowSeconds = config.recallWindowSeconds,
                sourceTagEnabled = config.auditSourceTagEnabled,
            )
        }
    }
    println(
        "openchat server listening on :${config.listenPort} (base_url=${config.baseUrl}, data=${dataRoot.path}) " +
            "write-infrastructure ready (rate_limit=${config.rateLimitRequestsPerMinute}/min, " +
            "idempotency_ttl=${config.idempotencyResultTtlSeconds}s, " +
            "source_tag=${config.auditSourceTagEnabled}, " +
            "pagination(default=${config.paginationDefaultLimit}, max=${config.paginationMaxLimit}, " +
            "session=${config.paginationSessionDefaultLimit}" +
            "${if (config.paginationSessionLimitIsFallback) " ← CFG-42 未配置，回落 CFG-39" else ""}, " +
            "search=${config.paginationSearchDefaultLimit}" +
            "${if (config.paginationSearchLimitIsFallback) " ← CFG-44 未配置，回落 CFG-39" else ""}), " +
            "recall_window=${config.recallWindowSeconds}s)",
    )
    server.start(wait = true)
}
