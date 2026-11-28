package openchat.relay.client

/**
 * 官方公共中继的额度三件套（CFG-50 / CFG-51 / CFG-52，规格 1973—1995 行）。
 *
 * 规格要求：启用**官方公共**中继而这三项缺失时「接入失败并说明」，且「禁止设成无限额度」；
 * 自部署中继不受本项约束（1977 行「自部署中继不受本项约束」）。因此本类型只在
 * [RelayType.OFFICIAL_PUBLIC] 下非空，且三项都必须是正整数——**没有「0 = 无限」这种取值**。
 */
data class RelayPublicQuota(
    /** 计费周期内的流量额度（字节）。周期由运营方在其文档中写明（CFG-50）。 */
    val quotaBytes: Long,
    /** 同时挂载的隧道连接数上限（CFG-51）。 */
    val maxConnections: Int,
    /** 转发速率上限（次 / 时间窗；时间窗由运营方写明，CFG-52）。 */
    val rateLimitPerWindow: Int,
) {
    init {
        require(quotaBytes > 0) { "quotaBytes 必须为正（规格 1978：禁止设成无限额度）" }
        require(maxConnections > 0) { "maxConnections 必须为正" }
        require(rateLimitPerWindow > 0) { "rateLimitPerWindow 必须为正" }
    }
}

/** 中继类型（与契约 `RelayType` 枚举同源：`contracts/schemas/relay.schema.json`）。 */
enum class RelayType(val wire: String) {
    /** 可选的官方公共中继（受 CFG-50—52 额度约束）。 */
    OFFICIAL_PUBLIC("official_public"),

    /** 用户自部署中继（不受公共额度约束）。 */
    SELF_HOSTED("self_hosted"),

    /** 第三方兼容中继（协议兼容即可替换）。 */
    THIRD_PARTY_COMPATIBLE("third_party_compatible"),
    ;

    /**
     * 该类型是否要求中继凭证。
     *
     * 公共面（官方 / 第三方）必须持凭证才有「注册 / 邀请机制」（规格 782）；自部署中继可能运行在
     * 受控内网，凭证可选。这一区分只影响**配置校验**，不改变任何运行期语义。
     */
    val requiresCredential: Boolean
        get() = this == OFFICIAL_PUBLIC || this == THIRD_PARTY_COMPATIBLE

    companion object {
        fun ofWire(value: String): RelayType? = entries.firstOrNull { it.wire == value }

        val knownValues: String get() = entries.joinToString(" / ") { it.wire }
    }
}

/**
 * 中继配置解析结果（CFG-47—52，T-P7-05 / AC-32）。
 *
 * 判据来源：
 * - CFG-47 空值是**合法降级**（仅同机 / 局域网可用，不接公网中继）；填未登记类型启动失败；
 *   **禁止把「明文转发」当作合法类型**（规格 1954）；
 * - CFG-48 地址是**可达别名不是身份**——解析时只校验「是合法 URL」，绝不参与身份判定（AC-27）；
 * - CFG-49 只存**变量名**，所指环境变量不存在时失败（禁止明文写凭证）；
 * - CFG-50—52 只在官方公共中继下必填（自部署不受约束）。
 */
sealed interface RelayEndpointConfig {
    /**
     * 合法降级：未启用公网中继（CFG-47 为空）。
     *
     * @property ignoredKeys 与中继相关但被忽略的其它键（运维提示用，不是错误）
     */
    data class Disabled(val ignoredKeys: List<String> = emptyList()) : RelayEndpointConfig

    data class Enabled(
        val type: RelayType,
        /** CFG-48 中继地址——可达别名，**不是身份**（AC-27）。 */
        val relayUrl: String,
        /** CFG-49 所指环境变量的名字（不是凭证值）。 */
        val credentialEnvName: String?,
        /** 从该环境变量读到的凭证值（只在内存中，不打印、不进备份）。 */
        val credential: String?,
        /** 官方公共中继的额度三件套；自部署 / 第三方为 null。 */
        val publicQuota: RelayPublicQuota?,
    ) : RelayEndpointConfig
}

/** 配置解析失败（启动前静态失败，**禁止**静默降级成直连）。 */
class RelayConfigException(val code: String, override val message: String) : RuntimeException(message)

/**
 * 从环境变量解析中继配置。纯函数（入参是 env 映射），可在测试里逐条构造违规组合。
 *
 * 键名固定为附录 I 的 `OCH_RELAY_*`（配置字典 CFG-47—52，封闭清单，不新增变量）。
 */
object RelayEndpointConfigParser {
    const val KEY_TYPE = "OCH_RELAY_TYPE"
    const val KEY_URL = "OCH_RELAY_URL"
    const val KEY_CREDENTIAL_ENV = "OCH_RELAY_CREDENTIAL_ENV"
    const val KEY_QUOTA_BYTES = "OCH_RELAY_PUBLIC_QUOTA_BYTES"
    const val KEY_MAX_CONNECTIONS = "OCH_RELAY_PUBLIC_MAX_CONNECTIONS"
    const val KEY_RATE_LIMIT = "OCH_RELAY_PUBLIC_RATE_LIMIT"

    val RELAY_KEYS: List<String> = listOf(
        KEY_TYPE, KEY_URL, KEY_CREDENTIAL_ENV, KEY_QUOTA_BYTES, KEY_MAX_CONNECTIONS, KEY_RATE_LIMIT,
    )

    /** 「明文转发」类取值一律拒绝——中继只承载端到端加密流量（规格 770 / 1954）。 */
    private val PLAINTEXT_TOKENS = listOf("plain", "raw", "clear", "明文", "明文转发")

