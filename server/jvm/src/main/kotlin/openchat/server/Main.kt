package openchat.server

import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.netty.Netty
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import openchat.core.account.AccountPresenceService
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.CredentialInvalidationBus
import openchat.core.auth.DeviceSessionService
import openchat.core.conversation.GroupAccessGuard
import openchat.core.conversation.ConversationService
import openchat.core.conversation.ConversationListReadModel
import openchat.core.event.AgentEventPullService
import openchat.core.event.AgentSubscriptionService
import openchat.core.event.EventRetentionPolicy
import openchat.core.event.EventService
import openchat.core.event.WsConnectionRegistry
import openchat.core.event.WebhookDeliveryService
import openchat.core.event.WebhookSignature
import openchat.core.event.WebhookTransport
import openchat.core.infra.ApiRequestAuditReader
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.ApiRequestRetentionCleaner
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.ResourceProtectionEventWriter
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.adapters.mediaasr.TranscriptionRegistry
import openchat.adapters.push.PushNotificationDispatcher
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.media.TranscriptionService
import openchat.core.message.ConversationSyncService
import openchat.core.message.MessageLifecycleService
import openchat.core.message.MessageService
import openchat.core.message.ReadPositionService
import openchat.core.moment.MomentInteractionService
import openchat.core.moment.MomentService
import openchat.core.moment.MomentServiceLimits
import openchat.group.GroupLimits
import openchat.group.GroupMemberService
import openchat.group.GroupService
import openchat.contracts.model.AdminRuntimeLimits
import openchat.core.servermeta.FrontendControlStore
import openchat.core.servermeta.ServerMetadataService
import openchat.core.servermeta.ServerMetadataSettings
import openchat.persistence.IdentityClaimRegistry
import openchat.persistence.InstanceLease
import openchat.persistence.SqliteDatabase
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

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
    // CFG-64 / 规格 10.16.2：OCH_DATA_DIR 缺失时按平台默认路径初始化（D-A-389）。
    // 解析必须先于配置装配：配置里的 dataDir 来自这里解析出的绝对路径，而不是 required()。
    val runtime = loadServerRuntime()
    val config = runtime.config
    val dataRoot = runtime.dataRoot
    // 日志级别（CFG-56 / KI-018 / D-A-228）：装配期把 logback 根级别设为已登记级别，
    // 使运维按附录 I 设置的 `OCH_LOG_LEVEL` 真实生效（此前零读取点，设置后静默无效）。
    // 级别本身已在 OchRuntimeConfig 校验为已登记枚举，未登记值到不了这里。
    applyLogLevel(config.logLevel)
    // 单实例边界（规格 10.6 / AC-29 / D-A-156）：先占数据根独占锁，再打开数据库。
    // 同一数据根被第二个进程打开时在这里就 OCH-4006 失败（冲突 / 409，D-A-216），
    // 不会出现两进程共写一个库的分裂状态。
    val lease = InstanceLease.acquire(dataRoot)
    val db = SqliteDatabase.open(dataRoot)
    val identity = ServerIdentityBootstrap.ensure(db, config.identityKeyPath)
    // 同一 server_id 在本机只允许一个数据根占用（保留身份的迁移必须原实例先停用）
    val claim = IdentityClaimRegistry.claimRegistry().claim(identity.serverId, dataRoot)
    println(
        "openchat instance lease acquired (${lease.describe}); " +
            "server_id=${identity.serverId} claim=${claim.claimFile.fileName} " +
            "data=${dataRoot.path} resolved=${dataRoot.resolvedFrom}" +
            (claim.previous?.let { " ← 接管陈旧认领：$it" } ?: ""),
    )
    val server = buildOpenchatServer(config, db)
    println(
        "openchat server listening on :${config.listenPort} (base_url=${config.baseUrl}, data=${dataRoot.path}) " +
            "write-infrastructure ready (rate_limit=${config.rateLimitRequestsPerMinute}/min, " +
            "idempotency_ttl=${config.idempotencyResultTtlSeconds}s, " +
            "source_tag=${config.auditSourceTagEnabled}, " +
            "pagination(default=${config.paginationDefaultLimit}, max=${config.paginationMaxLimit}, " +
            "session=${config.paginationSessionDefaultLimit}" +
            "${if (config.paginationSessionLimitIsFallback) " ← CFG-42 未配置，回落 CFG-39" else ""}, " +
            "search=${config.paginationSearchDefaultLimit}" +
            "${if (config.paginationSearchLimitIsFallback) " ← CFG-44 未配置，回落 CFG-39" else ""}, " +
            "moment=${config.paginationMomentDefaultLimit}" +
            "${if (config.paginationMomentLimitIsFallback) " ← CFG-43 未配置，回落 CFG-39" else ""}), " +
            "recall_window=${config.recallWindowSeconds}s, " +
            "group(max_members=${config.groupMaxMembers}, max_per_account=${config.groupMaxPerAccount}), " +
            "agent(rest=conversations/messages/moments/webhooks/usage, auth=agent_credential-only), " +
            "deletion(cooldown=${config.accountDeletionCooldownSeconds}s, confirm_ttl=" +
            "${openchat.core.account.AccountDeletionService.DEFAULT_CONFIRMATION_TTL_SECONDS}s), " +
            "webhook(timeout=${config.webhookDeliveryTimeoutMs}ms, backoff_base=${config.retryAfterSeconds}s, " +
            "poll=${WEBHOOK_DISPATCH_POLL_SECONDS}s), " +
            "api_timeout=${config.apiRequestTimeoutMs}ms, " +
            "event_retention=${config.eventRetentionDays}d/${config.eventRetentionMaxPerAccount}, " +
            "privacy_retention=${config.logPrivacyRetentionDays}d, " +
            "ws(heartbeat=${config.wsHeartbeatSeconds}s, connections_per_account=${config.wsConnectionsPerAccount}, " +
            "pull_max=${config.eventPullMaxCount}), " +
            // 推送三态之一（T-P5-08）：未配置是合法降级，启动日志如实写明（不打印凭证）
            "push(${config.pushAdapter?.let { "adapter=$it, credential_env=${config.pushCredentialEnvName}" }
                ?: "not-configured ← OCH_PUSH_ADAPTER 为空，核心聊天照常、仅无系统通知"})",
    )
    server.start(wait = true)
}

