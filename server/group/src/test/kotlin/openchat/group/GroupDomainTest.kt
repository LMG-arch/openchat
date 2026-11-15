package openchat.group

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.conversation.ConversationService
import openchat.core.conversation.GroupMembershipQuery
import openchat.core.relation.RelationService
import openchat.core.message.MessageService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 群与群成员领域测试（T-P6-01 / FR-GRP-001—003 / 006 / 008 / M028—M031 / H09 / AC-20 地基）。
 *
 * 判据锚点（计划书 7.5 T-P6-01 DoD：「`Conversation.type` 区分；无第二套消息逻辑」）：
 * - **Conversation.type 区分**：群会话在 `conversation` 行 type='group'，与 direct 行
 *   在同一张表、同一序号机制、同一消息服务；
 * - **无第二套消息逻辑**：群消息走 `MessageService.sendText`（与一对一同一个方法），
 *   撤回 / 删除 / 已读 / 搜索 / 引用 / 转发 / 媒体规则全部复用，没有任何群专属消息路径；
 * - **成员资格独立授权**（附录 F / FR-GRP-003）：只由 `group_member.status='active'`
 *   判定，绝不从会话行两列派生；
 * - **AC-20 地基**（FR-GRP-006）：被移除 / 已退出成员不在事件接收面与成员集合内；
 * - **FR-GRP-002**：成员上限与每账号群数上限由注入参数显式拒绝，不静默截断；
 * - **FR-GRP-008**：跨服成员邀请 OCH-1003 明确拒绝；
 * - **FR-GRP-007**：群内不设每条发言的次数上限、不设 AI 自动回复链阻断（真人与 AI 成员同一路径）。
 */
class GroupDomainTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T10:00:00.000Z"

    /** 19.2 基线口径；测试用较小上限验证边界拒绝。 */
    private val limits = GroupLimits(maxMembersPerGroup = 5, maxGroupsPerAccount = 3)

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "group-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, testServerId)
            statement.setString(2, t0)
            statement.setString(3, t0)
            statement.executeUpdate()
        }
        return db
    }

    @AfterEach
    fun cleanup() {
        dbs.forEach { it.close() }
        dbs.clear()
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun account(db: SqliteDatabase, name: String, actorType: ActorType = ActorType.HUMAN): String {
        seq += 1
        return AccountService(db).create(actorType, RegisterChannel.HUMAN, "$name$seq").accountId
    }

    private fun services(db: SqliteDatabase): Triple<GroupService, GroupMemberService, MessageService> =
        Triple(GroupService(db, limits), GroupMemberService(db, limits), MessageService(db))

    private fun createGroup(
        db: SqliteDatabase,
        groups: GroupService,
        creator: String,
        name: String = "测试群",
        members: List<String> = emptyList(),
    ): Group = db.transaction { connection ->
        groups.create(
            connection = connection,
            creatorAccountId = creator,
            name = name,
            initialMemberRefs = members,
            source = Source.APP,
            credentialId = null,
            now = t0,
        )
    }

    private fun eventRecipients(db: SqliteDatabase, type: String, resourceId: String): List<String> =
        db.connection.prepareStatement(
            "SELECT DISTINCT recipient_account_id FROM event WHERE event_type = ? AND resource_id = ? " +
                "ORDER BY recipient_account_id",
        ).use { statement ->
            statement.setString(1, type)
            statement.setString(2, resourceId)
            statement.executeQuery().use { rs ->
                val out = mutableListOf<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }

    // ---------- 1. Conversation.type 区分 + 群资料与成员记录（FR-GRP-001 / 003） ----------

    @Test
    fun `group conversation is typed group in the shared conversation table with owner membership`() {
        openDb().use { db ->
            val (groups, membersService, _) = services(db)
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val chat = account(db, "chat", ActorType.AI)

            val group = createGroup(db, groups, alice, "研发群", listOf(bob, chat))

            // 同一个 conversation 表、type='group'（FR-MSG-020 三形态共用），direct 语义不受影响
            ConversationService(db).byId(group.conversationId).type shouldBe "group"
            // 群资料（FR-GRP-003）：名称 / 创建者 / 状态 / 最后消息序号
            group.name shouldBe "研发群"
            group.createdBy shouldBe alice
            group.status shouldBe GroupStatus.ACTIVE
            group.lastSeq shouldBe null
            group.activeMemberCount shouldBe 3
            // 成员角色 + 加入记录（FR-GRP-003）：创建者 owner，其余 member
            membersService.findBy(group.conversationId, alice)!!.role shouldBe GroupRole.OWNER
            membersService.findBy(group.conversationId, bob)!!.role shouldBe GroupRole.MEMBER
            membersService.activeMembers(group.conversationId).map { it.role }
                .sortedBy { it.wire } shouldContainExactly listOf(GroupRole.MEMBER, GroupRole.MEMBER, GroupRole.OWNER)
            // 真人与 AI 成员同一行结构、同一判定（FR-GRP-001 / FR-GRP-007 无主体类型分支）
            membersService.findBy(group.conversationId, chat)!!.active shouldBe true
            // 群创建事件接收面 = 有效成员全集
            eventRecipients(db, "conversation.group_created", group.conversationId) shouldContainExactly
                listOf(alice, bob, chat).sorted()
        }
    }

    // ---------- 2. 成员资格独立授权：只认 active（附录 F / FR-GRP-003） ----------

    @Test
    fun `membership is authorized by the independent table and never by conversation pair columns`() {
        openDb().use { db ->
            val (groups, membersService, _) = services(db)
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val carol = account(db, "carol")
            val group = createGroup(db, groups, alice, "授权群", listOf(bob, carol))
            val conversations = ConversationService(db)

            // 会话行两列填创建者（M028 头注：不承载成员语义）
            val row = conversations.byId(group.conversationId)
            (row.accountAId == alice && row.accountBId == alice) shouldBe true
            // 成员判定：bob / carol 是成员（不是会话行的两列也能判定）
            conversations.isMember(group.conversationId, bob) shouldBe true
            conversations.isMember(group.conversationId, carol) shouldBe true
            conversations.isMember(group.conversationId, alice) shouldBe true
            // 非成员：会话行两列（alice）之外的非成员不得因「等于某列」而通过
            val outsider = account(db, "outsider")
            conversations.isMember(group.conversationId, outsider) shouldBe false
            shouldThrow<openchat.core.conversation.ConversationNotMemberException> {
                conversations.requireMember(group.conversationId, outsider)
            }.errorCode shouldBe OchErrorCode.OCH_3001

            // 直接把 outsider 写成 active 行后立即成为成员（唯一事实源就是这张表）
            db.transaction { connection ->
                membersService.invite(
                    connection = connection,
                    conversationId = group.conversationId,
                    inviterAccountId = alice,
                    inviteeRef = outsider,
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            conversations.isMember(group.conversationId, outsider) shouldBe true
        }
    }

    // ---------- 3. 移除 / 退出立即停止新群消息投递（AC-20 地基 / FR-GRP-006） ----------

    @Test
    fun `removed and left members immediately stop receiving new group message events`() {
        openDb().use { db ->
            val (groups, membersService, messages) = services(db)
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val carol = account(db, "carol")
            val group = createGroup(db, groups, alice, "投递群", listOf(bob, carol))

            fun send(label: String, sender: String): String = db.transaction { connection ->
                messages.sendText(
                    connection = connection,
                    conversationId = group.conversationId,
                    senderAccountId = sender,
                    content = "群消息 $label",
                    // 群消息与一对一共用同一全局序号分配器（计划书 4.1 单序号事实源）
                    serverSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, t0),
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                ).messageId
            }

            // 移除 carol：之后的新群消息事件接收面不含 carol（AC-20）
            db.transaction { connection ->
                membersService.remove(
                    connection = connection,
                    conversationId = group.conversationId,
                    operatorAccountId = alice,
                    targetAccountId = carol,
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            val afterRemove = send("移除后", bob)
            eventRecipients(db, "message.created", afterRemove) shouldContainExactly
                listOf(alice, bob).sorted()
            // bob 主动退出：之后的新群消息事件接收面只剩 alice
            db.transaction { connection ->
                membersService.leave(
                    connection = connection,
                    conversationId = group.conversationId,
                    accountId = bob,
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            val afterLeave = send("退出后", alice)
            eventRecipients(db, "message.created", afterLeave) shouldContainExactly listOf(alice)
            // 移除 / 退出后成员资格立即失效：不能再发消息（同一 MessageService，无第二套逻辑）
            shouldThrow<openchat.core.message.MessageNotMemberException> {
                db.transaction { connection ->
                    messages.sendText(
                        connection = connection,
                        conversationId = group.conversationId,
                        senderAccountId = carol,
                        content = "被移除后发言",
                        serverSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, t0),
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }.errorCode shouldBe OchErrorCode.OCH_3001
            // 成员集合与计数只认 active
            GroupMembershipQuery(db).activeMemberIds(group.conversationId) shouldContainExactly listOf(alice)
            GroupMembershipQuery(db).activeMemberCount(group.conversationId) shouldBe 1
        }
    }

    // ---------- 4. 无第二套消息逻辑（H09 / FR-GRP-004 / FR-MSG-020） ----------

    @Test
    fun `group messages reuse the single message service and its full lifecycle rules`() {
        openDb().use { db ->
            val (groups, _, messages) = services(db)
            val alice = account(db, "alice")
            val bob = account(db, "bob")
            val group = createGroup(db, groups, alice, "消息群", listOf(bob))

            // 群内不需要好友关系：成员资格本身就是授权事实（FR-GRP-001 可邀请任意本实例账号）
            RelationService(db).statusBetween(alice, bob).state shouldBe
                openchat.core.relation.PairState.NONE

            val message = db.transaction { connection ->
                messages.sendText(
                    connection = connection,
                    conversationId = group.conversationId,
                    senderAccountId = alice,
                    content = "群里的第一条",
                    serverSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, t0),
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            message.type shouldBe "text"
            message.conversationId shouldBe group.conversationId
            // 同一个 seq 分配 / 同一个会话行游标刷新 / 同一个历史读取方法
            ConversationService(db).byId(group.conversationId).lastSeq shouldBe message.serverSeq
            messages.history(group.conversationId, bob, null, 10).map { it.message.messageId }
                .shouldContainExactly(listOf(message.messageId))
            // 同一套生命周期规则：撤回窗口与仅自己删除对群成员同样适用（FR-GRP-004）
            val lifecycle = openchat.core.message.MessageLifecycleService(db)
            db.transaction { connection ->
                lifecycle.tombstone(
                    connection = connection,
                    messageId = message.messageId,
                    callerAccountId = bob,
                    writeServerSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, t0),
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            // bob 仅自己删除后看不到该消息；alice 仍可见（同一规则、无群专属分支）
            messages.history(group.conversationId, bob, null, 10) shouldBe emptyList()
            messages.history(group.conversationId, alice, null, 10).size shouldBe 1
        }
    }

    // ---------- 5. 成员上限 / 每账号群数上限显式拒绝（FR-GRP-002） ----------

    @Test
    fun `member and per account group limits reject explicitly instead of truncating`() {
        openDb().use { db ->
            val (groups, membersService, _) = services(db)
            val alice = account(db, "alice")
            val group = createGroup(db, groups, alice, "上限群")
            val others = (1..5).map { account(db, "m$it") }
            // maxMembersPerGroup = 5（含 owner），邀请第 5 人成功
            others.take(4).forEach { invitee ->
                db.transaction { connection ->
                    membersService.invite(
                        connection = connection,
                        conversationId = group.conversationId,
                        inviterAccountId = alice,
                        inviteeRef = invitee,
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
            groups.byId(group.conversationId).activeMemberCount shouldBe 5
            // 第 6 人明确拒绝，点名变量语义与两个实际数值（不静默截断）
            val failure = shouldThrow<GroupLimitExceededException> {
                db.transaction { connection ->
                    membersService.invite(
                        connection = connection,
                        conversationId = group.conversationId,
                        inviterAccountId = alice,
                        inviteeRef = others[4],
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
            failure.errorCode shouldBe OchErrorCode.OCH_1007
            failure.message!! shouldContain "OCH_MEMBER_MAX_PER_GROUP=5"
            // 拒绝后成员数不变（无部分成功）
            groups.byId(group.conversationId).activeMemberCount shouldBe 5

            // 每账号群数上限：创建第 4 个群时拒绝（maxGroupsPerAccount = 3）
            val owner = account(db, "owner")
            repeat(3) { index -> createGroup(db, groups, owner, "群$index") }
            val quota = shouldThrow<GroupLimitExceededException> {
                createGroup(db, groups, owner, "超限群")
            }
            quota.message!! shouldContain "OCH_GROUP_MAX_PER_ACCOUNT=3"
            groups.listFor(owner).size shouldBe 3
        }
    }

    // ---------- 6. 角色与越权（FR-GRP-003 / H08 管理员能力不可授予账号） ----------

    @Test
    fun `roles gate management actions and never remove the owner`() {
        openDb().use { db ->
            val (groups, membersService, _) = services(db)
            val owner = account(db, "owner")
            val admin = account(db, "admin")
            val member = account(db, "member")
            val group = createGroup(db, groups, owner, "角色群", listOf(admin, member))
            val cid = group.conversationId

            // owner 授予 admin
            db.transaction { connection ->
                membersService.changeRole(
                    connection = connection,
                    conversationId = cid,
                    operatorAccountId = owner,
                    targetAccountId = admin,
                    newRole = GroupRole.ADMIN,
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            membersService.findBy(cid, admin)!!.role shouldBe GroupRole.ADMIN

            // 非 owner 不得变更角色
            shouldThrow<GroupAccessDeniedException> {
                db.transaction { connection ->
                    membersService.changeRole(
                        connection = connection,
                        conversationId = cid,
                        operatorAccountId = admin,
                        targetAccountId = member,
                        newRole = GroupRole.ADMIN,
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }.errorCode shouldBe OchErrorCode.OCH_3001

            // admin 可移除普通成员
            db.transaction { connection ->
                membersService.remove(
                    connection = connection,
                    conversationId = cid,
                    operatorAccountId = admin,
                    targetAccountId = member,
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            membersService.findBy(cid, member)!!.status shouldBe GroupMemberStatus.REMOVED

            // admin 不得移除 owner，也不得移除自己
            shouldThrow<GroupAccessDeniedException> {
                db.transaction { connection ->
                    membersService.remove(
                        connection = connection,
                        conversationId = cid,
                        operatorAccountId = admin,
                        targetAccountId = owner,
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
            shouldThrow<GroupAccessDeniedException> {
                db.transaction { connection ->
                    membersService.remove(
                        connection = connection,
                        conversationId = cid,
                        operatorAccountId = admin,
                        targetAccountId = admin,
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
            // 群主不得直接退出
            shouldThrow<GroupAccessDeniedException> {
                db.transaction { connection ->
                    membersService.leave(
                        connection = connection,
                        conversationId = cid,
                        accountId = owner,
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
        }
    }

    // ---------- 7. 跨服成员拒绝 + 解散终态（FR-GRP-008 / FR-GRP-003） ----------

    @Test
    fun `cross server invites are rejected and dissolve is a terminal state`() {
        openDb().use { db ->
            val (groups, membersService, messages) = services(db)
            val owner = account(db, "owner")
            val bob = account(db, "bob")
            val group = createGroup(db, groups, owner, "解散群", listOf(bob))
            val cid = group.conversationId

            // FR-GRP-008：他服标识明确拒绝（不降级为本地模糊匹配）
            val otherServer = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c8888"
            val far = account(db, "far")
            val cross = shouldThrow<GroupCrossServerException> {
                db.transaction { connection ->
                    membersService.invite(
                        connection = connection,
                        conversationId = cid,
                        inviterAccountId = owner,
                        inviteeRef = "$far@$otherServer",
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
            cross.errorCode shouldBe OchErrorCode.OCH_1003

            // 解散：通知接收面 = 解散那一刻的有效成员；此后群终态
            val dissolved = db.transaction { connection ->
                groups.dissolve(
                    connection = connection,
                    conversationId = cid,
                    operatorAccountId = owner,
                    source = Source.APP,
                    credentialId = null,
                    now = t0,
                )
            }
            dissolved.status shouldBe GroupStatus.DISSOLVED
            dissolved.activeMemberCount shouldBe 0
            eventRecipients(db, "conversation.group_dissolved", cid) shouldContainExactly
                listOf(owner, bob).sorted()
            // 解散后：改名 / 成员变更 / 发消息全部拒绝
            shouldThrow<GroupUnavailableException> {
                db.transaction { connection ->
                    groups.rename(
                        connection = connection,
                        conversationId = cid,
                        operatorAccountId = owner,
                        newName = "改名",
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
            // 解散后成员资格全部失效（成员行置 removed），发送首先被成员守卫拒绝（fail closed）
            shouldThrow<openchat.core.message.MessageNotMemberException> {
                db.transaction { connection ->
                    messages.sendText(
                        connection = connection,
                        conversationId = cid,
                        senderAccountId = owner,
                        content = "解散后发言",
                        serverSeq = openchat.core.infra.ServerSequenceAllocator.next(connection, t0),
                        source = Source.APP,
                        credentialId = null,
                        now = t0,
                    )
                }
            }
        }
    }
}