    fun parse(env: Map<String, String>): RelayEndpointConfig {
        val rawType = env[KEY_TYPE]?.trim().orEmpty()
        if (rawType.isEmpty()) {
            // 合法降级：其余中继键只作提示，不构成错误（运维可能只改回了一半）
            val ignored = RELAY_KEYS.drop(1).filter { !env[it].isNullOrBlank() }
            return RelayEndpointConfig.Disabled(ignored)
        }

        val type = RelayType.ofWire(rawType) ?: run {
            val lower = rawType.lowercase()
            val plaintext = PLAINTEXT_TOKENS.any { lower.contains(it) }
            throw RelayConfigException(
                "OCH-1007",
                if (plaintext) {
                    "拒绝启用「明文转发」类中继类型（${rawType}）：中继不得读取业务明文；可用值 ${RelayType.knownValues}"
                } else {
                    "未登记的中继类型：$rawType；可用值 ${RelayType.knownValues}"
                },
            )
        }

        val url = env[KEY_URL]?.trim().orEmpty()
        if (url.isEmpty()) {
            throw RelayConfigException("OCH-1007", "已启用中继类型 $rawType 但 $KEY_URL 缺失（地址是可达别名，启用后必填）")
        }
        if (!isValidRelayUrl(url)) {
            throw RelayConfigException("OCH-1007", "$KEY_URL 不是完整的 URL（须含 scheme://host）：$url")
        }

        val credentialEnvName = env[KEY_CREDENTIAL_ENV]?.trim()?.takeIf { it.isNotEmpty() }
        val credential = credentialEnvName?.let { name -> env[name]?.trim()?.takeIf { it.isNotEmpty() } }
        if (type.requiresCredential && credentialEnvName == null) {
            throw RelayConfigException(
                "OCH-1007",
                "$KEY_CREDENTIAL_ENV 缺失：$rawType 属公共中继，必须有注册 / 邀请机制（凭证变量名必填）",
            )
        }
        if (credentialEnvName != null && credential == null) {
            throw RelayConfigException(
                "OCH-1007",
                "$KEY_CREDENTIAL_ENV 指向的环境变量 $credentialEnvName 不存在或为空（本项只存变量名，禁止明文写凭证）",
            )
        }

        val quota = when (type) {
            RelayType.OFFICIAL_PUBLIC -> RelayPublicQuota(
                quotaBytes = positive(env, KEY_QUOTA_BYTES),
                maxConnections = positiveInt(env, KEY_MAX_CONNECTIONS),
                rateLimitPerWindow = positiveInt(env, KEY_RATE_LIMIT),
            )
            else -> null
        }

        return RelayEndpointConfig.Enabled(
            type = type,
            relayUrl = url,
            credentialEnvName = credentialEnvName,
            credential = credential,
            publicQuota = quota,
        )
    }

    /**
     * 必须为正整数且落在 Int 可表示范围（D-A-391）：`positive` 返回 Long，直接 `.toInt()`
     * 会让超界值静默截断（4294967296 → 0、4294967297 → 1），额度上限被悄悄改写。
     */
    private fun positiveInt(env: Map<String, String>, key: String): Int {
        val value = positive(env, key)
        if (value > Int.MAX_VALUE) {
            throw RelayConfigException(
                "OCH-1007",
                "$key 超出可表示范围（最大 ${Int.MAX_VALUE}），实际为「$value」",
            )
        }
        return value.toInt()
    }

    private fun positive(env: Map<String, String>, key: String): Long {
        val raw = env[key]?.trim().orEmpty()
        if (raw.isEmpty()) {
            throw RelayConfigException(
                "OCH-1007",
                "启用官方公共中继时 $key 必填（规格 19.2 要求流量 / 连接数 / 速率三项上限齐备；禁止无限额度）",
            )
        }
        return raw.toLongOrNull()?.takeIf { it > 0 }
            ?: throw RelayConfigException("OCH-1007", "$key 必须为正整数（禁止无限额度），实际为「$raw」")
    }

    /**
     * 只做「是不是一个完整 URL」的形态校验，**不解析主机语义**。
     *
     * 刻意不把地址当成身份：AC-27 要求同一服务器身份换中继地址后身份不变，所以地址必须
     * 能在运行期随意更换（规格 1958「它只是可达别名」）。
     */
    internal fun isValidRelayUrl(value: String): Boolean {
        val scheme = RELAY_URL_SCHEMES.firstOrNull { value.startsWith(it + "://") } ?: return false
        return value.length > scheme.length + 3
    }

    private val RELAY_URL_SCHEMES = listOf("https", "http", "wss", "ws", "tcp")
}

/** 单行摘要（启动日志用；**绝不打印凭证值**，只打印变量名）。 */
fun RelayEndpointConfig.describe(): String = when (this) {
    is RelayEndpointConfig.Disabled -> "中继未启用（${RelayEndpointConfigParser.KEY_TYPE} 为空 = 合法降级）：仅同机 / 局域网可用，核心业务照常"
    is RelayEndpointConfig.Enabled -> buildString {
        append("中继已启用 type=${type.wire} url=$relayUrl ")
        append("credential_env=${credentialEnvName ?: "<无>"} ")
        append(
            "public_quota=" + (
                publicQuota?.let { "bytes=${it.quotaBytes} connections=${it.maxConnections} rate=${it.rateLimitPerWindow}/window" }
                    ?: "<自部署，不受公共额度约束>"
                ),
        )
    }
}