/**
 * 装配未启动的嵌入式服务器（T-P2-10 抽取：main 与端到端验收共用同一装配，判据
 * 「mock-agent 不依赖 App 内部代码」的服务端一侧为真实 TCP / 真实投递循环）。
 *
 * [webhookTransport] 可注入（端到端验收以信任 mock-agent 自签证书的 TLS 客户端装配，
 * 真实 HTTPS POST 与握手全程发生；生产部署保持默认 JVM 信任库语义 D-A-058——证书信任
 * 走 javax.net.ssl.trustStore 标准机制，代码内不放宽 TLS 校验）；[webhookPollSeconds]
 * 为投递循环轮询间隔（验收可缩短）。
 */
fun buildOpenchatServer(
    config: OchRuntimeConfig,
    db: SqliteDatabase,
    webhookTransport: WebhookTransport = HttpWebhookTransport(config.webhookDeliveryTimeoutMs),
    webhookPollSeconds: Long = WEBHOOK_DISPATCH_POLL_SECONDS,
    /** 推送三态（T-P5-08）：未配置 / 已配置 / 失败均不影响核心消息同步（规格 1937 行）。 */
    pushDispatcher: PushNotificationDispatcher =
        PushNotificationDispatcher.fromEnvironment(config.pushAdapter, config.pushCredentialEnvName),
): io.ktor.server.engine.EmbeddedServer<*, *> {
    // 推送通知触发器（T-P5-08 / CFG-45 / CFG-46）：未配置 = 合法降级（核心聊天照常，
    // 仅无系统通知）；已配置 = 提交后尽力而为投递，失败隔离不阻塞消息入库（规格 1937 行）。
    // FR-STS-002 推送派生（T-P6-06）：离线 / 隐身账号不收系统通知；只影响通知渠道，
    // 不影响消息入库、事件投递与任何授权判定（D-A-110）。
    val presenceService = AccountPresenceService(db)
    // 凭证失效总线（H07）：凭证域发布、WebSocket 连接层订阅（T-P2-07）；Webhook 投递
    // 以选取时凭证状态校验承担同一判据（D-A-050），不重复订阅。
    // D-A-532：提前构造并复用至账号注销与治理封禁服务，保证吊销后即刻断链。
    val invalidationBus = CredentialInvalidationBus()
    val agentCredentials = AgentCredentialService(db, invalidationBus)
    // 账号自助注销（T-P6-07 / FR-STS-003 / FR-STS-004 / CFG-29 / H15）：冷却秒数申请时快照进
    // 注销记录，此后改配置只影响新申请（D-A-115）。
    val accountDeletions = openchat.core.account.AccountDeletionService(
        db = db,
        cooldownSeconds = config.accountDeletionCooldownSeconds,
        agentCredentials = agentCredentials,
    )
    // 设备推送令牌登记面（KI-011 / 规格 C26、637、1117、1937 行）：令牌是通知渠道的目标，
    // 不是业务主数据——登记 / 撤销不写业务事件、不改任何业务事实。
    val pushTokens = openchat.core.account.PushTokenService(db)
    val pushNotifier = MessagePushNotifier(
        dispatcher = pushDispatcher,
        pushable = presenceService::isPushable,
        // 通知目标解析（KI-011）：未配置推送时本钩子根本不会被调用（零查表，D-A-088(c)）；
        // 已配置时一条通知对接收账号的每个活跃令牌各投递一次。
        tokensFor = { accountId -> pushTokens.activeTargets(accountId).map { it.tokenId } },
        // 令牌失效自愈：适配器报不可重试失败 → 撤销该令牌（保留行可追溯），可重试失败不动。
        onTokenRejected = { tokenId, _ -> pushTokens.markRejected(tokenId) },
    )
    val startedAt = openchat.persistence.UtcClock.now()
    val startedNano = System.nanoTime()
    val frontendControl = FrontendControlStore(
        filePath = db.dataRoot.path.resolve("settings").resolve("frontend-control.json"),
        defaultSiteTitle = config.displayName,
    )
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
            registrationDailyQuota = config.registrationDailyQuota.toLong(),
            mediaMaxFileBytes = config.mediaMaxFileBytes,
            mediaMaxVoiceSeconds = config.mediaMaxVoiceSeconds,
            storageBytesPerAccount = config.storageBytesPerAccount,
            transcribeAdapter = config.transcribeAdapter,
            pushAdapter = config.pushAdapter,
            relayType = config.relayType,
            relayUrl = config.relayUrl,
        ),
        frontendControl::current,
    )

    // ---- 标准写操作基础设施（计划书 4.2 / T-P1-08）----
    // P2 起的写路由经 WriteRoutes.executeStandardWrite 接入本管线；
    // 此处装配即完成 CFG-31 / 34 / 41 的启动期校验（缺失或非法直接启动失败）。
    val rateLimiter = RateLimiter(config.rateLimitRequestsPerMinute)
    val deviceSessionService = DeviceSessionService(db)
    val authResolver = CallerAuthResolver(agentCredentials, deviceSessionService)
    // 资源保护事实总线（手册 2.10 / T-P5-03）：双管线与 WS 面共用一条总线，事件写入器
    // 订阅后把触发事实落为 error.resource_protection_triggered 不可变事件行（五类触发源
    // 全部接线：请求速率 / 媒体大小 / 存储 / WS 连接数 / 事件补拉，不静默丢弃）。
    val eventRetentionPolicy = EventRetentionPolicy(
        retentionDays = config.eventRetentionDays,
        maxPerAccount = config.eventRetentionMaxPerAccount,
    )
    val eventService = EventService(db, eventRetentionPolicy)
    val protectionBus = ResourceProtectionBus()
    protectionBus.subscribe(ResourceProtectionEventWriter(db, eventService))
    val writePipeline = WritePipeline(
        db = db,
        authResolver = authResolver,
        idempotency = WriteIdempotencyService(db),
        audit = ApiRequestAuditWriter(),
        rateLimiter = rateLimiter,
        protectionBus = protectionBus,
        idempotencyTtlSeconds = config.idempotencyResultTtlSeconds,
        retryAfterSeconds = config.retryAfterSeconds,
        sourceTagEnabled = config.auditSourceTagEnabled,
    )
    // Agent 专用写管线（T-P2-09）：与 App 管线共享幂等 / 审计 / 限流 / 序号口径（幂等
    // 作用域与审计模型同库同表，能力对等 R06），差异只在认证适配层——agentOnly 解析器
    // 不回退设备会话库，设备会话与 /api/agent/v1 入口类别不匹配返回 OCH-2001。
    val agentAuthResolver = CallerAuthResolver(agentCredentials, deviceSessionService, agentOnly = true)
    val agentPipeline = WritePipeline(
        db = db,
        authResolver = agentAuthResolver,
        idempotency = WriteIdempotencyService(db),
        audit = ApiRequestAuditWriter(),
        rateLimiter = rateLimiter,
        protectionBus = protectionBus,
        idempotencyTtlSeconds = config.idempotencyResultTtlSeconds,
        retryAfterSeconds = config.retryAfterSeconds,
        sourceTagEnabled = config.auditSourceTagEnabled,
    )

    // ---- 会话与消息领域服务（T-P2-01 / T-P2-02 / FR-MSG-019）----
    val conversations = ConversationService(db)
    val messages = MessageService(db)
    val readPositions = ReadPositionService(db)
    // 语音转写任务服务（T-P3-04 / FR-AUD-004—006 / 规格 13.3）：适配器由 CFG-13 解析
    // （空 = 不启用转写，合法降级；未登记标识已在 OchRuntimeConfig 启动校验拒绝），
    // 后台轮次独立推进，转写失败不阻断上传送达、不破坏原媒体（FR-AUD-005）。
    val transcription = TranscriptionService(
        db = db,
        mediaDir = db.dataRoot.mediaDir,
        adapter = config.transcribeAdapter?.let { TranscriptionRegistry.require(it) },
    )
    // 媒体领域服务（T-P3-01 / FR-MED-001 / 004 / 005）：原文件区锚定数据根 media/ 目录
    // （10.16.3 media/originals，CFG-09 派生只读），上限取 CFG-11 / 12 / 32。
    val media = MediaService(
        db = db,
        mediaDir = db.dataRoot.mediaDir,
        limits = MediaServiceLimits(
            maxFileBytes = config.mediaMaxFileBytes,
            maxVoiceSeconds = config.mediaMaxVoiceSeconds,
            storageBytesPerAccount = config.storageBytesPerAccount,
        ),
        transcription = transcription,
    )
    // 空间动态领域服务（T-P4-01 / FR-MOM-001—016）：上限取 CFG-36 / 37 启动期注入；
    // 媒体引用守卫经 MediaService（仅作者自有 available 图片，D-A-073）。
    val moments = MomentService(
        db = db,
        limits = MomentServiceLimits(
            maxChars = config.momentMaxChars,
            maxImages = config.momentMaxImages,
        ),
        media = media,
    )
    // 动态受众派生授权回接（T-P4-03 / H18）：媒体读取派生面追加动态可见性实时判定——
    // 受众成员经媒体路由读取动态图片内容，受众修改 / 关系解除 / 动态删除立即失效。
    media.attachMomentVisibility { viewerAccountId, mediaId ->
        moments.canViewMedia(viewerAccountId, mediaId)
    }
    // 动态互动领域服务（T-P4-01 / FR-MOM-010 / 011 / 015）：互动入口可见性守卫经
    // MomentService.requireViewable 收敛单点（T-P4-03），事件接收面取当前可见全集。
    val momentInteractions = MomentInteractionService(db, moments)

    // 群与群成员领域服务（T-P6-01 / T-P6-02 / FR-GRP-001—003）：成员上限取 CFG-23、每账号
    // 群数上限取 CFG-24（KI-018 接线，D-A-228；此前写死 19.2 基线常量导致运维配置静默无效）；
    // 超限由领域层 OCH-1007 明确拒绝，不静默截断（FR-GRP-002）。
    val groupLimits = groupLimitsOf(config)
    val groups = GroupService(db, groupLimits)
    val groupMembers = GroupMemberService(db, groupLimits)
    // 注册与关系（T-P6-11 / FG-02 / FG-03 / FG-07 / AC-19 / AC-34）：
    // 注册双通道共用 RegistrationService 的同一账号创建路径（H04），Agent 自助注册受
    // CFG-25—28 四道风控闸约束；关系域复用既有 RelationService / RelationRequestService。
    val registrationInviteService = openchat.registration.RegistrationInviteService(db)
    val registrationService = openchat.registration.RegistrationService(
        db = db,
        policy = openchat.registration.RegistrationPolicy(
            selfRegistrationEnabled = config.selfRegistrationEnabled,
            verificationMethod = config.registrationMethod?.let {
                openchat.registration.VerificationMethod.fromWire(it)
            },
            dailyQuotaPerSource = config.registrationDailyQuota,
            rateLimitRequests = config.rateLimitRequests,
            rateLimitWindowSeconds = config.rateLimitWindowSeconds,
            retryAfterSeconds = config.retryAfterSeconds,
        ),
        inviteService = registrationInviteService,
    )
    val authRouteLimits = AuthRouteLimits(
        sessionTtlSeconds = config.sessionExpiresSeconds,
        credentialTtlSeconds = config.sessionExpiresSeconds,
        credentialMaxPerAccount = config.credentialMaxPerAccount,
    )
    val relationService = openchat.core.relation.RelationService(db)
    val relationRequests = openchat.core.relation.RelationRequestService(db)
    val accountProfileService = openchat.core.account.AccountProfileService(db)
    val accountService = openchat.core.account.AccountService(db)
    // 游标签名密钥：服务器身份私钥文件字节（CFG-04 启动时已保证存在），只驻进程内存，
    // 不落数据目录、不进配置（不发明新变量）
    val identityPem = java.nio.file.Files.readString(Path.of(config.identityKeyPath))
    val cursorCodec = OpaqueCursorCodec(identityPem.toByteArray())
    // 治理域（T-P6-09 / FR-GOV-001—005 / H17 / AC-13 / AC-37）：举报、处置、封禁与屏蔽。
    // 管理员鉴权唯一入口 = CFG-05 登记账号名 + 其既有口令（H08 管理员身份与账号凭证完全分离）；
    // 未配置 CFG-05 时管理面不可用（不自动建号、不设默认值）。令牌无状态 HMAC，密钥取服务器
    // 身份私钥字节（与游标签名同源，零新增配置变量 / 零新增表）。
    val governanceAccess = GroupAccessGuard(db)
    val reportService = openchat.governance.ReportService(db, moments, governanceAccess)
    val moderationService = openchat.governance.ModerationService(
        db = db,
        agents = agentCredentials,
        sessions = deviceSessionService,
    )
    val blockService = openchat.governance.BlockService(db)
    val adminAuthService = openchat.governance.AdminAuthService(
        db = db,
        adminAccountName = config.adminInitialAccount.orEmpty(),
        hmacKey = identityPem.toByteArray(),
    )
    println(
        "governance: admin account = " +
            (config.adminInitialAccount ?: "<未配置 OCH_ADMIN_INITIAL_ACCOUNT，管理面不可用>") +
            " , admin token ttl = ${adminAuthService.tokenTtlSeconds}s（管理面鉴权与账号凭证分离，H08）",
    )

    // ---- Webhook 投递（T-P2-06 / 附录 E 状态机 / 手册 FG-15）----
    // 签名密钥 = 服务器身份私钥（CFG-04，D-A-047）；退避基数 = CFG-35（附录 I 明文把
    // Webhook 重试与死信策略列入其生效与影响）；HTTP 调用在写临界区之外逐行推进（D-A-049）。
    val webhookDelivery = WebhookDeliveryService(
        db = db,
        transport = webhookTransport,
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
        WEBHOOK_DISPATCH_INITIAL_DELAY_SECONDS.coerceAtMost(webhookPollSeconds),
        webhookPollSeconds,
        java.util.concurrent.TimeUnit.SECONDS,
    )

    // 语音转写推进循环（T-P3-04 / 附录 E 状态机）：轮次节奏与 Webhook 投递一致（复用
    // webhookPollSeconds，只作调度间隔，不新增配置变量）；未配置 CFG-13 时 dispatchDue
    // 恒空转，逐轮异常隔离不终止循环。
    val transcriptionScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "transcription-dispatch").apply { isDaemon = true }
    }
    transcriptionScheduler.scheduleWithFixedDelay(
        {
            try {
                val dispatched = transcription.dispatchDue(openchat.persistence.UtcClock.now())
                if (dispatched > 0) {
                    println("transcription dispatch round processed=$dispatched")
                }
            } catch (exc: Throwable) {
                // 逐轮隔离：一轮失败不终止转写循环（FR-AUD-005 原媒体零依赖）
                println("transcription dispatch round failed: ${exc.javaClass.simpleName}: ${exc.message ?: "无消息"}")
            }
        },
        WEBHOOK_DISPATCH_INITIAL_DELAY_SECONDS.coerceAtMost(webhookPollSeconds),
        webhookPollSeconds,
        java.util.concurrent.TimeUnit.SECONDS,
    )

    // 注销冷却到期推进循环（T-P6-07 / FR-STS-004 / D-A-113 双通道之一）：无人访问的账号也一定在
    // 到期后完成注销。轮次节奏复用 webhookPollSeconds（只作调度间隔，不新增配置变量）；
    // 逐账号独立事务，单账号失败不影响其他账号（同 Webhook 逐轮隔离口径）。
    val deletionScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "deletion-completion").apply { isDaemon = true }
    }
    deletionScheduler.scheduleWithFixedDelay(
        {
            try {
                val completed = accountDeletions.completeDue(openchat.persistence.UtcClock.now())
                if (completed > 0) {
                    println("deletion completion round completed=$completed")
                }
            } catch (exc: Throwable) {
                // 逐轮隔离：一轮失败不终止注销推进循环（不得留下半注销，事务已整体回滚）
                println("deletion completion round failed: ${exc.javaClass.simpleName}: ${exc.message ?: "无消息"}")
            }
        },
        WEBHOOK_DISPATCH_INITIAL_DELAY_SECONDS.coerceAtMost(webhookPollSeconds),
        webhookPollSeconds,
        java.util.concurrent.TimeUnit.SECONDS,
    )

    // ---- WebSocket 实时事件通道（T-P2-07 / FG-16 / CHG-006）----
    // 心跳 CFG-16（RFC 6455 ping/pong，超时 = 2 倍心跳）；连接数 CFG-33 在连接登记时检查
    // （超限 OCH-5003 不踢已有连接）；补拉上限 CFG-19（OCH-5005）；吊销 / 停用 / 轮换立即
    // 断开（H07，失效总线 → 连接登记表）。签名与 Webhook 同一密钥同一口径（D-A-047）。
    // KI-003 / D-A-190：连接状态迁移写入已登记事件 agent.recovered / agent.offline
    // 隐私审计日志保留期清理循环（CFG-57 OCH_LOG_PRIVACY_RETENTION_DAYS / KI-018 / D-A-550）：
    // 启动期先清理一次过期审计行，再每小时定时推进，随 ApplicationStopped 优雅释放。
    val privacyRetentionCleaner = ApiRequestRetentionCleaner(db, config.logPrivacyRetentionDays)
    runCatching { privacyRetentionCleaner.purgeExpired(openchat.persistence.UtcClock.now()) }
    val privacyRetentionScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "privacy-retention-cleaner").apply { isDaemon = true }
    }
    privacyRetentionScheduler.scheduleWithFixedDelay(
        {
            try {
                val purged = privacyRetentionCleaner.purgeExpired(openchat.persistence.UtcClock.now())
                if (purged > 0) {
                    println("privacy retention round purged=$purged (days=${config.logPrivacyRetentionDays})")
                }
            } catch (exc: Throwable) {
                println("privacy retention round failed: ${exc.javaClass.simpleName}: ${exc.message ?: "无消息"}")
            }
        },
        3600L,
        3600L,
        java.util.concurrent.TimeUnit.SECONDS,
    )

    val wsRegistry = WsConnectionRegistry(
        config.wsConnectionsPerAccount,
        invalidationBus,
        openchat.core.event.AgentPresenceEventWriter(db),
    )
    val wsPull = AgentEventPullService(eventService, config.eventPullMaxCount)
    val wsSigner = WebhookSignature.signerFor(IdentityCert.loadKeyPair(identityPem).private)

    val timeoutSeconds = ((config.apiRequestTimeoutMs + 999L) / 1000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    val server = embeddedServer(Netty, configure = {
        connector { port = config.listenPort }
        requestReadTimeoutSeconds = timeoutSeconds
        responseWriteTimeoutSeconds = timeoutSeconds
    }) {
        // D-A-527: release background schedulers and bus subscription when the server stops.
        monitor.subscribe(ApplicationStopped) {
            runCatching { webhookScheduler.shutdownNow() }
            runCatching { transcriptionScheduler.shutdownNow() }
            runCatching { deletionScheduler.shutdownNow() }
            runCatching { privacyRetentionScheduler.shutdownNow() }
            runCatching { wsRegistry.close() }
        }
        installOpenchatCors()
        installApiRequestTimeout(config.apiRequestTimeoutMs)
        install(WebSockets) {
            pingPeriod = config.wsHeartbeatSeconds.seconds
            timeout = (config.wsHeartbeatSeconds * 2).seconds
        }
        routing {
            consoleAssets()
            serverV1(metadataService)
            agentWebSocketRoutes(
                agentCredentials = agentCredentials,
                registry = wsRegistry,
                pullService = wsPull,
                events = eventService,
                signer = wsSigner,
                retryAfterSeconds = config.retryAfterSeconds,
                protectionBus = protectionBus,
            )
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
                pushNotifier = pushNotifier,
            )
            mediaAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                media = media,
                limits = media.limits,
                sourceTagEnabled = config.auditSourceTagEnabled,
                transcription = transcription,
            )
            // 空间动态 App 面（T-P4-02 / FG-13）：发布 / 受众 / 详情 / 动态流 / 个人空间 /
            // 删除 / 草稿九条路由，标准读 / 写管线与游标签名密钥复用同一装配。
            momentAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                moments = moments,
                media = media,
                cursorCodec = cursorCodec,
                feedDefaultLimit = config.paginationMomentDefaultLimit,
                maxLimit = config.paginationMaxLimit,
                sourceTagEnabled = config.auditSourceTagEnabled,
            )
            // 动态互动 App 面（T-P4-04 / FG-14）：点赞 / 取消点赞 / 评论 / 删除自己评论
            // 四条写路由，互动可见性继承原动态受众，标准写管线复用同一装配。
            momentInteractionAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                interactions = momentInteractions,
                sourceTagEnabled = config.auditSourceTagEnabled,
            )
            // 空间动态 Agent 面（T-P4-05 / FG-13）：与 App 面共用同一实现（R06 / 手册 2.12），
            // 仅 Agent 凭证（agentOnly 解析器 + agentOnly 管线，D-A-056 先例）；作者归属
            // 取凭证绑定账号（AC-09），source 标注同 CFG-34 门控口径。
            momentAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                moments = moments,
                media = media,
                cursorCodec = cursorCodec,
                feedDefaultLimit = config.paginationMomentDefaultLimit,
                maxLimit = config.paginationMaxLimit,
                sourceTagEnabled = config.auditSourceTagEnabled,
            )
            // 动态互动 Agent 面（T-P4-05 / FG-14）：与 App 面共用同一实现（R06 / 手册 2.12），
            // 接收方无论由真人还是 Agent 驱动均可点赞 / 评论（FR-MOM-011 能力对等）。
            momentInteractionAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                interactions = momentInteractions,
                sourceTagEnabled = config.auditSourceTagEnabled,
            )
            // Agent REST 面（T-P2-09）：会话 / 消息与 App 共用同一实现（conversationMessageV1），
            // Webhook 订阅 / 投递 / 补投与用量审计查询为 Agent 专有面；全部仅 Agent 凭证。
            agentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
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
                pushNotifier = pushNotifier,
            )
            mediaAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                media = media,
                limits = media.limits,
                sourceTagEnabled = config.auditSourceTagEnabled,
                transcription = transcription,
            )
            agentWebhookV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                subscriptions = AgentSubscriptionService(db),
                deliveries = webhookDelivery,
                events = eventService,
                cursorCodec = cursorCodec,
                maxLimit = config.paginationMaxLimit,
            )
            agentUsageV1(
                authResolver = agentAuthResolver,
                auditReader = ApiRequestAuditReader(db),
                cursorCodec = cursorCodec,
                maxLimit = config.paginationMaxLimit,
            )
            // 群会话与成员资格双面接口（T-P6-02 / FG-10 / CT-10 / CT-21）：App 面与 Agent 面
            // 共用同一实现（groupV1），仅路径前缀与认证适配层不同（R06 / 手册 2.12 能力对等）。
            groupAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                groups = groups,
                members = groupMembers,
                cursorCodec = cursorCodec,
                readDefaultLimit = config.paginationDefaultLimit,
                maxLimit = config.paginationMaxLimit,
            )
            groupAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                groups = groups,
                members = groupMembers,
                cursorCodec = cursorCodec,
                readDefaultLimit = config.paginationDefaultLimit,
                maxLimit = config.paginationMaxLimit,
            )
            // 账号在线状态双面接口（T-P6-06 / FG-05 / CT-05 / CT-21 / FR-STS-001 / 002）：
            // App 面与 Agent 面共用同一实现（accountStatusV1），只读写调用者自身状态，
            // 路径不带 account_id（SEC-012）；状态变更发射既有登记的 account.status_changed。
            accountStatusAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                presence = presenceService,
            )
            accountStatusAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                presence = presenceService,
            )
            // 资料读写双面接口（KI-007 / FG-04 / CT-04 / CT-21）：App 面与 Agent 面共用同一实现
            // （accountProfileV1），路径为 accounts/me/profile 不带 account_id——只能读写自身资料
            // （SEC-012 / SEC-015）；写面发射既有登记的 account.profile_updated（接收面 = 账号自身）。
            accountProfileAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                profiles = accountProfileService,
                media = media,
            )
            accountProfileAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                profiles = accountProfileService,
                media = media,
            )
            // 设备推送令牌登记双面接口（KI-011 / FG-04 / CT-04 / CT-21）：App 面与 Agent 面
            // 共用同一实现（pushTokenV1），路径 accounts/me/push_tokens 不带 account_id——
            // 只能操作自身令牌（SEC-012 / SEC-015）；令牌本体只写不读（SEC-010 / SEC-018）。
            pushTokenAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                tokens = pushTokens,
            )
            pushTokenAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                tokens = pushTokens,
            )
            // CHG-031（D-A-552）：账号本人经 App 设备会话管理名下 Agent 凭证（仅 session 可达）
            agentCredentialAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                credentials = agentCredentials,
                maxPerAccount = config.credentialMaxPerAccount,
            )
            // 账号自助注销双面接口（T-P6-07 / FR-STS-003 / FR-STS-004 / H15 / CT-21）：
            // 4 条能力 × App / Agent 同一实现（accountDeletionV1），路径不带 account_id（SEC-012）。
            accountDeletionAppV1(
                db = db,
                deletions = accountDeletions,
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
            )
            accountDeletionAgentV1(
                db = db,
                deletions = accountDeletions,
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
            )
            // 治理接口（T-P6-09 / FG-17 / FG-14 / CT-17 / CT-14 / H17 / AC-13 / AC-37）：
            // 举报与屏蔽 App / Agent 双面同一实现（governanceV1，R06 / 手册 2.12），
            // 四种主体组合与群内互动双向适用（FR-GOV-001）；管理面独立鉴权（H08）。
            governanceAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                reports = reportService,
                moderation = moderationService,
                blocks = blockService,
                cursorCodec = cursorCodec,
                readDefaultLimit = config.paginationDefaultLimit,
                maxLimit = config.paginationMaxLimit,
            )
            governanceAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                reports = reportService,
                moderation = moderationService,
                blocks = blockService,
                cursorCodec = cursorCodec,
                readDefaultLimit = config.paginationDefaultLimit,
                maxLimit = config.paginationMaxLimit,
            )
            governanceAdminV1(
                db = db,
                adminAuth = adminAuthService,
                reports = reportService,
                moderation = moderationService,
                cursorCodec = cursorCodec,
                readDefaultLimit = config.paginationDefaultLimit,
                maxLimit = config.paginationMaxLimit,
            )
            adminControlV1(
                db = db,
                adminAuth = adminAuthService,
                metadataService = metadataService,
                frontendControl = frontendControl,
                deviceSessions = deviceSessionService,
                agentCredentials = agentCredentials,
                registrationInvites = registrationInviteService,
                runtimeLimits = adminRuntimeLimitsOf(config),
                logLevel = config.logLevel.name.lowercase(),
                startedAt = startedAt,
                startedNano = startedNano,
                cursorCodec = cursorCodec,
                readDefaultLimit = config.paginationDefaultLimit,
                maxLimit = config.paginationMaxLimit,
            )
            // 注册 / 登录 / 关系（T-P6-11 / FG-02 / FG-03 / FG-07 / AC-19 / AC-34）：
            // 注册两条通道共用同一账号创建领域服务（H04），响应视图同形（AC-19 等价判据）；
            // 关系三条 App 面与 Agent 面同一实现（relationV1，R06 / 手册 2.12 / CT-21）。
            authAppV1(
                db = db,
                registration = registrationService,
                limits = authRouteLimits,
                passwordHashParams = config.passwordHashParams,
            )
            authAgentV1(
                db = db,
                registration = registrationService,
                limits = authRouteLimits,
                passwordHashParams = config.passwordHashParams,
            )
            relationAppV1(
                pipeline = writePipeline,
                rateLimiter = rateLimiter,
                authResolver = authResolver,
                relations = relationService,
                requests = relationRequests,
                accounts = accountService,
                profiles = accountProfileService,
            )
            relationAgentV1(
                pipeline = agentPipeline,
                rateLimiter = rateLimiter,
                authResolver = agentAuthResolver,
                relations = relationService,
                requests = relationRequests,
                accounts = accountService,
                profiles = accountProfileService,
            )
        }
    }
    return server
}

