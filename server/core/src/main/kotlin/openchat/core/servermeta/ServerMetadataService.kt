package openchat.core.servermeta

import openchat.contracts.model.CapabilityAdapter
import openchat.contracts.model.ClientDisplayConfig
import openchat.contracts.model.FederationStatus
import openchat.contracts.model.MediaLimits
import openchat.contracts.model.RelayEndpoint
import openchat.contracts.model.RegistrationPolicy
import openchat.contracts.model.ServerMetadata
import openchat.persistence.SqliteDatabase

/**
 * 服务器元信息领域服务（FG-01 / CT-01 / 规格 10.5、10.6 / 附录 C / T-P1-07）。
 *
 * 判据：
 * - 稳定身份只来自 M001 server_identity 单行（server_id / cert_fingerprint），不来自域名
 *   或中继地址（H13：地址只是可达别名）；身份行不存在或已退役即平台级错误（OCH-7005），
 *   元信息不可用，绝不降级返回假身份；
 * - 联邦能力首版恒为 false（H12 / AC-38：元信息显式声明联邦未启用，字段可机读）；
 *   [settings] 的 federationNoticeEnabled 来自 CFG-53（声明开关，不是联邦开关）；
 * - 注册政策（CFG-25 / 26 / 27）、媒体限制（CFG-11 / 12 / 32）、转写 / 推送适配器
 *   （CFG-13 / 45）与中继端点（CFG-47 / 48）全部由部署配置显式提供（[ServerMetadataSettings]，
 *   启动期校验在 server-jvm 配置装配层完成）；适配器 / 中继未配置时省略字段，不填假值；
 * - 元信息是公开面：不含账号列表、密钥、凭证或管理员信息（FG-01 边界）。
 */
class ServerMetadataService(
    private val db: SqliteDatabase,
    private val settings: ServerMetadataSettings,
    private val clientConfigProvider: () -> ClientDisplayConfig? = { null },
) {

    /** 读取本实例元信息（FG-01）；身份未初始化抛 [ServerIdentityUnavailableException]。 */
    fun metadata(): ServerMetadata {
        val identity = serverIdentity()
        return ServerMetadata(
            serverId = identity.serverId,
            displayName = settings.displayName,
            baseUrl = settings.baseUrl,
            certFingerprint = identity.certFingerprint,
            serverVersion = settings.serverVersion,
            contractVersion = settings.contractVersion,
            federation = FederationStatus(
                enabled = false, // 首版硬边界（10.6）：任何配置都不启用联邦
                disabledNoticeEnabled = settings.federationNoticeEnabled,
            ),
            registration = RegistrationPolicy(
                selfEnabled = settings.selfRegistrationEnabled,
                method = if (settings.selfRegistrationEnabled) settings.registrationMethod else null,
                dailyQuotaPerSource = if (settings.selfRegistrationEnabled) settings.registrationDailyQuota else null,
            ),
            media = MediaLimits(
                maxFileBytes = settings.mediaMaxFileBytes,
                maxVoiceSeconds = settings.mediaMaxVoiceSeconds,
                storageBytesPerAccount = settings.storageBytesPerAccount,
            ),
            transcription = settings.transcribeAdapter?.let { CapabilityAdapter(adapter = it) },
            push = settings.pushAdapter?.let { CapabilityAdapter(adapter = it) },
            relay = settings.relayType?.let { type ->
                RelayEndpoint(relayType = type, url = requireNotNull(settings.relayUrl) {
                    "CFG-47 中继类型已启用而 CFG-48 中继地址缺失（启动期配置校验应已拦截）"
                })
            },
            clientConfig = clientConfigProvider(),
        )
    }

    data class Identity(val serverId: String, val certFingerprint: String)

    /** M001 单行身份；未初始化 / 已退役都是平台级错误（OCH-7005），元信息不可用。 */
    private fun serverIdentity(): Identity {
        db.connection.prepareStatement(
            "SELECT server_id, cert_fingerprint, status FROM server_identity WHERE id = 1",
        ).use { statement ->
            statement.executeQuery().use { rs ->
                if (!rs.next()) {
                    throw ServerIdentityUnavailableException("服务器身份未初始化（M001 server_identity 无行）")
                }
                val status = rs.getString(3)
                if (status != "active") {
                    throw ServerIdentityUnavailableException("服务器身份已退役（status=$status），元信息不可用")
                }
                return Identity(serverId = rs.getString(1), certFingerprint = rs.getString(2))
            }
        }
    }
}

/** 元信息设置：全部来自部署配置（启动期装配），可空项表示「未配置，字段省略」。 */
data class ServerMetadataSettings(
    val baseUrl: String,
    val displayName: String,
    val serverVersion: String,
    val contractVersion: String,
    val federationNoticeEnabled: Boolean,
    val selfRegistrationEnabled: Boolean,
    val registrationMethod: String?,
    val registrationDailyQuota: Long?,
    val mediaMaxFileBytes: Long,
    val mediaMaxVoiceSeconds: Long,
    val storageBytesPerAccount: Long,
    val transcribeAdapter: String?,
    val pushAdapter: String?,
    val relayType: String?,
    val relayUrl: String?,
)

/** 服务器身份不可用（OCH-7005：平台错误，元信息无法回答，不降级；重试无法恢复）。 */
class ServerIdentityUnavailableException(message: String) : RuntimeException(message) {
    val errorCode: openchat.contracts.error.OchErrorCode =
        openchat.contracts.error.OchErrorCode.OCH_7005
}
