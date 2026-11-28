package openchat.relay.client

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * 中继配置解析（CFG-47—52，T-P7-05 / AC-32 / 规格 10.10 与附录 I.11）。
 *
 * 三组判据：
 * 1. **合法降级**：CFG-47 为空 = 不接公网中继（仅同机 / 局域网可用），不是错误，也不许
 *    静默降级成直连后假装连上了；
 * 2. **白名单硬门禁**：未登记类型失败并列出可用值；「明文转发」类取值一律拒绝；
 *    地址缺失 / 非法失败；CFG-49 所指变量不存在失败（只存变量名，禁止明文写凭证）；
 * 3. **官方公共中继的额度三件套**（CFG-50—52）在官方公共类型下必填且禁止无限额度，
 *    自部署 / 第三方不受该约束（规格 1977）。
 */
class RelayEndpointConfigTest {

    private val parser = RelayEndpointConfigParser

    // ---------- 1) 空配置是合法降级 ----------

    @Test
    fun `empty relay type is a legal degradation not an error`() {
        val config = parser.parse(emptyMap())
        (config is RelayEndpointConfig.Disabled) shouldBe true
        config.describe() shouldContain "合法降级"
        config.describe() shouldContain "核心业务照常"

        // 只填了地址、没填类型：仍按未启用处理，多余键只作提示
        val partial = parser.parse(mapOf("OCH_RELAY_URL" to "https://relay.example"))
        (partial is RelayEndpointConfig.Disabled) shouldBe true
        (partial as RelayEndpointConfig.Disabled).ignoredKeys shouldBe listOf("OCH_RELAY_URL")
    }

    // ---------- 2) 白名单硬门禁 ----------

    @Test
    fun `unknown and plaintext relay types are rejected with available values`() {
        val unknown = shouldThrow<RelayConfigException> {
            parser.parse(mapOf("OCH_RELAY_TYPE" to "carrier_pigeon", "OCH_RELAY_URL" to "https://relay.example"))
        }
        unknown.code shouldBe "OCH-1007"
        unknown.message shouldContain "official_public"
        unknown.message shouldContain "self_hosted"
        unknown.message shouldContain "third_party_compatible"

        // 「明文转发」这种取值必须被点名拒绝，而不是当作「没登记的类型」轻轻放过
        for (raw in listOf("plaintext_forward", "raw_passthrough", "明文转发")) {
            val error = shouldThrow<RelayConfigException> {
                parser.parse(mapOf("OCH_RELAY_TYPE" to raw, "OCH_RELAY_URL" to "https://relay.example"))
            }
            error.code shouldBe "OCH-1007"
            error.message shouldContain "明文"
        }
    }

    @Test
    fun `relay url is required and must look like a full url`() {
        val missing = shouldThrow<RelayConfigException> {
            parser.parse(mapOf("OCH_RELAY_TYPE" to "self_hosted"))
        }
        missing.message shouldContain "OCH_RELAY_URL"

        val malformed = shouldThrow<RelayConfigException> {
            parser.parse(mapOf("OCH_RELAY_TYPE" to "self_hosted", "OCH_RELAY_URL" to "relay.example"))
        }
        malformed.message shouldContain "完整的 URL"
    }

    @Test
    fun `credential env holds a variable name and its absence is a startup failure`() {
        // 公共中继必须有注册 / 邀请机制 → 凭证变量名必填
        val noName = shouldThrow<RelayConfigException> {
            parser.parse(
                mapOf(
                    "OCH_RELAY_TYPE" to "official_public",
                    "OCH_RELAY_URL" to "https://relay.example",
                    "OCH_RELAY_PUBLIC_QUOTA_BYTES" to "1000000",
                    "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to "4",
                    "OCH_RELAY_PUBLIC_RATE_LIMIT" to "60",
                ),
            )
        }
        noName.message shouldContain "OCH_RELAY_CREDENTIAL_ENV"

        // 变量名指向的环境变量不存在 → 失败（禁止把凭证明文写进配置）
        val dangling = shouldThrow<RelayConfigException> {
            parser.parse(
                mapOf(
                    "OCH_RELAY_TYPE" to "official_public",
                    "OCH_RELAY_URL" to "https://relay.example",
                    "OCH_RELAY_CREDENTIAL_ENV" to "MY_RELAY_TOKEN",
                    "OCH_RELAY_PUBLIC_QUOTA_BYTES" to "1000000",
                    "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to "4",
                    "OCH_RELAY_PUBLIC_RATE_LIMIT" to "60",
                ),
            )
        }
        dangling.message shouldContain "MY_RELAY_TOKEN"

        // 正常路径：变量名 + 该变量有值
        val ok = parser.parse(
            mapOf(
                "OCH_RELAY_TYPE" to "official_public",
                "OCH_RELAY_URL" to "https://relay.example",
                "OCH_RELAY_CREDENTIAL_ENV" to "MY_RELAY_TOKEN",
                "MY_RELAY_TOKEN" to "shared-ticket",
                "OCH_RELAY_PUBLIC_QUOTA_BYTES" to "1000000",
                "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to "4",
                "OCH_RELAY_PUBLIC_RATE_LIMIT" to "60",
            ),
        ) as RelayEndpointConfig.Enabled
        ok.type shouldBe RelayType.OFFICIAL_PUBLIC
        ok.credential shouldBe "shared-ticket"
        // 描述串只带变量名，不带凭证值（CK-08 / 规格 1947）
        ok.describe() shouldContain "MY_RELAY_TOKEN"
        ok.describe().contains("shared-ticket") shouldBe false
    }

    // ---------- 3) 官方公共中继额度三件套 ----------