/**
 * 群容量上限的装配口径（CFG-23 / CFG-24，KI-018 接线 / D-A-228）。
 *
 * 单独抽成函数是为了让「配置 → 领域限制」这一步可被机械断言：此前装配层直接取
 * `GroupLimits.BASELINE_*` 常量，运维按附录 I 调整 `OCH_GROUP_MAX_MEMBERS` /
 * `OCH_GROUP_MAX_PER_ACCOUNT` 既不生效也不报错（KI-018）；常量已删除，唯一来源是配置。
 */
internal fun groupLimitsOf(config: OchRuntimeConfig): GroupLimits =
    GroupLimits(
        maxMembersPerGroup = config.groupMaxMembers,
        maxGroupsPerAccount = config.groupMaxPerAccount,
    )

internal fun adminRuntimeLimitsOf(config: OchRuntimeConfig): AdminRuntimeLimits =
    AdminRuntimeLimits(
        listenPort = config.listenPort.toLong(),
        rateLimitRequestsPerMinute = config.rateLimitRequestsPerMinute.toLong(),
        paginationDefaultLimit = config.paginationDefaultLimit.toLong(),
        paginationMaxLimit = config.paginationMaxLimit.toLong(),
        recallWindowSeconds = config.recallWindowSeconds,
        groupMaxMembers = config.groupMaxMembers.toLong(),
        groupMaxPerAccount = config.groupMaxPerAccount.toLong(),
        momentMaxChars = config.momentMaxChars.toLong(),
        momentMaxImages = config.momentMaxImages.toLong(),
        sessionExpiresSeconds = config.sessionExpiresSeconds,
        credentialMaxPerAccount = config.credentialMaxPerAccount.toLong(),
        accountDeletionCooldownSeconds = config.accountDeletionCooldownSeconds,
        wsHeartbeatSeconds = config.wsHeartbeatSeconds,
        wsConnectionsPerAccount = config.wsConnectionsPerAccount.toLong(),
        eventPullMaxCount = config.eventPullMaxCount.toLong(),
        webhookDeliveryTimeoutMs = config.webhookDeliveryTimeoutMs,
        auditSourceTagEnabled = config.auditSourceTagEnabled,
    )

/**
 * 把 CFG-56 `OCH_LOG_LEVEL` 应用到 logback 根 logger（KI-018 接线 / D-A-228）。
 *
 * 口径：
 * - 只设根级别，不覆盖任何 logger 的显式配置，也不改日志格式与脱密规则
 *   （「任何级别都不得打印凭证 / 密钥 / 消息正文」由 CK-13 与脱密门禁承担）；
 * - logback 未在 classpath 时（理论上不会，`server:jvm` 已依赖 logback-classic）
 *   直接返回，不影响启动——日志级别不是业务功能的前置条件。
 */
internal fun applyLogLevel(level: openchat.core.obs.OpenchatLogLevel) {
    val context = org.slf4j.LoggerFactory.getILoggerFactory() as? ch.qos.logback.classic.LoggerContext
        ?: return
    context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).level =
        ch.qos.logback.classic.Level.valueOf(level.name.uppercase())
}
