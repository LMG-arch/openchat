package openchat.core.auth

import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Agent 凭证领域服务（规格 11 / FR-ACC-012—014 / FR-ACC-017 / H05—H07 / T-P1-03）。
 *
 * 判据与落实：
 * - H05：一份凭证显式绑定唯一账号；一个账号可有多份凭证；凭证 ID 与账号 ID 独立生成；
 * - H23：只存凭证值的 SHA-256 哈希，明文只在签发 / 轮换响应中出现一次；
 * - FR-ACC-012：签发、轮换（旧值立即失效）、吊销、过期；
 * - FR-ACC-014 / H07：停用（单个或全部）与吊销后立即广播失效事件——断 WebSocket、
 *   停 Webhook、拒绝新写；已完成的业务结果不回滚（本服务只改凭证状态，不触碰业务数据）；
 * - SEC-019：真人可查询本账号所有凭证的最近使用时间与来源；
 * - H08 / OCH-3005：管理员能力一律不可授予任何账号凭证。
 */
class AgentCredentialService(
    private val db: SqliteDatabase,
    private val invalidationBus: CredentialInvalidationBus = CredentialInvalidationBus(),
) {

    private val accounts = AccountService(db)
    private val random = SecureRandom()

    /**
     * 签发新凭证：返回明文令牌（只在本次响应出现）。
     *
     * [permissionSet] 为契约登记权限名清单中的子集；[maxPerAccount] 来自 CFG-30
     * （部署者必填，不允许在代码里写死兜底值），达到上限即拒绝。
     *
     * [ttlSeconds] 为必填参数（无默认值、不接受 null）：规格 11「凭证必须绑定唯一账号 ID、
     * 权限集合、来源标注和过期时间」要求每份凭证都有过期时间，附录 I 未登记凭证有效期变量，
     * 因此有效期只能由调用方显式决定——代码既不写死兜底数值，也不允许签出永不过期的凭证。
     */
    fun issue(
        accountId: String,
        permissionSet: List<String> = DEFAULT_PERMISSION_SET,
        source: String = "app",
        maxPerAccount: Int,
        ttlSeconds: Long,
        now: String = UtcClock.now(),
    ): IssuedAgentCredential {
        require(maxPerAccount > 0) { "CFG-30 OCH_CREDENTIAL_MAX_PER_ACCOUNT 必须为正整数: $maxPerAccount" }
        require(source in AccountService.SOURCE_ENUM) { "source 取值非法（契约登记枚举）: $source" }
        // 有效期必须为正整数：附录 I 未登记凭证有效期变量，代码不得自造兜底数值；
        // 规格 11 要求凭证必须带过期时间，因此不接受「不过期」凭证。
        require(ttlSeconds > 0) {
            "凭证有效期必须为正整数（规格 11 要求凭证必须带过期时间，禁止 0 或负数）: $ttlSeconds"
        }
        val account = accounts.byId(accountId)
        if (account.status != AccountStatus.ACTIVE) {
            // 注销中（冷却）与已注销都不得签发新凭证：冷却期签发的新凭证会绕过
            // 「凭证全部吊销」的注销判据（FR-STS-004 / 13.7），属凭证泄露口径的失控面。
            throw CredentialDeactivatedException(
                "账号状态为 ${account.status.wire}，拒绝签发新凭证（FR-STS-004 注销期凭证全部吊销）: $accountId")
        }
        requireAccountNotBanned(db, accountId)
        requirePermissions(permissionSet)
        val active = listForAccount(accountId).count { it.isActive }
        if (active >= maxPerAccount) throw CredentialLimitExceededException(accountId, maxPerAccount)

        val credentialId = UuidV7.generate()
        val token = newToken()
        val expiresAt = DeviceSessionService.plusSeconds(now, ttlSeconds)
        db.connection.prepareStatement(
            "INSERT INTO agent_credential (credential_id, account_id, permission_set, source, " +
                "token_hash, expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        ).use { statement ->
            statement.setString(1, credentialId)
            statement.setString(2, accountId)
            statement.setString(3, permissionsToJson(permissionSet))
            statement.setString(4, source)
            statement.setString(5, sha256Hex(token))
            statement.setString(6, expiresAt)
            statement.setString(7, now)
            statement.setString(8, now)
            statement.executeUpdate()
        }
        return IssuedAgentCredential(credential = byId(credentialId), token = token)
    }

    /**
     * 轮换凭证值（FR-ACC-012）：同一 credential_id、绑定关系与权限集合不变，
     * 只换凭证值并把上一次的值记为 [previous_token_hash]；旧值立即失效并判定
     * OCH-2004「轮换后旧值失效」，同时广播失效事件（H07：轮换后旧连接不得继续写）。
     */
    fun rotate(credentialId: String, now: String = UtcClock.now()): IssuedAgentCredential {
        val current = byId(credentialId)
        if (current.isRevoked) throw CredentialRevokedException(credentialId)
        if (current.isDisabled) throw CredentialDeactivatedException("凭证已停用，无法轮换: $credentialId")
        requireAccountNotBanned(db, current.accountId)
        val token = newToken()
        db.connection.prepareStatement(
            "UPDATE agent_credential SET token_hash = ?, previous_token_hash = token_hash, " +
                "last_used_at = NULL, updated_at = ?, row_version = row_version + 1 " +
                "WHERE credential_id = ?",
        ).use { statement ->
            statement.setString(1, sha256Hex(token))
            statement.setString(2, now)
            statement.setString(3, credentialId)
            statement.executeUpdate()
        }
        publishInvalidation(current.accountId, credentialId, CredentialInvalidationReason.ROTATED, now)
        return IssuedAgentCredential(credential = byId(credentialId), token = token)
    }

    /**
     * 校验凭证值并返回绑定凭证（认证中间件唯一入口）。
     *
     * 判定顺序：不存在 → OCH-2001；已吊销 → OCH-2003（两态并存时吊销优先）；
     * 已停用 / 轮换后旧值 → OCH-2004；已过期 → OCH-2002。校验通过即刷新最近使用时间。
     */
    fun verify(token: String, now: String = UtcClock.now()): AgentCredential {
        if (token.isBlank()) throw InvalidCredentialsException("凭证值为空")
        val hash = sha256Hex(token)
        val row = findByColumn("token_hash", hash)
        if (row != null) {
            if (row.isRevoked) throw CredentialRevokedException(row.credentialId)
            if (row.isDisabled) throw CredentialDeactivatedException("凭证已停用: ${row.credentialId}")
            // 规格要求凭证必须带过期时间：签发入口强制写入 expires_at，出现空值只能是绕过
            // 签发入口的手改 / 导入数据，按已过期拒绝（fail closed，不放过永不过期凭证）。
            val expiresAt = row.expiresAt ?: throw CredentialExpiredException(row.credentialId)
            if (now > expiresAt) throw CredentialExpiredException(row.credentialId)
            requireAccountNotBanned(db, row.accountId)
            touchLastUsed(row.credentialId, now)
            return byId(row.credentialId)
        }
        // 轮换前值：识别为「旧值失效」而不是「未知凭证」，不泄露轮换代数
        val rotated = findByColumn("previous_token_hash", hash)
        if (rotated != null) {
            if (rotated.isRevoked) throw CredentialRevokedException(rotated.credentialId)
            throw CredentialDeactivatedException(
                "凭证已轮换，旧值失效，请使用新凭证: ${rotated.credentialId}")
        }
        throw InvalidCredentialsException("凭证无效")
    }

    /**
     * 权限校验（H05 / H08）：凭证必须属于 [accountId]，且权限集合包含所需权限。
     * 任何账号凭证都不得获得管理员能力（OCH-3005）。
     */
    fun requirePermission(credential: AgentCredential, accountId: String, permission: String) {
        if (credential.accountId != accountId) {
            throw CredentialScopeException(
                "凭证 ${credential.credentialId} 绑定账号 ${credential.accountId}，不得访问账号 $accountId 的资源（H05）")
        }
        if (isAdminCapability(permission)) {
            throw CredentialScopeException("管理员能力不得授予任何账号凭证（H08）: $permission")
        }
        if (permission !in credential.permissionSet) {
            throw CredentialScopeException(
                "凭证 ${credential.credentialId} 权限集合不含所需权限: $permission")
        }
    }

    /** 吊销单份凭证（H07）：幂等；已吊销返回现状，不重复广播。 */
    fun revoke(credentialId: String, now: String = UtcClock.now()): AgentCredential {
        val current = byId(credentialId)
        if (current.isRevoked) return current
        db.connection.prepareStatement(
            "UPDATE agent_credential SET revoked_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE credential_id = ?",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, credentialId)
            statement.executeUpdate()
        }
        publishInvalidation(current.accountId, credentialId, CredentialInvalidationReason.REVOKED, now)
        return byId(credentialId)
    }

    /** 停用单份凭证（FR-ACC-014 / SEC-019）：幂等；已吊销的凭证不改为停用（吊销优先）。 */
    fun disable(credentialId: String, now: String = UtcClock.now()): AgentCredential {
        val current = byId(credentialId)
        if (current.isRevoked || current.isDisabled) return current
        db.connection.prepareStatement(
            "UPDATE agent_credential SET disabled_at = ?, updated_at = ?, " +
                "row_version = row_version + 1 WHERE credential_id = ?",
        ).use { statement ->
            statement.setString(1, now)
            statement.setString(2, now)
            statement.setString(3, credentialId)
            statement.executeUpdate()
        }
        publishInvalidation(current.accountId, credentialId, CredentialInvalidationReason.DEACTIVATED, now)
        return byId(credentialId)
    }

    /**
     * 一键停用账号全部 Agent 凭证（FR-ACC-014 / SEC-019）：返回本次新停用的份数。
     * 逐份广播失效事件，保证每份凭证对应的 WebSocket / Webhook 都被断开。
     */
    fun disableAllForAccount(accountId: String, now: String = UtcClock.now()): Int {
        val targets = listForAccount(accountId).filter { it.isActive }
        for (target in targets) disable(target.credentialId, now)
        return targets.size
    }

    /** 一键吊销账号全部 Agent 凭证（注销流程 / 管理员处置使用，T-P6-07 复用）。 */
    fun revokeAllForAccount(accountId: String, now: String = UtcClock.now()): Int {
        val targets = listForAccount(accountId).filter { it.isRevoked.not() }
        for (target in targets) revoke(target.credentialId, now)
        return targets.size
    }

    /**
     * 账号全部凭证清单（SEC-019 凭证页）：含来源、最近使用时间与状态；不含令牌哈希。
     * 按创建时间升序，凭证 ID 作为次序稳定键。
     */
    fun listForAccount(accountId: String): List<AgentCredential> {
        val out = mutableListOf<AgentCredential>()
        db.connection.prepareStatement(
            "$SELECT_COLUMNS FROM agent_credential WHERE account_id = ? ORDER BY created_at, credential_id",
        ).use { statement ->
            statement.setString(1, accountId)
            statement.executeQuery().use { rs ->
                while (rs.next()) out.add(mapRow(rs))
            }
        }
        return out
    }

    fun byId(credentialId: String): AgentCredential {
        val found = findByColumn("credential_id", credentialId)
            ?: throw CredentialNotFoundException(credentialId)
        return found
    }

    private fun touchLastUsed(credentialId: String, now: String) {
        db.withConnectionLock { conn ->
            conn.prepareStatement(
                "UPDATE agent_credential SET last_used_at = ?, updated_at = ?, " +
                    "row_version = row_version + 1 WHERE credential_id = ?",
            ).use { statement ->
                statement.setString(1, now)
                statement.setString(2, now)
                statement.setString(3, credentialId)
                statement.executeUpdate()
            }
        }
    }

    private fun findByColumn(column: String, value: String): AgentCredential? {
        require(column in LOOKUP_COLUMNS) { "未登记的凭证查询列: $column" }
        return db.connection.prepareStatement(
            "$SELECT_COLUMNS FROM agent_credential WHERE $column = ?",
        ).use { statement ->
            statement.setString(1, value)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                mapRow(rs)
            }
        }
    }

    private fun publishInvalidation(
        accountId: String,
        credentialId: String,
        reason: CredentialInvalidationReason,
        now: String,
    ) {
        val invalidation = CredentialInvalidation(accountId, credentialId, reason, now)
        val failures = invalidationBus.publish(invalidation)
        if (failures.isNotEmpty()) {
            throw CredentialInvalidationPropagationException(invalidation, failures)
        }
    }

    private fun mapRow(rs: java.sql.ResultSet): AgentCredential = AgentCredential(
        credentialId = rs.getString("credential_id"),
        accountId = rs.getString("account_id"),
        permissionSet = permissionsFromJson(rs.getString("permission_set")),
        source = rs.getString("source"),
        expiresAt = rs.getString("expires_at"),
        revokedAt = rs.getString("revoked_at"),
        disabledAt = rs.getString("disabled_at"),
        lastUsedAt = rs.getString("last_used_at"),
        createdAt = rs.getString("created_at"),
        updatedAt = rs.getString("updated_at"),
        rowVersion = rs.getLong("row_version"),
    )

    /** 256 位不透明凭证值（Base64URL 无填充）；明文只在签发 / 轮换响应出现一次。 */
    private fun newToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        private const val TOKEN_BYTES = 32

        private const val SELECT_COLUMNS =
            "SELECT credential_id, account_id, permission_set, source, expires_at, revoked_at, " +
                "disabled_at, last_used_at, created_at, updated_at, row_version"

        private val LOOKUP_COLUMNS = setOf("credential_id", "token_hash", "previous_token_hash")

        /**
         * 凭证默认权限集合：凭证绑定账号后默认获得该账号的全部社交能力，账号类型不影响权限集合
         * （规格 10.12 / 第 8 节权限矩阵）。管理员能力不在集合内，且永远不会被授予（H08）。
         *
         * 命名与规格第 8 节权限矩阵「真人操作本账号 / Agent 操作绑定账号」列逐行一一对应，
         * 不自造矩阵之外的能力名（白名单硬门禁）；映射见 [PERMISSION_MATRIX_MAP]。
         */
        val DEFAULT_PERMISSION_SET: List<String> = listOf(
            "account.profile.write",     // 修改本账号头像 / 名称 / 签名 / 简介
            "account.moment.publish",    // 发布本账号动态
            "account.moment.delete",     // 删除本账号动态
            "relation.request",          // 发起 / 处理好友申请
            "message.send",              // 一对一私聊、群聊发言
            "group.manage",              // 创建 / 管理群
            "message.manage",            // 撤回 / 删除 / 搜索 / 引用 / 转发 / 已读
            "interaction.write",         // 点赞 / 评论 / 举报 / 屏蔽
            "conversation.history.read", // 查看会话与历史（仅绑定账号参与的会话）
            "credential.manage",         // 签发 / 轮换 / 停用本账号 Agent 凭证
            "presence.write",            // 切换在线 / 离线 / 隐身
            "account.deactivate",        // 注销本账号
        )

        /** 权限名 → 规格第 8 节权限矩阵动作行（可回溯依据，供文档与审计复核）。 */
        val PERMISSION_MATRIX_MAP: Map<String, String> = linkedMapOf(
            "account.profile.write" to "修改本账号头像 / 名称 / 签名 / 简介",
            "account.moment.publish" to "发布本账号动态",
            "account.moment.delete" to "删除本账号动态",
            "relation.request" to "发起 / 处理好友申请",
            "message.send" to "一对一私聊、群聊发言",
            "group.manage" to "创建 / 管理群",
            "message.manage" to "撤回 / 删除 / 搜索 / 引用 / 转发 / 已读",
            "interaction.write" to "点赞 / 评论 / 举报 / 屏蔽",
            "conversation.history.read" to "查看会话与历史",
            "credential.manage" to "签发 / 轮换 / 停用本账号 Agent 凭证",
            "presence.write" to "切换在线 / 离线 / 隐身",
            "account.deactivate" to "注销本账号",
        )

        /**
         * 矩阵最后一行的管理员专属动作（封禁账号 / 处置举报 / 备份恢复）：永不授予任何账号凭证。
         * 单独以整行文案登记，与规格第 8 节表格逐行对齐。
         */
        const val ADMIN_ONLY_MATRIX_ROW: String = "封禁账号 / 处置举报 / 备份恢复"

        /** 规格第 8 节矩阵中「不经凭证」的行（注册账号：签发凭证之后才谈凭证能力）。 */
        const val PRE_CREDENTIAL_MATRIX_ROW: String = "注册账号"

        /** 规格第 8 节权限矩阵的行数（不含表头），用于防止能力名漂移的整表核对。 */
        const val PERMISSION_MATRIX_ROW_COUNT: Int = 14

        /** 管理员能力前缀（OCH-3005：任何账号凭证一律不可达）。 */
        private val ADMIN_CAPABILITY_PREFIXES = listOf("admin.", "server.", "backup.", "relay.")

        fun isAdminCapability(permission: String): Boolean =
            ADMIN_CAPABILITY_PREFIXES.any { permission.startsWith(it) }

        /** 权限集合校验：非空、无重复、无管理员能力；管理员能力请求直接拒绝（OCH-3005）。 */
        fun requirePermissions(permissionSet: List<String>) {
            require(permissionSet.isNotEmpty()) { "凭证权限集合不能为空（规格 11：凭证携带权限集合）" }
            val duplicates = permissionSet.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            require(duplicates.isEmpty()) { "凭证权限集合含重复项: $duplicates" }
            for (permission in permissionSet) {
                require(permission.isNotBlank()) { "凭证权限名不能为空串" }
                if (isAdminCapability(permission)) {
                    throw CredentialScopeException(
                        "管理员能力不得写入任何账号凭证的权限集合（H08 / OCH-3005）: $permission")
                }
            }
        }

        /** 与迁移 CHECK json_type = 'array' 对齐的规范化 JSON 数组（自产自销，解析只认本格式）。 */
        fun permissionsToJson(permissionSet: List<String>): String =
            permissionSet.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

        fun permissionsFromJson(json: String): List<String> {
            val trimmed = json.trim()
            require(trimmed.startsWith("[") && trimmed.endsWith("]")) {
                "permission_set 不是 JSON 数组，拒绝读取（防手改）: $json"
            }
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (inner.isEmpty()) return emptyList()
            return inner.split(",").map { entry ->
                val value = entry.trim()
                require(value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    "permission_set 含非字符串元素，拒绝读取（防手改）: $json"
                }
                value.substring(1, value.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            }
        }

        fun sha256Hex(value: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
