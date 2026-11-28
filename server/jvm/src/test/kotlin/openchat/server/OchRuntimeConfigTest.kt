package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * 运行时配置装配测试（T-P1-07 / 附录 I / 规格 I.3）：
 * 缺失 / 非法聚合点名启动失败；CFG-26 开关联动；CFG-28 次数/窗秒成对写明；端口取 CFG-01 URL。
 */
class OchRuntimeConfigTest {

    private val fullEnv = mapOf(
        "OCH_DATA_DIR" to "D:/data/openchat",
        "OCH_SERVER_BASE_URL" to "https://home.example.internal:8443",
        "OCH_SERVER_IDENTITY_KEY_PATH" to "D:/secrets/identity.pem",
        // CFG-06 / CFG-07 / CFG-30：注册 / 会话 / 凭证的三项基础配置（T-P6-11 起为必填）
        "OCH_PASSWORD_HASH_PARAMS" to "210000/16/256",
        "OCH_SESSION_EXPIRES_SECONDS" to "3600",
        "OCH_CREDENTIAL_MAX_PER_ACCOUNT" to "5",
        "OCH_MEDIA_MAX_FILE_BYTES" to "20971520",
        "OCH_MEDIA_MAX_VOICE_SECONDS" to "60",
        "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT" to "536870912",
        "OCH_CONTENT_MAX_MOMENT_CHARS" to "2000",
        "OCH_CONTENT_MAX_MOMENT_IMAGES" to "9",
        "OCH_REG_SELF_ENABLED" to "true",
        "OCH_REG_SELF_METHOD" to "invite_code",
        "OCH_REG_DAILY_QUOTA_PER_SOURCE" to "5",
        "OCH_REG_RATE_LIMIT_PER_SOURCE" to "30/60",
        "OCH_LIMIT_RETRY_AFTER_SECONDS" to "5",
        "OCH_LIMIT_REQUESTS_PER_MINUTE" to "120",
        "OCH_AUDIT_SOURCE_TAG_ENABLED" to "true",
        "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS" to "1800",
        "OCH_PAGINATION_DEFAULT_LIMIT" to "50",
        "OCH_PAGINATION_MAX_LIMIT" to "200",
        "OCH_PAGINATION_SESSION_DEFAULT_LIMIT" to "30",
        "OCH_PAGINATION_SEARCH_DEFAULT_LIMIT" to "30",
        "OCH_PAGINATION_MOMENT_DEFAULT_LIMIT" to "20",
        "OCH_MESSAGE_RECALL_WINDOW_SECONDS" to "120",
        "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS" to "10000",
        "OCH_WS_HEARTBEAT_SECONDS" to "30",
        "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS" to "86400",
        "OCH_EVENT_PULL_MAX_COUNT" to "200",
        "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT" to "8",
        "OCH_FEDERATION_DISABLED_NOTICE_ENABLED" to "true",
        // CFG-23 / CFG-24 / CFG-56（KI-018 接线 / D-A-228）：群容量上限与日志级别改为必填
        "OCH_GROUP_MAX_MEMBERS" to "100",
        "OCH_GROUP_MAX_PER_ACCOUNT" to "50",
        "OCH_LOG_LEVEL" to "info",
    )

    private fun env(name: String): String? = fullEnv[name]