    @Test
    fun `official public relay requires all three quota values and forbids unlimited`() {
        val base = mapOf(
            "OCH_RELAY_TYPE" to "official_public",
            "OCH_RELAY_URL" to "https://relay.example",
            "OCH_RELAY_CREDENTIAL_ENV" to "MY_RELAY_TOKEN",
            "MY_RELAY_TOKEN" to "shared-ticket",
        )
        val fullQuota = mapOf(
            "OCH_RELAY_PUBLIC_QUOTA_BYTES" to "1000000",
            "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to "4",
            "OCH_RELAY_PUBLIC_RATE_LIMIT" to "60",
        )
        for (missing in fullQuota.keys) {
            // 只缺这一项、其余齐备 → 报错必须点名缺的那一项
            val error = shouldThrow<RelayConfigException> { parser.parse(base + (fullQuota - missing)) }
            error.code shouldBe "OCH-1007"
            error.message shouldContain missing
        }

        // 0 / 负数 = 「无限额度」的变体，同样拒绝（规格 1978）
        for (bad in listOf("0", "-1", "unlimited")) {
            val error = shouldThrow<RelayConfigException> {
                parser.parse(
                    base + mapOf(
                        "OCH_RELAY_PUBLIC_QUOTA_BYTES" to bad,
                        "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to "4",
                        "OCH_RELAY_PUBLIC_RATE_LIMIT" to "60",
                    ),
                )
            }
            error.code shouldBe "OCH-1007"
        }
    }

    @Test
    fun `official public quota rejects values beyond int range instead of truncating`() {
        // D-A-391：positive() 返回 Long，旧实现直接 .toInt()：4294967296 → 0（连接数 / 速率被悄悄写成 0），
        // 4294967297 → 1（额度被悄悄收紧为 1）。超界必须点名变量失败。
        val base = mapOf(
            "OCH_RELAY_TYPE" to "official_public",
            "OCH_RELAY_URL" to "https://relay.example",
            "OCH_RELAY_CREDENTIAL_ENV" to "MY_RELAY_TOKEN",
            "MY_RELAY_TOKEN" to "shared-ticket",
            "OCH_RELAY_PUBLIC_QUOTA_BYTES" to "1000000",
            "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to "4",
            "OCH_RELAY_PUBLIC_RATE_LIMIT" to "60",
        )
        for ((key, raw) in listOf(
            "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to "4294967297",
            "OCH_RELAY_PUBLIC_RATE_LIMIT" to "2147483648",
        )) {
            val error = shouldThrow<RelayConfigException> {
                parser.parse(base + mapOf(key to raw))
            }
            error.code shouldBe "OCH-1007"
            error.message shouldContain key
        }

        // 边界：Int.MAX_VALUE 合法并按原值生效
        val ok = parser.parse(
            base + mapOf(
                "OCH_RELAY_PUBLIC_MAX_CONNECTIONS" to Int.MAX_VALUE.toString(),
                "OCH_RELAY_PUBLIC_RATE_LIMIT" to Int.MAX_VALUE.toString(),
            ),
        ) as RelayEndpointConfig.Enabled
        ok.publicQuota!!.maxConnections shouldBe Int.MAX_VALUE
        ok.publicQuota!!.rateLimitPerWindow shouldBe Int.MAX_VALUE
    }

    /** 自部署中继不受公共额度约束（规格 1977），也不要求凭证变量名。 */
    @Test
    fun `self hosted relay needs no public quota and no credential`() {
        val config = parser.parse(
            mapOf("OCH_RELAY_TYPE" to "self_hosted", "OCH_RELAY_URL" to "tcp://relay.lan:9000"),
        ) as RelayEndpointConfig.Enabled
        config.type shouldBe RelayType.SELF_HOSTED
        config.credentialEnvName shouldBe null
        config.publicQuota shouldBe null
        config.describe() shouldContain "自部署"

        // 第三方兼容中继属公共面：凭证变量名必填，但不受官方额度约束
        val thirdParty = parser.parse(
            mapOf(
                "OCH_RELAY_TYPE" to "third_party_compatible",
                "OCH_RELAY_URL" to "https://relay.third.party",
                "OCH_RELAY_CREDENTIAL_ENV" to "THIRD_PARTY_TOKEN",
                "THIRD_PARTY_TOKEN" to "ticket",
            ),
        ) as RelayEndpointConfig.Enabled
        thirdParty.type shouldBe RelayType.THIRD_PARTY_COMPATIBLE
        thirdParty.publicQuota shouldBe null
    }

    /**
     * AC-27 的配置面：中继地址只是可达别名，改地址不会改变任何身份字段。
     * 解析器因此只校验地址形态，**不派生任何身份**（身份来自本地服务器身份文件）。
     */
    @Test
    fun `relay url is only reachability and carries no identity`() {
        val first = parser.parse(
            mapOf("OCH_RELAY_TYPE" to "self_hosted", "OCH_RELAY_URL" to "tcp://relay-a.lan:9000"),
        ) as RelayEndpointConfig.Enabled
        val second = parser.parse(
            mapOf("OCH_RELAY_TYPE" to "self_hosted", "OCH_RELAY_URL" to "tcp://relay-b.example:9100"),
        ) as RelayEndpointConfig.Enabled
        first.relayUrl shouldBe "tcp://relay-a.lan:9000"
        second.relayUrl shouldBe "tcp://relay-b.example:9100"
        // 除地址外没有任何字段随地址变化（配置面不产出 server_id / 公钥 / 指纹）
        first.type shouldBe second.type
        first.credentialEnvName shouldBe second.credentialEnvName
        first.publicQuota shouldBe second.publicQuota
    }
}
