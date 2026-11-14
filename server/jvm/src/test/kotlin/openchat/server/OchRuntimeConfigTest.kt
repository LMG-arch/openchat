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
        "OCH_MEDIA_MAX_FILE_BYTES" to "20971520",
        "OCH_MEDIA_MAX_VOICE_SECONDS" to "60",
        "OCH_LIMIT_STORAGE_BYTES_PER_ACCOUNT" to "536870912",
        "OCH_REG_SELF_ENABLED" to "true",
        "OCH_REG_SELF_METHOD" to "invite_code",
        "OCH_REG_DAILY_QUOTA_PER_SOURCE" to "5",
        "OCH_REG_RATE_LIMIT_PER_SOURCE" to "30/60",
        "OCH_LIMIT_RETRY_AFTER_SECONDS" to "5",
        "OCH_LIMIT_REQUESTS_PER_MINUTE" to "120",
        "OCH_AUDIT_SOURCE_TAG_ENABLED" to "true",
        "OCH_IDEMPOTENCY_RESULT_TTL_SECONDS" to "1800",
        "OCH_FEDERATION_DISABLED_NOTICE_ENABLED" to "true",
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
}
