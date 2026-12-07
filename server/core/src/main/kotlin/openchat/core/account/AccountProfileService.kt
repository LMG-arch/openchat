package openchat.core.account

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import openchat.contracts.OpenchatJson
import openchat.contracts.event.EventType
import openchat.contracts.model.Source
import openchat.core.event.EventService
import openchat.core.infra.wire
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import java.sql.SQLException
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * 账号资料领域服务（规格 11：仅账号自身可改；每次变更记录 source）。
 *
 * - 每次变更 `profile_version` 单调递增（一致性判断）并刷新 `row_version`（并发控制）；
 * - `source`（app / agent / web / admin）与 `credential_id` 随每次变更登记（FR-ACC-013；
 *   CFG-34 关闭时 source 可空的要求在 API 层体现，领域层始终完整记录，审计不丢）。
 */
class AccountProfileService(private val db: SqliteDatabase) {

    private val accounts = AccountService(db)

    fun byId(accountId: String): AccountProfile {
        db.connection.prepareStatement(
            "SELECT account_id, display_name, avatar_media_id, signature, bio, " +
                "cover_media_id, gender, birthday, region, occupation, website, tags_json, " +
                "profile_version, source, credential_id, created_at, updated_at, row_version " +
                "FROM account_profile WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) throw AccountNotFoundException(accountId)
                return AccountProfile(
                    accountId = rs.getString("account_id"),
                    displayName = rs.getString("display_name"),
                    avatarMediaId = rs.getString("avatar_media_id"),
                    signature = rs.getString("signature"),
                    bio = rs.getString("bio"),
                    profileVersion = rs.getLong("profile_version"),
                    source = rs.getString("source"),
                    credentialId = rs.getString("credential_id"),
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                    coverMediaId = rs.getString("cover_media_id"),
                    gender = rs.getString("gender"),
                    birthday = rs.getString("birthday"),
                    region = rs.getString("region"),
                    occupation = rs.getString("occupation"),
                    website = rs.getString("website"),
                    tags = decodeTagsJson(rs.getString("tags_json")),
                )
            }
        }
    }

    /** 读取账号对应的登录用户名（人类账号返回注册登录名，AI 账号无密码凭证返回 null，CHG-031）。 */
    fun usernameOf(accountId: String): String? =
        db.connection.prepareStatement(
            "SELECT username FROM password_credential WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString("username") else null
            }
        }

    /** 读取从 "01" 开始按创建顺序递增的账号展示短号（基于 SQLite account.rowid，底层主键仍为 UUID v7，CHG-033）。 */
    fun accountNoOf(accountId: String): String? =
        db.connection.prepareStatement(
            "SELECT rowid FROM account WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                if (rs.next()) formatAccountNo(rs.getLong(1)) else null
            }
        }

    /** 将纯数字账号短号（如 "01" / "1" / "02"）反查为本服真实 UUID v7；非纯数字或不存在返回 null。 */
    fun resolveAccountIdByNo(rawAccountNo: String): String? {
        val trimmed = rawAccountNo.trim()
        if (!SHORT_NO_REGEX.matches(trimmed)) return null
        val seq = trimmed.toLongOrNull() ?: return null
        if (seq <= 0L) return null
        return db.connection.prepareStatement(
            "SELECT account_id FROM account WHERE rowid = ?",
        ).use { statement ->
            statement.setLong(1, seq)
            statement.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1) else null
            }
        }
    }

    /** 对外可见在线态（严格遵守 FR-STS-002：仅 online 返回 true，offline 与 invisible 均返回 false 且不可区分）。 */
    fun publicOnlineOf(accountId: String): Boolean =
        db.connection.prepareStatement(
            "SELECT presence_state FROM account_presence WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                rs.next() && rs.getString(1) == "online"
            }
        }

    companion object {
        private val SHORT_NO_REGEX = Regex("^\\d{1,12}$")
        private val ALLOWED_GENDERS = setOf("unspecified", "male", "female", "other")
        private val MIN_BIRTHDAY = LocalDate.of(1900, 1, 1)
        private val TAG_LIST_SERIALIZER = ListSerializer(String.serializer())

        fun formatAccountNo(seq: Long): String = seq.toString().padStart(2, '0')
    }

    private fun decodeTagsJson(raw: String?): List<String>? {
        if (raw.isNullOrBlank()) return null
        return runCatching { OpenchatJson.decodeFromString(TAG_LIST_SERIALIZER, raw) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun normalizeBoundedText(raw: String?, fieldName: String, maxLen: Int): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > maxLen) {
            throw AccountFieldException("$fieldName 长度不能超过 $maxLen 个字符（OCH-1007）")
        }
        return trimmed
    }

    private fun normalizeGender(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim().lowercase()
        if (trimmed.isEmpty()) return null
        if (trimmed !in ALLOWED_GENDERS) {
            throw AccountFieldException("gender 取值非法（OCH-1007）: $raw")
        }
        return trimmed
    }

    private fun normalizeBirthday(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val parsed = runCatching { LocalDate.parse(trimmed) }.getOrElse {
            throw AccountFieldException("birthday 日期格式或日历日非法（OCH-1007）: $raw")
        }
        val today = LocalDate.now(ZoneOffset.UTC)
        if (parsed.isBefore(MIN_BIRTHDAY) || parsed.isAfter(today)) {
            throw AccountFieldException("birthday 超出合理出生日期范围（OCH-1007）: $raw")
        }
        return parsed.toString()
    }

    private fun normalizeWebsite(raw: String?): String? {
        val clean = normalizeBoundedText(raw, "website", 200) ?: return null
        val lower = clean.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            throw AccountFieldException("website 仅允许 http:// 或 https:// 协议（OCH-1007）")
        }
        return clean
    }

    private fun normalizeTags(raw: List<String>?): List<String>? {
        if (raw == null) return null
        val deduped = linkedSetOf<String>()
        for (item in raw) {
            val clean = item.trim()
            if (clean.isEmpty()) continue
            if (clean.length > 16) {
                throw AccountFieldException("tags 单项长度不能超过 16 个字符（OCH-1007）")
            }
            deduped.add(clean)
            if (deduped.size > 6) {
                throw AccountFieldException("tags 最多允许 6 个兴趣标签（OCH-1007）")
            }
        }
        return deduped.toList().takeIf { it.isNotEmpty() }
    }

    private fun <T> resolvePatch(patch: ProfileFieldPatch<T>, legacyValue: T?, currentValue: T?): T? =
        when (patch) {
            is ProfileFieldPatch.Set -> patch.value
            ProfileFieldPatch.Unchanged -> legacyValue ?: currentValue
        }

    /**
     * 更新资料（全字段替换，未提供的字段按请求语义处理由 API 层决定）。
     * [expectedRowVersion] 非空时执行乐观并发校验：不匹配即 [ProfileVersionConflictException]。
     */
    fun update(
        accountId: String,
        displayName: String? = null,
        avatarMediaId: String? = null,
        signature: String? = null,
        bio: String? = null,
        source: String,
        credentialId: String?,
        expectedRowVersion: Long? = null,
        now: String = UtcClock.now(),
    ): AccountProfile {
        if (source !in AccountService.SOURCE_ENUM) {
            throw AccountFieldException("source 取值非法（契约登记枚举）: $source")
        }
        displayName?.let { if (it.isBlank()) throw AccountFieldException("display_name 不能为空（OCH-1007）") }
        val current = byId(accountId)
        if (expectedRowVersion != null && expectedRowVersion != current.rowVersion) {
            throw ProfileVersionConflictException(
                "资料并发冲突：期望 row_version=$expectedRowVersion，实际=${current.rowVersion}")
        }
        val connection = db.connection
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            connection.prepareStatement(
                "UPDATE account_profile SET " +
                    "display_name = ?, avatar_media_id = ?, signature = ?, bio = ?, " +
                    "profile_version = profile_version + 1, source = ?, credential_id = ?, " +
                    "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
            ).use { statement ->
                statement.setString(1, displayName ?: current.displayName)
                statement.setString(2, avatarMediaId ?: current.avatarMediaId)
                statement.setString(3, signature ?: current.signature)
                statement.setString(4, bio ?: current.bio)
                statement.setString(5, source)
                statement.setString(6, credentialId)
                statement.setString(7, now)
                statement.setString(8, accountId)
                statement.executeUpdate()
            }
            connection.commit()
        } catch (exc: SQLException) {
            connection.rollback()
            throw exc
        } finally {
            connection.autoCommit = previousAutoCommit
        }
        return byId(accountId)
    }

    /**
     * 写管线内的资料更新（KI-007）：与 `account.profile_updated` 事件**同事务**提交，
     * 序号继承本次写的 server_seq（同 D-A-044 事件与业务写同事务口径）。
     *
     * 字段语义与 [update] 一致（未提供保持原值），差异只在事务与事件：
     * - 调用方（路由层）已把未提供的字段归一为「不改」，此处不做二次猜测；
     * - 事件接收面 = 账号自身（资料是账号级事实，向他人广播属未登记可见性面，D-A-110）；
     * - 事件类型为既有登记（events.yaml 14 行），本方法为该事件的唯一生产者。
     */
    fun updateInWrite(
        connection: java.sql.Connection,
        accountId: String,
        displayName: String? = null,
        avatarMediaId: String? = null,
        signature: String? = null,
        bio: String? = null,
        source: Source,
        credentialId: String?,
        expectedRowVersion: Long? = null,
        writeServerSeq: Long,
        traceId: String,
        now: String,
        avatarPatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        signaturePatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        bioPatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        coverMediaPatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        genderPatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        birthdayPatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        regionPatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        occupationPatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        websitePatch: ProfileFieldPatch<String> = ProfileFieldPatch.Unchanged,
        tagsPatch: ProfileFieldPatch<List<String>> = ProfileFieldPatch.Unchanged,
    ): AccountProfile {
        displayName?.let { if (it.isBlank()) throw AccountFieldException("display_name 不能为空（OCH-1007）") }
        val current = byId(accountId)
        if (expectedRowVersion != null && expectedRowVersion != current.rowVersion) {
            throw ProfileVersionConflictException(
                "资料并发冲突：期望 row_version=$expectedRowVersion，实际=${current.rowVersion}")
        }
        val nextAvatar = resolvePatch(avatarPatch, avatarMediaId, current.avatarMediaId)
        val nextSignature = resolvePatch(signaturePatch, signature, current.signature)
        val nextBio = resolvePatch(bioPatch, bio, current.bio)
        val nextCover = resolvePatch(coverMediaPatch, null, current.coverMediaId)
        val nextGender = when (genderPatch) {
            is ProfileFieldPatch.Set -> normalizeGender(genderPatch.value)
            ProfileFieldPatch.Unchanged -> current.gender
        }
        val nextBirthday = when (birthdayPatch) {
            is ProfileFieldPatch.Set -> normalizeBirthday(birthdayPatch.value)
            ProfileFieldPatch.Unchanged -> current.birthday
        }
        val nextRegion = when (regionPatch) {
            is ProfileFieldPatch.Set -> normalizeBoundedText(regionPatch.value, "region", 64)
            ProfileFieldPatch.Unchanged -> current.region
        }
        val nextOccupation = when (occupationPatch) {
            is ProfileFieldPatch.Set -> normalizeBoundedText(occupationPatch.value, "occupation", 64)
            ProfileFieldPatch.Unchanged -> current.occupation
        }
        val nextWebsite = when (websitePatch) {
            is ProfileFieldPatch.Set -> normalizeWebsite(websitePatch.value)
            ProfileFieldPatch.Unchanged -> current.website
        }
        val nextTags = when (tagsPatch) {
            is ProfileFieldPatch.Set -> normalizeTags(tagsPatch.value)
            ProfileFieldPatch.Unchanged -> current.tags
        }
        val nextTagsJson = nextTags?.let { OpenchatJson.encodeToString(TAG_LIST_SERIALIZER, it) }

        connection.prepareStatement(
            "UPDATE account_profile SET " +
                "display_name = ?, avatar_media_id = ?, signature = ?, bio = ?, " +
                "cover_media_id = ?, gender = ?, birthday = ?, region = ?, occupation = ?, website = ?, tags_json = ?, " +
                "profile_version = profile_version + 1, source = ?, credential_id = ?, " +
                "updated_at = ?, row_version = row_version + 1 WHERE account_id = ?",
        ).use { statement ->
            statement.setString(1, displayName ?: current.displayName)
            statement.setString(2, nextAvatar)
            statement.setString(3, nextSignature)
            statement.setString(4, nextBio)
            statement.setString(5, nextCover)
            statement.setString(6, nextGender)
            statement.setString(7, nextBirthday)
            statement.setString(8, nextRegion)
            statement.setString(9, nextOccupation)
            statement.setString(10, nextWebsite)
            statement.setString(11, nextTagsJson)
            statement.setString(12, source.wire())
            statement.setString(13, credentialId)
            statement.setString(14, now)
            statement.setString(15, accountId)
            statement.executeUpdate()
        }
        val updated = byId(accountId)
        val payload = OpenchatJson.encodeToString(
            AccountProfileUpdatedPayload.serializer(),
            AccountProfileUpdatedPayload(
                accountId = accountId,
                profileVersion = updated.profileVersion,
                displayName = updated.displayName,
                avatarMediaId = updated.avatarMediaId,
                signature = updated.signature,
                bio = updated.bio,
                source = source.wire(),
                changedAt = updated.updatedAt,
            ),
        )
        EventService(db).append(
            connection = connection,
            type = EventType.ACCOUNT_PROFILE_UPDATED,
            actorAccountId = accountId,
            source = source,
            resourceType = "account",
            resourceId = accountId,
            recipientAccountIds = listOf(accountId),
            traceId = traceId,
            serverSeq = writeServerSeq,
            payload = payload,
            now = now,
        )
        return updated
    }
}

/**
 * `account.profile_updated` 载荷（KI-007；events.yaml 14 行既有登记，本批次起真实发射）。
 * 只含资料字段与来源，不含任何他人可读的身份扩展信息。
 */
@kotlinx.serialization.Serializable
data class AccountProfileUpdatedPayload(
    @kotlinx.serialization.SerialName("account_id")
    val accountId: String,
    @kotlinx.serialization.SerialName("profile_version")
    val profileVersion: Long,
    @kotlinx.serialization.SerialName("display_name")
    val displayName: String,
    @kotlinx.serialization.SerialName("avatar_media_id")
    val avatarMediaId: String?,
    @kotlinx.serialization.SerialName("signature")
    val signature: String?,
    @kotlinx.serialization.SerialName("bio")
    val bio: String?,
    @kotlinx.serialization.SerialName("source")
    val source: String,
    @kotlinx.serialization.SerialName("changed_at")
    val changedAt: String,
)
