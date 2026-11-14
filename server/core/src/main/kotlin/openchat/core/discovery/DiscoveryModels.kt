package openchat.core.discovery

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import openchat.contracts.error.OchErrorCode
import openchat.core.relation.AccountRef
import openchat.persistence.SqliteDatabase

/**
 * 发现领域模型（FR-CON-004 / 005 / 10.6 / T-P1-06）。
 *
 * 判据锚点：
 * - FR-CON-005：账号 ID 搜索、二维码、邀请码或邀请链接四种发现方式，首版不做推荐列表或公开广场；
 * - FR-CON-004：只按精确 ID 解析与查找，不提供枚举 / 模糊匹配（手册 2.6 同口径：未登记
 *   的过滤与模糊查询一律拒绝）；
 * - 10.6：邀请链接和二维码必须编码服务器来源与账号 ID，避免只凭相同账号名加到错误服务器；
 *   首版只解析本服务器账号；他服标识统一返回 OCH-3003，不降级为本地模糊匹配；
 * - 10.6 保留字段：二维码 / 邀请材料携带稳定服务器 ID 与证书指纹（未来联邦协商复用）；
 *   材料只携带连接信息与证书指纹，不携带任何口令或密钥（DoD：二维码不含长期管理员密码，
 *   由载荷字段集白名单结构性保证）。
 */

/** 账号邀请载荷（@Serializable，键序即属性序，逐字节可复现；字段集白名单见解析器）。 */
@Serializable
data class AccountInvitePayload(
    val type: String,
    @SerialName("server_id") val serverId: String,
    @SerialName("account_id") val accountId: String,
    @SerialName("cert_fingerprint") val certFingerprint: String,
    @SerialName("base_url") val baseUrl: String,
) {
    companion object {
        /** 账号邀请的 type 值（连接二维码材料另行编码，不共用本 type）。 */
        const val TYPE_ACCOUNT_INVITE = "account_invite"
    }
}

/**
 * 载荷编解码器：strict 解码（未知字段即拒绝，杜绝携带口令等未登记字段的材料——
 * 与 OpenchatJson 的 ignoreUnknownKeys 语义相反，这是刻意的：发现材料是安全敏感的
 * 机器可读凭证载体，不是前向兼容的 API 载荷）。
 */
object InviteMaterialCodec {

    private val strictJson = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    /** 编码为规范 JSON（二维码内容；键序固定便于逐字节复现）。 */
    fun encode(payload: AccountInvitePayload): String = strictJson.encodeToString(
        AccountInvitePayload.serializer(), payload)

    /** 解析 JSON 载荷：未知键 / 缺失键 / type 不符一律拒绝（OCH-1007 语义）。 */
    fun decode(content: String): AccountInvitePayload {
        val payload = try {
            strictJson.decodeFromString(AccountInvitePayload.serializer(), content.trim())
        } catch (exc: kotlinx.serialization.SerializationException) {
            throw InviteMaterialFormatException("二维码载荷不是合法的账号邀请对象（OCH-1007）")
        }
        if (payload.type != AccountInvitePayload.TYPE_ACCOUNT_INVITE) {
            throw InviteMaterialFormatException("二维码载荷 type 非法（OCH-1007）: ${payload.type}")
        }
        return payload
    }

    /** Base64URL 紧凑编码（邀请码）。 */
    fun encodeCode(payload: AccountInvitePayload): String =
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(encode(payload).toByteArray(Charsets.UTF_8))

    fun decodeCode(code: String): AccountInvitePayload = try {
        decode(String(java.util.Base64.getUrlDecoder().decode(code), Charsets.UTF_8))
    } catch (exc: IllegalArgumentException) {
        throw InviteMaterialFormatException("邀请码不是合法的 Base64URL（OCH-1007）")
    }

    /** 邀请链接 → 载荷（接受裸邀请码与 `<base>/invite/<code>` 两种形态）。 */
    fun decodeLinkOrCode(linkOrCode: String): AccountInvitePayload {
        val value = linkOrCode.trim()
        val marker = "/invite/"
        val code = if (value.contains(marker)) value.substringAfterLast(marker) else value
        if (code.isBlank() || code.contains('/') || code.contains('?')) {
            throw InviteMaterialFormatException("邀请链接形态非法（OCH-1007）")
        }
        return decodeCode(code)
    }

    fun inviteLink(payload: AccountInvitePayload): String =
        payload.baseUrl.trimEnd('/') + "/invite/" + encodeCode(payload)
}

/** 跨服标识解析（OCH-3003；与关系域同码同口径，H12）。 */
class DiscoveryCrossServerNotSupportedException(representation: String) :
    RuntimeException("跨服标识不支持（OCH-3003）：邀请材料携带其他服务器标识，首版只解析本服务器: $representation") {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3003
}

/** 材料格式非法（OCH-1007 语义：无法解析、字段缺失、字段集超出白名单）。 */
class InviteMaterialFormatException(message: String) : RuntimeException(message)

/** 目标账号不存在或不在可发现状态（首版无联邦：不模糊匹配、不枚举）。 */
class AccountNotDiscoverableException(message: String) : RuntimeException(message)

/** 解析结果：目标账号及其公开展示信息（FR-CON-001 / FR-CON-015：类型标识不改变能力）。 */
data class DiscoveredAccount(
    val accountId: String,
    val actorTypeWire: String,
    val displayName: String,
    val signature: String?,
    val avatarMediaId: String?,
)

/** 签发结果：三种表示一次产出（明文材料由持有者自行分发，服务端无状态）。 */
data class IssuedAccountInvite(
    /** JSON 载荷（二维码内容）。 */
    val qrContent: String,
    /** Base64URL 紧凑编码（邀请码）。 */
    val inviteCode: String,
    /** `<base_url>/invite/<code>`（HTTP 路由随 T-P2-09 契约登记后可用）。 */
    val inviteLink: String,
    val payload: AccountInvitePayload,
)

/** 关系域 [AccountRef.resolveLocal] 在发现域的包装（统一 OCH-3003 语义）。 */
fun resolveDiscoveryAccountId(db: SqliteDatabase, representation: String): String =
    AccountRef.resolveLocal(representation, AccountRef.localServerId(db), representation)
