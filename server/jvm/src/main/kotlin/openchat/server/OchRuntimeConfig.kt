package openchat.server

import java.net.URI
import java.util.Base64

/**
 * 运行时配置装配（附录 I / T-P1-07）：从部署环境显式读取，缺失或非法即启动失败并点名变量，
 * 代码不设兜底值（规格 I.3：缺失启动失败）。本任务只装配元信息与身份引导所需变量；
 * 其余变量（认证、媒体、事件等）由各自接口任务在接入时装配。
 *
 * 口径：
 * - CFG-64 数据根目录不属于「缺失即失败」：由 `loadServerRuntime()` 先按规格 10.16.2 的
 *   平台默认路径解析，再把绝对路径以 `OCH_DATA_DIR` 注入本装配（D-A-389）；
 * - 必填：CFG-01 基础地址、CFG-04 身份私钥路径、CFG-11 / 12 / 32 媒体与存储、
 *   CFG-25 / 27 注册开关与配额、CFG-28 速率（「次数/窗秒」一并写明）、CFG-35 建议退避、CFG-53 声明开关、
 *   CFG-31 请求速率上限（T-P1-08 资源保护骨架）、CFG-34 来源标注开关（T-P1-08 审计）、
 *   CFG-41 幂等结果保留期（T-P1-08 幂等框架）、CFG-39 / 40 分页默认与上限（T-P2-02，
 *   CFG-40 必须 >= CFG-39）、CFG-38 消息撤回窗口（T-P2-03，缺失或非正整数启动失败）、
 *   CFG-14 Webhook 单次投递超时（T-P2-06，缺失或非正整数启动失败）、
 *   CFG-16 WebSocket 心跳间隔 / CFG-19 事件补拉上限 / CFG-33 单账号 WS 连接数上限
 *   （T-P2-07，缺失或非正整数启动失败）；
 * - KI-018 接线（D-A-228）：CFG-23 群成员上限 / CFG-24 每账号群数上限（缺失或非正整数启动失败，
 *   取代此前的 `GroupLimits.BASELINE_*` 常量写死）、CFG-56 日志级别（缺失或未登记级别启动失败）；
 * - CFG-26 仅在 CFG-25 开启时必填（缺失即启动失败，禁止降级为无需验证）；
 * - CFG-42 / CFG-44 可空为合法降级：未配置时回落 CFG-39 并在启动日志记一条（规格 I.4 / I.10 明文登记）；
 * - CFG-02 缺省回退 base_url 主机名（规格 I.4 明文登记的回退来源）；
 * - CFG-13 / 45 / 47 / 48 可空为合法降级（适配器 / 中继未配置）；CFG-47 与 CFG-48 必须成对；
 *   CFG-45 已启用则 CFG-46 必填且所指环境变量必须存在（T-P5-08，凭证值不进配置 / 日志）；
 * - HTTP 监听端口取 CFG-01 URL 的端口成分（http 默认 80 / https 默认 443），不发明新配置变量（D-A-022）。
 */
