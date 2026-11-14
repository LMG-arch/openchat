package openchat.server

import io.ktor.server.netty.Netty
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.ConversationService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.event.WebhookDeliveryService
import openchat.core.event.WebhookSignature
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

/** Webhook 投递轮询间隔（秒）：单实例投递循环节奏，多实例随 T-P5-03 一并评估（D-A-049）。 */
private const val WEBHOOK_DISPATCH_POLL_SECONDS = 5L
private const val WEBHOOK_DISPATCH_INITIAL_DELAY_SECONDS = 5L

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
    val identityPem = java.nio.file.Files.readString(Path.of(config.identityKeyPath))
    val cursorCodec = OpaqueCursorCodec(identityPem.toByteArray())

    // ---- Webhook 投递（T-P2-06 / 附录 E 状态机 / 手册 FG-15）----
    // 签名密钥 = 服务器身份私钥（CFG-04，D-A-047）；退避基数 = CFG-35（附录 I 明文把
    // Webhook 重试与死信策略列入其生效与影响）；HTTP 调用在写临界区之外逐行推进（D-A-049）。
    val webhookDelivery = WebhookDeliveryService(
        db = db,
        transport = HttpWebhookTransport(config.webhookDeliveryTimeoutMs),
        signer = WebhookSignature.signerFor(IdentityCert.loadKeyPair(identityPem).private),
        backoffBaseSeconds = config.retryAfterSeconds,
    )
    val webhookScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "webhook-dispatch").apply { isDaemon = true }
    }
    webhookScheduler.scheduleWithFixedDelay(
        {
            try {
                val dispatched = webhookDelivery.dispatchDue(openchat.persistence.UtcClock.now())
                if (dispatched > 0) {
                    println("webhook dispatch round delivered=$dispatched")
                }
            } catch (exc: Throwable) {
                // 逐轮隔离：一轮失败不终止投递循环（FG-15：不得因单个 Agent 无限重试阻塞队列）
                println("webhook dispatch round failed: ${exc.javaClass.simpleName}: ${exc.message ?: "无消息"}")
            }
        },
        WEBHOOK_DISPATCH_INITIAL_DELAY_SECONDS,
        WEBHOOK_DISPATCH_POLL_SECONDS,
        java.util.concurrent.TimeUnit.SECONDS,
    )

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
            "recall_window=${config.recallWindowSeconds}s, " +
            "webhook(timeout=${config.webhookDeliveryTimeoutMs}ms, backoff_base=${config.retryAfterSeconds}s, " +
            "poll=${WEBHOOK_DISPATCH_POLL_SECONDS}s)",
    )
    server.start(wait = true)
}