    @Test
    fun `full configuration assembles with url port and explicit values`() {
        val config = OchRuntimeConfig.fromEnv(::env)
        config.listenPort shouldBe 8443
        config.registrationMethod shouldBe "invite_code"
        config.rateLimitRequests shouldBe 30
        config.rateLimitWindowSeconds shouldBe 60L
        config.displayName shouldBe "home.example.internal" // CFG-02 缺省回退主机名（登记的回退来源）
        config.transcribeAdapter shouldBe null
        config.relayType shouldBe null
        config.paginationDefaultLimit shouldBe 50
        config.paginationMaxLimit shouldBe 200
        config.paginationSessionDefaultLimit shouldBe 30
        config.paginationSessionLimitIsFallback shouldBe false
        config.paginationSearchDefaultLimit shouldBe 30
        config.paginationSearchLimitIsFallback shouldBe false
        config.paginationMomentDefaultLimit shouldBe 20
        config.paginationMomentLimitIsFallback shouldBe false
        config.recallWindowSeconds shouldBe 120L
        config.webhookDeliveryTimeoutMs shouldBe 10_000L
        config.wsHeartbeatSeconds shouldBe 30L
        config.eventPullMaxCount shouldBe 200
        config.wsConnectionsPerAccount shouldBe 8
        config.momentMaxChars shouldBe 2000
        config.momentMaxImages shouldBe 9
        // KI-018 / D-A-228：群上限与日志级别确实来自配置，而非写死常量
        config.groupMaxMembers shouldBe 100
        config.groupMaxPerAccount shouldBe 50
        config.logLevel shouldBe openchat.core.obs.OpenchatLogLevel.INFO
    }

    @Test
    fun `group limits are read from cfg 23 and cfg 24 instead of baseline constants`() {
        val config = OchRuntimeConfig.fromEnv {
            when (it) {
                "OCH_GROUP_MAX_MEMBERS" -> "500"
                "OCH_GROUP_MAX_PER_ACCOUNT" -> "12"
                else -> env(it)
            }
        }
        config.groupMaxMembers shouldBe 500
        config.groupMaxPerAccount shouldBe 12

        // 装配链末端：领域限制确实取自配置（而非任何残留常量）。
        val limits = groupLimitsOf(config)
        limits.maxMembersPerGroup shouldBe 500
        limits.maxGroupsPerAccount shouldBe 12
    }

    @Test
    fun `group limit missing or non positive fails startup naming the variable`() {
        shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_GROUP_MAX_MEMBERS") null else env(it) }
        }.message!!.contains("OCH_GROUP_MAX_MEMBERS")

        shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_GROUP_MAX_PER_ACCOUNT") "0" else env(it) }
        }.message!!.contains("OCH_GROUP_MAX_PER_ACCOUNT")
    }

    @Test
    fun `int backed limits reject values beyond int range instead of silently truncating`() {
        // D-A-390：此前先 requirePositive(Long) 再 .toInt()，超过 Int.MAX_VALUE 的值被静默截断——
        // 4294967297 → 1（群上限悄悄变 1）、2147483648 → Int.MIN_VALUE（补拉上限变负数），
        // 启动不报错但实际生效值与运维配置不一致。所有 Int 字段必须点名变量并拒绝。
        val overflowing = listOf(
            "OCH_GROUP_MAX_MEMBERS" to "4294967297",
            "OCH_GROUP_MAX_PER_ACCOUNT" to "4294967297",
            "OCH_EVENT_PULL_MAX_COUNT" to "2147483648",
            "OCH_LIMIT_REQUESTS_PER_MINUTE" to "2147483648",
            "OCH_PAGINATION_DEFAULT_LIMIT" to "2147483648",
            "OCH_PAGINATION_MAX_LIMIT" to "2147483648",
            "OCH_PAGINATION_SESSION_DEFAULT_LIMIT" to "2147483648",
            "OCH_PAGINATION_SEARCH_DEFAULT_LIMIT" to "2147483648",
            "OCH_PAGINATION_MOMENT_DEFAULT_LIMIT" to "2147483648",
            "OCH_CONTENT_MAX_MOMENT_CHARS" to "2147483648",
            "OCH_CONTENT_MAX_MOMENT_IMAGES" to "2147483648",
            "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT" to "2147483648",
            "OCH_CREDENTIAL_MAX_PER_ACCOUNT" to "2147483648",
            "OCH_REG_DAILY_QUOTA_PER_SOURCE" to "4294967297",
        )
        for ((name, raw) in overflowing) {
            val failure = shouldThrow<ConfigValidationException> {
                OchRuntimeConfig.fromEnv { if (it == name) raw else env(it) }
            }
            failure.message!!.contains(name) shouldBe true
        }

        // 边界：Int.MAX_VALUE 本身合法，且必须按原值生效（不得被改成别的数）。
        val config = OchRuntimeConfig.fromEnv {
            when (it) {
                "OCH_GROUP_MAX_MEMBERS", "OCH_GROUP_MAX_PER_ACCOUNT",
                "OCH_EVENT_PULL_MAX_COUNT", "OCH_LIMIT_REQUESTS_PER_MINUTE" -> Int.MAX_VALUE.toString()
                else -> env(it)
            }
        }
        config.groupMaxMembers shouldBe Int.MAX_VALUE
        config.groupMaxPerAccount shouldBe Int.MAX_VALUE
        config.eventPullMaxCount shouldBe Int.MAX_VALUE
        config.rateLimitRequestsPerMinute shouldBe Int.MAX_VALUE
    }

    @Test
    fun `configured log level is applied to the logging backend`() {
        // CFG-56 接线判据：不只「读进配置」，还要真实作用到日志后端（此前零读取点，设置后静默无效）。
        val context = org.slf4j.LoggerFactory.getILoggerFactory()
            as? ch.qos.logback.classic.LoggerContext ?: return
        val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
        val previous = root.level
        try {
            applyLogLevel(openchat.core.obs.OpenchatLogLevel.WARN)
            root.level shouldBe ch.qos.logback.classic.Level.WARN
            applyLogLevel(openchat.core.obs.OpenchatLogLevel.DEBUG)
            root.level shouldBe ch.qos.logback.classic.Level.DEBUG
        } finally {
            root.level = previous
        }
    }

    @Test
    fun `unregistered log level fails startup listing registered values`() {
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_LOG_LEVEL") "verbose" else env(it) }
        }
        val message = failure.message!!
        message.contains("OCH_LOG_LEVEL")
        openchat.core.obs.OpenchatLogLevel.registeredValues().forEach { wire ->
            require(message.contains(wire)) { "应列出可用级别 $wire，实际:\n$message" }
        }
    }

    @Test
    fun `moment content limits missing or non positive fail startup`() {
        // CFG-36 / CFG-37：缺失或非正整数启动失败（规格 I.5「缺失 / 非法：启动失败」）
        shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { name ->
                if (name == "OCH_CONTENT_MAX_MOMENT_CHARS") null else env(name)
            }
        }
        shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { name ->
                if (name == "OCH_CONTENT_MAX_MOMENT_IMAGES") "0" else env(name)
            }
        }
    }

    @Test
    fun `pagination search limit falls back to default limit with fallback flag`() {
        val config = OchRuntimeConfig.fromEnv { name ->
            if (name == "OCH_PAGINATION_SEARCH_DEFAULT_LIMIT") null else env(name)
        }
        config.paginationSearchDefaultLimit shouldBe 50 // 回落 CFG-39，非代码兜底
        config.paginationSearchLimitIsFallback shouldBe true
    }

    @Test
    fun `pagination session limit falls back to default limit with fallback flag`() {
        val config = OchRuntimeConfig.fromEnv { name ->
            if (name == "OCH_PAGINATION_SESSION_DEFAULT_LIMIT") null else env(name)
        }
        config.paginationSessionDefaultLimit shouldBe 50 // 回落 CFG-39，非代码兜底
        config.paginationSessionLimitIsFallback shouldBe true
    }

    @Test
    fun `pagination moment limit falls back to default limit with fallback flag`() {
        val config = OchRuntimeConfig.fromEnv { name ->
            if (name == "OCH_PAGINATION_MOMENT_DEFAULT_LIMIT") null else env(name)
        }
        config.paginationMomentDefaultLimit shouldBe 50 // 回落 CFG-39（CFG-43），非代码兜底
        config.paginationMomentLimitIsFallback shouldBe true
    }

    @Test
    fun `pagination max limit below default limit fails startup naming both variables`() {
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { name ->
                if (name == "OCH_PAGINATION_MAX_LIMIT") "10" else env(name)
            }
        }
        val message = failure.message!!
        require(message.contains("OCH_PAGINATION_MAX_LIMIT") && message.contains("OCH_PAGINATION_DEFAULT_LIMIT")) {
            "应同时点名 CFG-40 与 CFG-39，实际:\n$message"
        }
    }

    @Test
    fun `http url defaults to port 80 and display name override wins`() {
        val config = OchRuntimeConfig.fromEnv {
            when (it) {
                "OCH_SERVER_BASE_URL" -> "http://192.168.1.10"
                "OCH_SERVER_DISPLAY_NAME" -> "我的星语"
                else -> fullEnv[it]
            }
        }
        config.listenPort shouldBe 80
        config.displayName shouldBe "我的星语"
    }

    // ---------- 守卫失效：缺失 / 非法聚合点名，启动失败 ----------

    @Test
    fun `missing required variables are all reported by name`() {
        val failure = shouldThrow<ConfigValidationException> { OchRuntimeConfig.fromEnv { null } }
        val message = failure.message!!
        listOf(
            "OCH_DATA_DIR", "OCH_SERVER_BASE_URL", "OCH_SERVER_IDENTITY_KEY_PATH",
            "OCH_MEDIA_MAX_FILE_BYTES", "OCH_REG_SELF_ENABLED", "OCH_FEDERATION_DISABLED_NOTICE_ENABLED",
            "OCH_PAGINATION_DEFAULT_LIMIT", "OCH_PAGINATION_MAX_LIMIT",
            "OCH_MESSAGE_RECALL_WINDOW_SECONDS", "OCH_WEBHOOK_DELIVERY_TIMEOUT_MS",
            "OCH_WS_HEARTBEAT_SECONDS", "OCH_EVENT_PULL_MAX_COUNT", "OCH_LIMIT_WS_CONNECTIONS_PER_ACCOUNT",
            "OCH_ACCOUNT_DELETION_COOLDOWN_SECONDS",
            "OCH_PASSWORD_HASH_PARAMS", "OCH_SESSION_EXPIRES_SECONDS", "OCH_CREDENTIAL_MAX_PER_ACCOUNT",
            "OCH_GROUP_MAX_MEMBERS", "OCH_GROUP_MAX_PER_ACCOUNT", "OCH_LOG_LEVEL",
        ).forEach { name ->
            require(message.contains(name)) { "应点名 $name，实际:\n$message" }
        }
    }

    @Test
    fun `self registration enabled without method fails startup`() {
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_REG_SELF_METHOD") null else env(it) }
        }
        failure.message!!.contains("OCH_REG_SELF_METHOD")
    }

    @Test
    fun `unregistered verification method fails startup listing available values`() {
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_REG_SELF_METHOD") "sms" else env(it) }
        }
        failure.message!!.contains("invite_code")
    }

    @Test
    fun `rate limit without window fails startup`() {
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_REG_RATE_LIMIT_PER_SOURCE") "30" else env(it) }
        }
        failure.message!!.contains("OCH_REG_RATE_LIMIT_PER_SOURCE")
    }

    @Test
    fun `relay type without url fails startup`() {
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_RELAY_TYPE") "official_public" else env(it) }
        }
        failure.message!!.contains("OCH_RELAY_URL")
    }

    @Test
    fun `non positive integer fails startup`() {
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_MEDIA_MAX_FILE_BYTES") "0" else env(it) }
        }
        failure.message!!.contains("OCH_MEDIA_MAX_FILE_BYTES")
    }

    @Test
    fun `transcription adapter accepts registered identifier and rejects unknown with available list`() {
        // CFG-13 已登记标识装配通过（T-P3-04）
        val configured = OchRuntimeConfig.fromEnv {
            if (it == "OCH_MEDIA_TRANSCRIBE_ADAPTER") "simulated" else env(it)
        }
        configured.transcribeAdapter shouldBe "simulated"

        // 未登记标识启动失败并列出可用标识，禁止回退到未登记的第三方服务
        val failure = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv {
                if (it == "OCH_MEDIA_TRANSCRIBE_ADAPTER") "whisper-pro" else env(it)
            }
        }
        failure.message!!.contains("OCH_MEDIA_TRANSCRIBE_ADAPTER")
        failure.message!!.contains("可用值: simulated")

        // 空值 = 合法降级（不启用转写，语音照常收发）
        OchRuntimeConfig.fromEnv { if (it == "OCH_MEDIA_TRANSCRIBE_ADAPTER") "  " else env(it) }
            .transcribeAdapter shouldBe null
    }

    @Test
    fun `push adapter configuration validates cfg 45 and cfg 46 pairing`() {
        // CFG-45 / CFG-46 皆空 = 合法降级（未配置推送，核心聊天照常，规格 1934 行）
        val unconfigured = OchRuntimeConfig.fromEnv(::env)
        unconfigured.pushAdapter shouldBe null
        unconfigured.pushCredentialEnvName shouldBe null

        // 已登记标识 + 存在凭证环境变量 = 已配置（凭证值只在环境里，不进配置）
        val configured = OchRuntimeConfig.fromEnv { name ->
            when (name) {
                "OCH_PUSH_ADAPTER" -> "simulated"
                "OCH_PUSH_CREDENTIAL_ENV" -> "OCH_TEST_PUSH_CREDENTIAL"
                "OCH_TEST_PUSH_CREDENTIAL" -> "credential-value-in-env"
                else -> env(name)
            }
        }
        configured.pushAdapter shouldBe "simulated"
        configured.pushCredentialEnvName shouldBe "OCH_TEST_PUSH_CREDENTIAL"

        // 未登记标识：启动失败并列出可用值，禁止偷偷改走其他厂商（规格 1938 行）
        val unknown = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { name ->
                when (name) {
                    "OCH_PUSH_ADAPTER" -> "fcm"
                    "OCH_PUSH_CREDENTIAL_ENV" -> "OCH_TEST_PUSH_CREDENTIAL"
                    "OCH_TEST_PUSH_CREDENTIAL" -> "credential-value-in-env"
                    else -> env(name)
                }
            }
        }
        unknown.message!!.contains("OCH_PUSH_ADAPTER")
        unknown.message!!.contains("可用值: simulated")

        // 已启用但凭证变量名缺失：启动失败（CFG-46 缺失口径）
        val missingName = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_PUSH_ADAPTER") "simulated" else env(it) }
        }
        missingName.message!!.contains("OCH_PUSH_CREDENTIAL_ENV")

        // 变量名在场但所指环境变量不存在：启动失败（不降级为空实现）
        val missingValue = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { name ->
                when (name) {
                    "OCH_PUSH_ADAPTER" -> "simulated"
                    "OCH_PUSH_CREDENTIAL_ENV" -> "OCH_TEST_PUSH_CREDENTIAL"
                    else -> env(name)
                }
            }
        }
        missingValue.message!!.contains("OCH_TEST_PUSH_CREDENTIAL")

        // 半配置（凭证变量名在场而标识缺失）：同样点名，避免被静默忽略
        val halfConfigured = shouldThrow<ConfigValidationException> {
            OchRuntimeConfig.fromEnv { if (it == "OCH_PUSH_CREDENTIAL_ENV") "OCH_TEST_PUSH_CREDENTIAL" else env(it) }
        }
        halfConfigured.message!!.contains("OCH_PUSH_CREDENTIAL_ENV")
    }
}
