package openchat.core.moment

import openchat.contracts.error.OchErrorCode
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock

/**
 * 受众范围类型（FR-MOM-012 / C17 / C19）：全部联系人 / 指定联系人 / 仅自己，
 * 默认全部联系人（默认值由接口装配层落实，领域层三态全显式）。
 */
enum class MomentAudienceScope(val wire: String) {
    ALL_CONTACTS("all_contacts"),
    SPECIFIED("specified"),
    SELF_ONLY("self_only"),
}

/** 发布 / 修改受众的受众规格（scope + 指定目标；非 specified 时目标必须为空）。 */
data class MomentAudienceSpec(
    val scope: MomentAudienceScope,
    val targetAccountIds: List<String> = emptyList(),
)

/**
 * 动态行（附录 11 Moment：动态 ID、作者账号、正文、可见性、状态、幂等 ID、版本、source）。
 * audienceVersion 为最新受众快照版本（FR-MOM-014，历史快照永不删除可追溯）。
 */
data class Moment(
    val momentId: String,
    val authorAccountId: String,
    val content: String,
    val audienceScope: String,
    val audienceVersion: Long,
    val status: String,
    val source: openchat.contracts.model.Source,
    val credentialId: String?,
    val createdAt: String,
    val updatedAt: String,
    val rowVersion: Long,
)

/** 受众快照行（附录 11 MomentAudience；target 为空串哨兵表示非 specified 范围行）。 */
data class MomentAudienceRow(
    val momentId: String,
    val snapshotVersion: Long,
    val scope: String,
    val targetAccountId: String,
    val createdAt: String,
)

/** 动态媒体引用行（附录 F 引用模型，图片顺序稳定 FR-MOM-009）。 */
data class MomentMediaRow(
    val momentId: String,
    val position: Int,
    val mediaId: String,
)

/** 评论行（附录 11 Comment；status 独立列，删除不覆盖原文）。 */
data class MomentComment(
    val commentId: String,
    val momentId: String,
    val authorAccountId: String,
    val content: String,
    val status: String,
    val source: openchat.contracts.model.Source,
    val credentialId: String?,
    val createdAt: String,
    val updatedAt: String,
)

/** 点赞行（附录 11 Like，PK (moment_id, account_id) 天然唯一）。 */
data class MomentLikeRow(
    val momentId: String,
    val accountId: String,
    val source: openchat.contracts.model.Source,
    val credentialId: String?,
    val createdAt: String,
)

/** 草稿行（附录 11 Draft：所有者账号、类型、正文、媒体、更新时间；按（所有者, 类型）一行）。 */
data class MomentDraft(
    val ownerAccountId: String,
    val draftType: String,
    val content: String,
    val mediaIds: List<String>,
    val updatedAt: String,
)

/**
 * 动态限制（CFG-36 单条最大字数 / CFG-37 单条最大图片数，19.2 冻结值 2,000 字 / 9 张，
 * 部署者可按第 19 节配置调整；启动期装配注入，core 不读 jvm 配置）。
 */
data class MomentServiceLimits(
    val maxChars: Int,
    val maxImages: Int,
)

// ---------- 领域异常（错误码全部既有登记，不发明新码） ----------

/** 动态字段超限 / 空动态 / 草稿字段不合法（OCH-1007：字段值超限或类型不符，FR-MOM-001 / 003）。 */
class MomentFieldException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1007
}

/** 受众无效（OCH-1003：范围类型或目标账号不满足契约约束，目标必须为本实例账号）。 */
class MomentAudienceException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_1003
}

/**
 * 动态按最新受众快照不可见（OCH-3002：逐次鉴权不通过，H18；对外部观察者返回 404
 * 不暴露存在性——errors.yaml 登记行）。读路径统一语义：不存在 / 已删除 / 非受众同形。
 */
class MomentNotVisibleException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3002
}

/** 非作者修改 / 删除动态或评论（OCH-3001：非本账号资源，FR-MOM-007 不冒用对方身份）。 */
class MomentAccessException(message: String) : RuntimeException(message) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_3001
}

/** 重复点赞 / 取消未点赞的赞（OCH-4001：幂等冲突，唯一约束拒绝重复业务结果）。 */
class MomentConflictException(message: String, cause: Throwable? = null) : RuntimeException(message, cause) {
    val errorCode: OchErrorCode = OchErrorCode.OCH_4001
}

/** 动态域共享守卫：账号引用解析为本实例账号（跨服标识 OCH-3003 明确拒绝，FR-CON-014）。 */
internal object MomentAccounts {
    fun resolveLocal(db: SqliteDatabase, input: String): String =
        openchat.core.relation.AccountRef.resolveLocal(
            input, openchat.core.relation.AccountRef.localServerId(db), input,
        )

    /** 目标账号必须存在（本地账号表核验；缺失即 OCH-1003 受众无效）。 */
    fun requireExisting(db: SqliteDatabase, accountId: String, representation: String) {
        db.connection.prepareStatement(
            "SELECT 1 FROM account WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) {
                    throw MomentAudienceException("受众目标账号不存在: $representation（OCH-1003）")
                }
            }
        }
    }
}

/** 动态域时间与字符计数（CFG-36 按 Unicode 字符计数，不是字节）。 */
internal object MomentText {
    fun charCount(content: String): Int = content.codePointCount(0, content.length)
    fun now(): String = UtcClock.now()
}