data class OchRuntimeConfig(
    val dataDir: String,
    val baseUrl: String,
    val listenPort: Int,
    val displayName: String,
    val identityKeyPath: String,
    val mediaMaxFileBytes: Long,
    val mediaMaxVoiceSeconds: Long,
    val storageBytesPerAccount: Long,
    /** CFG-36 单条动态最大字数（Unicode 字符计数，19.2 冻结值 2,000）；超出 OCH-1007 不静默截断。 */
    val momentMaxChars: Int,
    /** CFG-37 单条动态最大图片数（19.2 冻结值 9）；超出 OCH-1007，禁止只取前 N 张还返回成功。 */
    val momentMaxImages: Int,
    val selfRegistrationEnabled: Boolean,
    val registrationMethod: String?,
    /** CFG-27 `OCH_REG_DAILY_QUOTA_PER_SOURCE` 每来源每日配额（次）；D-A-391 改为 Int 并在超界时点名。 */
    val registrationDailyQuota: Int,
    val rateLimitRequests: Int,
    val rateLimitWindowSeconds: Long,
    val retryAfterSeconds: Long,
    val rateLimitRequestsPerMinute: Int,
    val auditSourceTagEnabled: Boolean,
    val idempotencyResultTtlSeconds: Long,
    val paginationDefaultLimit: Int,
    val paginationMaxLimit: Int,
    val paginationSessionDefaultLimit: Int,
    /** CFG-42 未配置、按规格 I.4 回落 CFG-39 时为 true（启动日志须记一条）。 */
    val paginationSessionLimitIsFallback: Boolean,
    val paginationSearchDefaultLimit: Int,
    /** CFG-44 未配置、按规格 I.10 回落 CFG-39 时为 true（启动日志须记一条）。 */
    val paginationSearchLimitIsFallback: Boolean,
    val paginationMomentDefaultLimit: Int,
    /** CFG-43 未配置、按规格 I.4 回落 CFG-39 时为 true（启动日志须记一条）。 */
    val paginationMomentLimitIsFallback: Boolean,
    /** CFG-38 消息撤回窗口（秒，19.2 冻结值 120）；撤回判定只经本值 + 服务端时间（R28）。 */
    val recallWindowSeconds: Long,
    /** CFG-14 Webhook 单次投递超时（毫秒）；传输层整体超时，禁止不限时等待（规格 I.6）。 */
    val webhookDeliveryTimeoutMs: Long,
    /** CFG-15 `OCH_API_REQUEST_TIMEOUT_MS` 业务接口超时（毫秒）；REST 服务端处理上限（KI-018 / D-A-550）。 */
    val apiRequestTimeoutMs: Long,
    /** CFG-16 WebSocket 心跳间隔（秒）；RFC 6455 ping/pong 节奏，禁止零值（规格 I.6）。 */
    val wsHeartbeatSeconds: Long,
    /** CFG-17 `OCH_EVENT_RETENTION_DAYS` 离线事件保留天数（天，先到者生效，KI-018 / D-A-550）。 */
    val eventRetentionDays: Int,
    /** CFG-18 `OCH_EVENT_RETENTION_MAX_PER_ACCOUNT` 每账号离线事件最大保留条数（KI-018 / D-A-550）。 */
    val eventRetentionMaxPerAccount: Int,
    /** CFG-29 账号注销冷却时长（秒，19.2 冻结值 86400）；申请时快照，禁止 0 跳过冷却。 */
    val accountDeletionCooldownSeconds: Long,
    /** CFG-19 单次事件补拉上限（条，19.2 冻结值 200）；显式超限 OCH-5005 不静默截断。 */
    val eventPullMaxCount: Int,
    /** CFG-33 单账号 WebSocket 连接数上限（条）；超限拒绝新连接 OCH-5003，不踢已有连接。 */
    val wsConnectionsPerAccount: Int,
    val federationNoticeEnabled: Boolean,
    val transcribeAdapter: String?,
    /** CFG-45 推送适配器标识；null = 未配置（合法降级：核心聊天照常，仅无系统通知）。 */
    val pushAdapter: String?,
    /** CFG-46 推送凭证的**环境变量名**（只存名字，凭证值不进配置 / 备份 / 日志，SEC-018）。 */
    val pushCredentialEnvName: String?,
    val relayType: String?,
    val relayUrl: String?,
    /**
     * CFG-05 管理员初始账号名（`OCH_ADMIN_INITIAL_ACCOUNT`）。只放账号名不放口令（口令在首次
     * 启动交互式设置）；管理面鉴权以「该账号名 + 其既有口令」为唯一入口（T-P6-09 / H08）。
     * 未配置时管理面**整体不可用**（管理面返回 401 同形），不自动创建账号、不设默认值。
     */
    val adminInitialAccount: String?,
    /** CFG-06 强密码哈希参数（算法 + 强度三元组）；低于算法最低要求即启动失败，禁止静默降级。 */
    val passwordHashParams: openchat.core.auth.PasswordHashParams,
    /** CFG-07 `OCH_SESSION_EXPIRES_SECONDS` 设备会话有效期（秒）；禁止永不过期兜底。 */
    val sessionExpiresSeconds: Long,
    /** CFG-30 `OCH_CREDENTIAL_MAX_PER_ACCOUNT` 每账号 Agent 凭证数量上限（份）。 */
    val credentialMaxPerAccount: Int,
    /**
     * CFG-23 `OCH_GROUP_MAX_MEMBERS` 单个群成员人数上限（人，19.2 冻结值 100）。
     * KI-018 接线：此前群上限写死常量 `GroupLimits.BASELINE_MAX_MEMBERS_PER_GROUP`，
     * 运维按附录 I 调高 / 调低都不生效且无提示；现由装配层读取并注入领域服务。
     */
    val groupMaxMembers: Int,
    /** CFG-24 `OCH_GROUP_MAX_PER_ACCOUNT` 每账号可创建群数上限（个，19.2 冻结值 50）。KI-018 同上。 */
    val groupMaxPerAccount: Int,
    /**
     * CFG-56 `OCH_LOG_LEVEL` 运行日志级别（已登记枚举，规格 2023 行）。
     * 未登记取值即启动失败并列出可用值，**禁止用「全量调试」兜底**。
     */
    val logLevel: openchat.core.obs.OpenchatLogLevel,
    /** CFG-57 `OCH_LOG_PRIVACY_RETENTION_DAYS` 脱密审计日志保留天数（正整数，KI-018 / D-A-550）。 */
    val logPrivacyRetentionDays: Int,
) {
    companion object {

        private val BOOL_TRUE = setOf("true", "1", "yes", "on")
        private val BOOL_FALSE = setOf("false", "0", "no", "off")

        /** 从环境映射装配（[env] 取值函数便于测试注入）。任何缺失 / 非法聚合后一次性点名。 */
        fun fromEnv(env: (String) -> String?): OchRuntimeConfig {
            val problems = mutableListOf<String>()

            fun required(name: String): String {
                val value = env(name)?.trim()
                if (value.isNullOrEmpty()) problems.add("$name 缺失（部署配置必须显式提供，规格 I.3）")
                return value ?: ""
            }

            fun requirePositive(name: String, raw: String, fallback: Long = -1): Long {
                if (raw.isEmpty()) return fallback
                val value = raw.toLongOrNull()
                if (value == null || value <= 0) problems.add("$name 必须为正整数: $raw")
                return value ?: fallback
            }

            /**
             * 解析「必须为正整数且必须落在 Int 可表示范围」的配置（D-A-390）。
             * 此前调用点先 `requirePositive` 再 `.toInt()`：超过 `Int.MAX_VALUE` 的值会被静默截断
             * （如 4294967297 → 1、2147483648 → `Int.MIN_VALUE`），启动不报错但实际生效值与
             * 运维配置不一致。这里显式拒绝并点名变量，禁止静默改写。
             */
            fun requirePositiveInt(name: String, raw: String, fallback: Int = -1): Int {
                if (raw.isEmpty()) return fallback
                val value = raw.toLongOrNull()
                if (value == null || value <= 0) {
                    problems.add("$name 必须为正整数: $raw")
                    return fallback
                }
                if (value > Int.MAX_VALUE) {
                    problems.add("$name 超出可表示范围（最大 ${Int.MAX_VALUE}）: $raw")
                    return fallback
                }
                return value.toInt()
            }

            fun requireBool(name: String, raw: String): Boolean {
                if (raw.isEmpty()) return false
                val lower = raw.lowercase()
                if (lower in BOOL_TRUE) return true
                if (lower in BOOL_FALSE) return false
                problems.add("$name 必须是布尔（true/false）: $raw")
                return false
            }

            val dataDir = required("OCH_DATA_DIR")
            val baseUrlRaw = required("OCH_SERVER_BASE_URL")
            val identityKeyPath = required("OCH_SERVER_IDENTITY_KEY_PATH")
            val mediaMaxFileBytes = requirePositive("OCH_MEDIA_MAX_FILE_BYTES", required("OCH_MEDIA_MAX_FILE_BYTES"))
            val mediaMaxVoiceSeconds = requirePositive("OCH_MEDIA_MAX_VOICE_SECONDS", required("OCH_MEDIA_MAX_VOICE_SECONDS"))
            val storageBytesPerAccount = requirePositive(
                "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT", required("OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT"))
            val momentMaxChars = requirePositiveInt(
                "OCH_CONTENT_MAX_MOMENT_CHARS", required("OCH_CONTENT_MAX_MOMENT_CHARS"))
            val momentMaxImages = requirePositiveInt(
                "OCH_CONTENT_MAX_MOMENT_IMAGES", required("OCH_CONTENT_MAX_MOMENT_IMAGES"))
            val selfRegistrationRaw = required("OCH_REG_SELF_ENABLED")
            val selfRegistrationEnabled = requireBool("OCH_REG_SELF_ENABLED", selfRegistrationRaw)
            val registrationDailyQuota = requirePositiveInt(
                "OCH_REG_DAILY_QUOTA_PER_SOURCE", required("OCH_REG_DAILY_QUOTA_PER_SOURCE"))
            val rateRaw = required("OCH_REG_RATE_LIMIT_PER_SOURCE")
            val retryAfterSeconds = requirePositive("OCH_LIMIT_RETRY_AFTER_SECONDS", required("OCH_LIMIT_RETRY_AFTER_SECONDS"))
            val rateLimitRequestsPerMinute = requirePositiveInt(
                "OCH_LIMIT_REQUESTS_PER_MINUTE", required("OCH_LIMIT_REQUESTS_PER_MINUTE"))
            val auditSourceTagEnabled = requireBool(
                "OCH_AUDIT_SOURCE_TAG_ENABLED", required("OCH_AUDIT_SOURCE_TAG_ENABLED"))
            val idempotencyResultTtlSeconds = requirePositive(
                "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS", required("OCH_IDEMPOTENCY_RESULT_TTL_SECONDS"))
            val paginationDefaultLimit = requirePositiveInt(
                "OCH_PAGINATION_DEFAULT_LIMIT", required("OCH_PAGINATION_DEFAULT_LIMIT"))
            val paginationMaxLimit = requirePositiveInt(
                "OCH_PAGINATION_MAX_LIMIT", required("OCH_PAGINATION_MAX_LIMIT"))
            val paginationSessionRaw = env("OCH_PAGINATION_SESSION_DEFAULT_LIMIT")?.trim().orEmpty()
            var paginationSessionLimitIsFallback = false
            val paginationSessionDefaultLimit = when {
                paginationSessionRaw.isEmpty() -> {
                    // 规格 I.4 CFG-42：未配置时回落 CFG-39 通用值，回落事实写入启动日志
                    paginationSessionLimitIsFallback = true
                    paginationDefaultLimit
                }
                else -> requirePositiveInt(
                    "OCH_PAGINATION_SESSION_DEFAULT_LIMIT", paginationSessionRaw)
            }
            val paginationSearchRaw = env("OCH_PAGINATION_SEARCH_DEFAULT_LIMIT")?.trim().orEmpty()
            var paginationSearchLimitIsFallback = false
            val paginationSearchDefaultLimit = when {
                paginationSearchRaw.isEmpty() -> {
                    // 规格 I.10 CFG-44：未配置时回落 CFG-39 通用值，回落事实写入启动日志
                    paginationSearchLimitIsFallback = true
                    paginationDefaultLimit
                }
                else -> requirePositiveInt(
                    "OCH_PAGINATION_SEARCH_DEFAULT_LIMIT", paginationSearchRaw)
            }
            val paginationMomentRaw = env("OCH_PAGINATION_MOMENT_DEFAULT_LIMIT")?.trim().orEmpty()
            var paginationMomentLimitIsFallback = false
            val paginationMomentDefaultLimit = when {
                paginationMomentRaw.isEmpty() -> {
                    // 规格 I.4 CFG-43：未配置时回落 CFG-39 通用值，回落事实写入启动日志
                    paginationMomentLimitIsFallback = true
                    paginationDefaultLimit
                }
                else -> requirePositiveInt(
                    "OCH_PAGINATION_MOMENT_DEFAULT_LIMIT", paginationMomentRaw)
            }
            val recallWindowSeconds = requirePositive(
                "OCH_MESSAGE_RECALL_WINDOW_SECONDS", required("OCH_MESSAGE_RECALL_WINDOW_SECONDS"))
            val webhookDeliveryTimeoutMs = requirePositive(
                "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS", required("OCH_WEBHOOK_DELIVERY_TIMEOUT_MS"))
            val apiRequestTimeoutMs = requirePositive(
                "OCH_API_REQUEST_TIMEOUT_MS", required("OCH_API_REQUEST_TIMEOUT_MS"))
            val wsHeartbeatSeconds = requirePositive(
                "OCH_WS_HEARTBEAT_SECONDS", required("OCH_WS_HEARTBEAT_SECONDS"))
            val eventRetentionDays = requirePositiveInt(
                "OCH_EVENT_RETENTION_DAYS", required("OCH_EVENT_RETENTION_DAYS"))
            val eventRetentionMaxPerAccount = requirePositiveInt(
                "OCH_EVENT_RETENTION_MAX_PER_ACCOUNT", required("OCH_EVENT_RETENTION_MAX_PER_ACCOUNT"))
            val accountDeletionCooldownSeconds = requirePositive(
                "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS",
                required("OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS"))
            val eventPullMaxCount = requirePositiveInt(
                "OCH_EVENT_PULL_MAX_COUNT", required("OCH_EVENT_PULL_MAX_COUNT"))
            val wsConnectionsPerAccount = requirePositiveInt(
                "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT", required("OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT"))
            // CFG-23 / CFG-24（KI-018 接线）：群容量上限必须显式配置，缺失或非正整数启动失败。
            // 此前 Main 直接取 GroupLimits.BASELINE_* 常量，运维设置本变量静默无效。
            val groupMaxMembers = requirePositiveInt(
                "OCH_GROUP_MAX_MEMBERS", required("OCH_GROUP_MAX_MEMBERS"))
            val groupMaxPerAccount = requirePositiveInt(
                "OCH_GROUP_MAX_PER_ACCOUNT", required("OCH_GROUP_MAX_PER_ACCOUNT"))
            // CFG-56（KI-018 接线）：日志级别必须是已登记枚举值；缺失或未登记即启动失败，
            // 禁止静默回落默认级别（规格 2027 行「禁止用『全量调试』兜底」）。
            val logLevelRaw = required("OCH_LOG_LEVEL").trim()
            var logLevel = openchat.core.obs.OpenchatLogLevel.fromWire(logLevelRaw)
            if (logLevel == null) {
                if (logLevelRaw.isNotEmpty()) {
                    problems.add(
                        "OCH_LOG_LEVEL 未登记: $logLevelRaw" +
                            "（可用值: ${openchat.core.obs.OpenchatLogLevel.registeredValues().joinToString(", ")}）",
                    )
                }
                logLevel = openchat.core.obs.OpenchatLogLevel.INFO
            }
            val logPrivacyRetentionDays = requirePositiveInt(
                "OCH_LOG_PRIVACY_RETENTION_DAYS", required("OCH_LOG_PRIVACY_RETENTION_DAYS"))
            if (paginationDefaultLimit > 0 && paginationMaxLimit > 0 &&
                paginationMaxLimit < paginationDefaultLimit
            ) {
                problems.add("OCH_PAGINATION_MAX_LIMIT 必须 >= OCH_PAGINATION_DEFAULT_LIMIT: " +
                    "$paginationMaxLimit < $paginationDefaultLimit")
            }
            val federationNoticeEnabled = requireBool(
                "OCH_FEDERATION_DISABLED_NOTICE_ENABLED", required("OCH_FEDERATION_DISABLED_NOTICE_ENABLED"))
            val transcribeAdapter = env("OCH_MEDIA_TRANSCRIBE_ADAPTER")?.trim().ifBlankToNull()
            val pushAdapter = env("OCH_PUSH_ADAPTER")?.trim().ifBlankToNull()
            val pushCredentialEnvName = env("OCH_PUSH_CREDENTIAL_ENV")?.trim().ifBlankToNull()
            // CFG-06：强密码哈希参数，格式「迭代次数/盐字节/派生密钥位」，例如 210000/16/256
            val passwordHashRaw = required("OCH_PASSWORD_HASH_PARAMS")
            var passwordHashParams = openchat.core.auth.PasswordHashParams(
                iterations = -1, saltBytes = -1, keyBits = -1,
            )
            if (passwordHashRaw.isNotEmpty()) {
                val parts = passwordHashRaw.split("/")
                if (parts.size != 3) {
                    problems.add(
                        "OCH_PASSWORD_HASH_PARAMS 必须写成「迭代次数/盐字节/派生密钥位」（例如 210000/16/256）: $passwordHashRaw")
                } else {
                    val iterations = parts[0].trim().toIntOrNull() ?: -1
                    val saltBytes = parts[1].trim().toIntOrNull() ?: -1
                    val keyBits = parts[2].trim().toIntOrNull() ?: -1
                    if (iterations <= 0 || saltBytes <= 0 || keyBits <= 0) {
                        problems.add("OCH_PASSWORD_HASH_PARAMS 三项都必须为正整数: $passwordHashRaw")
                    } else {
                        val candidate = openchat.core.auth.PasswordHashParams(
                            iterations = iterations, saltBytes = saltBytes, keyBits = keyBits,
                        )
                        // CFG-06：低于算法最低要求即启动失败（不静默降级到弱参数）
                        runCatching { candidate.requireValid() }.onFailure { exc ->
                            problems.add("OCH_PASSWORD_HASH_PARAMS 低于最低要求: ${exc.message}")
                        }
                        passwordHashParams = candidate
                    }
                }
            }
            val sessionExpiresSeconds = requirePositive(
                "OCH_SESSION_EXPIRES_SECONDS", required("OCH_SESSION_EXPIRES_SECONDS"))
            val credentialMaxPerAccount = requirePositiveInt(
                "OCH_CREDENTIAL_MAX_PER_ACCOUNT", required("OCH_CREDENTIAL_MAX_PER_ACCOUNT"))
            val relayType = env("OCH_RELAY_TYPE")?.trim().ifBlankToNull()
            val relayUrl = env("OCH_RELAY_URL")?.trim().ifBlankToNull()

            // CFG-26：开关开启时必填，且必须是已登记方式（与注册域同一可用值清单）
            var registrationMethod: String? = null
            if (selfRegistrationEnabled && rawIsMissing(env("OCH_REG_SELF_METHOD"))) {
                problems.add("OCH_REG_SELF_METHOD 缺失：OCH_REG_SELF_ENABLED 开启时必须登记验证方式" +
                    "（可用值: ${openchat.registration.VerificationMethod.registeredValues()}）")
            } else if (!selfRegistrationEnabled) {
                registrationMethod = null
            } else {
                val raw = env("OCH_REG_SELF_METHOD")?.trim().orEmpty()
                val method = openchat.registration.VerificationMethod.fromWire(raw)
                if (method == null) {
                    problems.add("OCH_REG_SELF_METHOD 未登记: $raw（可用值: " +
                        "${openchat.registration.VerificationMethod.registeredValues()}）")
                } else {
                    registrationMethod = method.wire
                }
            }

            // CFG-28：必须「次数/窗秒」一并写明，避免只有数字没有单位
            var rateLimitRequests = -1
            var rateLimitWindowSeconds = -1L
            if (rateRaw.isNotEmpty()) {
                val parts = rateRaw.split("/")
                if (parts.size != 2) {
                    problems.add("OCH_REG_RATE_LIMIT_PER_SOURCE 必须写成「次数/时间窗秒数」（例如 30/60）: $rateRaw")
                } else {
                    rateLimitRequests = parts[0].trim().toIntOrNull() ?: -1
                    rateLimitWindowSeconds = parts[1].trim().toLongOrNull() ?: -1
                    if (rateLimitRequests <= 0 || rateLimitWindowSeconds <= 0) {
                        problems.add("OCH_REG_RATE_LIMIT_PER_SOURCE 次数与窗秒都必须为正整数: $rateRaw")
                    }
                }
            }

            // CFG-01：合法 http(s) URL；监听端口取其端口成分
            var listenPort = -1
            if (baseUrlRaw.isNotEmpty()) {
                try {
                    val uri = URI(baseUrlRaw)
                    if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrEmpty()) {
                        problems.add("OCH_SERVER_BASE_URL 必须是带主机的 http(s) URL: $baseUrlRaw")
                    } else {
                        listenPort = uri.port.takeIf { it > 0 }
                            ?: if (uri.scheme == "https") 443 else 80
                    }
                } catch (exc: Exception) {
                    problems.add("OCH_SERVER_BASE_URL 不是合法 URL: $baseUrlRaw")
                }
            }

            // CFG-02：缺省回退 base_url 主机名（规格 I.4 登记的回退来源）
            val displayName = env("OCH_SERVER_DISPLAY_NAME")?.trim().ifBlankToNull()
                ?: try { URI(baseUrlRaw).host ?: "" } catch (exc: Exception) { "" }
            if (displayName.isEmpty()) problems.add("OCH_SERVER_DISPLAY_NAME 缺失且 OCH_SERVER_BASE_URL 无法回退主机名")

            // CFG-47 / CFG-48 必须成对
            if (relayType != null && relayUrl == null) {
                problems.add("OCH_RELAY_URL 缺失：OCH_RELAY_TYPE 已启用（CFG-47 启用时地址必填）")
            }
            if (relayUrl != null && relayType == null) {
                problems.add("OCH_RELAY_URL 已配置而 OCH_RELAY_TYPE 缺失（CFG-48 依赖 CFG-47）")
            }

            // CFG-13：空值合法降级（不启用转写）；填了未登记标识启动失败并列出可用标识，
            // 禁止回退到未登记的第三方服务（规格附录 I CFG-13「缺失 / 非法」口径）
            if (transcribeAdapter != null && transcribeAdapter !in openchat.adapters.mediaasr.TranscriptionRegistry.ALL) {
                problems.add(
                    "OCH_MEDIA_TRANSCRIBE_ADAPTER 未登记: $transcribeAdapter" +
                        "（可用值: ${openchat.adapters.mediaasr.TranscriptionRegistry.ALL.keys.sorted().joinToString(", ")}）",
                )
            }

            // CFG-45 / CFG-46（T-P5-08）：空值是合法降级（不启用推送，核心聊天照常）；
            // 填了未登记标识启动失败并列出可用值，禁止偷偷改走其他厂商；已启用则凭证变量名
            // 必填且所指环境变量必须存在（规格 I.11「缺失 / 非法」口径）。
            if (pushAdapter != null &&
                pushAdapter !in openchat.adapters.push.PushAdapterRegistry.ALL
            ) {
                problems.add(
                    "OCH_PUSH_ADAPTER 未登记: $pushAdapter" +
                        "（可用值: ${openchat.adapters.push.PushAdapterRegistry.registeredIdentifiers().joinToString(", ")}）",
                )
            } else if (pushAdapter != null && pushCredentialEnvName == null) {
                problems.add("OCH_PUSH_CREDENTIAL_ENV 缺失：OCH_PUSH_ADAPTER 已启用时必须登记凭证环境变量名")
            } else if (pushAdapter != null && pushCredentialEnvName != null &&
                env(pushCredentialEnvName)?.trim().isNullOrEmpty()
            ) {
                problems.add(
                    "OCH_PUSH_CREDENTIAL_ENV 指向的环境变量不存在或为空: $pushCredentialEnvName" +
                        "（凭证只走环境变量，禁止明文写进配置）",
                )
            } else if (pushAdapter == null && pushCredentialEnvName != null) {
                // 半配置状态同样点名（先例同 CFG-48 依赖 CFG-47）：避免一个被静默忽略的值
                problems.add("OCH_PUSH_CREDENTIAL_ENV 已配置而 OCH_PUSH_ADAPTER 缺失（CFG-46 依赖 CFG-45）")
            }

            if (problems.isNotEmpty()) {
                throw ConfigValidationException(problems.joinToString("\n") { "- $it" })
            }
            return OchRuntimeConfig(
                dataDir = dataDir,
                baseUrl = baseUrlRaw,
                listenPort = listenPort,
                displayName = displayName,
                identityKeyPath = identityKeyPath,
                mediaMaxFileBytes = mediaMaxFileBytes,
                mediaMaxVoiceSeconds = mediaMaxVoiceSeconds,
                storageBytesPerAccount = storageBytesPerAccount,
                momentMaxChars = momentMaxChars,
                momentMaxImages = momentMaxImages,
                selfRegistrationEnabled = selfRegistrationEnabled,
                registrationMethod = registrationMethod,
                registrationDailyQuota = registrationDailyQuota,
                rateLimitRequests = rateLimitRequests,
                rateLimitWindowSeconds = rateLimitWindowSeconds,
                retryAfterSeconds = retryAfterSeconds,
                rateLimitRequestsPerMinute = rateLimitRequestsPerMinute,
                auditSourceTagEnabled = auditSourceTagEnabled,
                idempotencyResultTtlSeconds = idempotencyResultTtlSeconds,
                paginationDefaultLimit = paginationDefaultLimit,
                paginationMaxLimit = paginationMaxLimit,
                paginationSessionDefaultLimit = paginationSessionDefaultLimit,
                paginationSessionLimitIsFallback = paginationSessionLimitIsFallback,
                paginationSearchDefaultLimit = paginationSearchDefaultLimit,
                paginationSearchLimitIsFallback = paginationSearchLimitIsFallback,
                paginationMomentDefaultLimit = paginationMomentDefaultLimit,
                paginationMomentLimitIsFallback = paginationMomentLimitIsFallback,
                recallWindowSeconds = recallWindowSeconds,
                webhookDeliveryTimeoutMs = webhookDeliveryTimeoutMs,
                apiRequestTimeoutMs = apiRequestTimeoutMs,
                wsHeartbeatSeconds = wsHeartbeatSeconds,
                eventRetentionDays = eventRetentionDays,
                eventRetentionMaxPerAccount = eventRetentionMaxPerAccount,
                accountDeletionCooldownSeconds = accountDeletionCooldownSeconds,
                eventPullMaxCount = eventPullMaxCount,
                wsConnectionsPerAccount = wsConnectionsPerAccount,
                federationNoticeEnabled = federationNoticeEnabled,
                transcribeAdapter = transcribeAdapter,
                pushAdapter = pushAdapter,
                pushCredentialEnvName = pushCredentialEnvName,
                adminInitialAccount = env("OCH_ADMIN_INITIAL_ACCOUNT")?.trim().ifBlankToNull(),
                passwordHashParams = passwordHashParams,
                sessionExpiresSeconds = sessionExpiresSeconds,
                credentialMaxPerAccount = credentialMaxPerAccount,
                groupMaxMembers = groupMaxMembers,
                groupMaxPerAccount = groupMaxPerAccount,
                logLevel = logLevel,
                logPrivacyRetentionDays = logPrivacyRetentionDays,
                relayType = relayType,
                relayUrl = relayUrl,
            )
        }

        private fun rawIsMissing(raw: String?): Boolean = raw.isNullOrBlank()

        private fun String?.ifBlankToNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/** 配置装配失败（聚合点名）：启动期即失败，禁止带病服务。 */
class ConfigValidationException(message: String) : RuntimeException(message)
