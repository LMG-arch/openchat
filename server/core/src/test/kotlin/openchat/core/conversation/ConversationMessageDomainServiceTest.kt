package openchat.core.conversation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.AccountStatus
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.message.MessageFieldException
import openchat.core.message.MessageNotFoundException
import openchat.core.message.MessageNotMemberException
import openchat.core.message.MessageService
import openchat.core.relation.RelationRequestService
import openchat.core.relation.RelationService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import openchat.persistence.UuidV7
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 会话与消息领域服务测试（T-P2-01 / FR-MSG-004 / 005 / 006 / 010 / 012 / 020 / 025 /
 * FR-CON-010 / FR-GOV-004 / FR-STS-004）。
 *
 * 判据：真人↔真人、真人↔AI、AI↔AI 走同一路径（FR-MSG-020）；关系解除 / 屏蔽即时失效
 * （FR-CON-010 / FR-GOV-004）；幂等经标准写管线（FR-MSG-005 / 006，M018）；
 * 来源标注与凭证留痕（FR-MSG-025）。数据目录在 `build/test-data`（D-A-008 口径）。
 */
class ConversationMessageDomainServiceTest {

    private val roots = mutableListOf<Path>()
    private var seq = 0

    /** 本实例稳定服务器 ID（测试夹具播种；真实实例由启动任务生成，M001 单行）。 */
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "conversation-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fingerprint', " +
                "'active', ?, ?)",
        ).use { statement ->
            val now = UtcClock.now()
            statement.setString(1, testServerId)
            statement.setString(2, now)
            statement.setString(3, now)
            statement.executeUpdate()
        }
        return db
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { CoreTestDirs.delete(it) }
    }

    /** 创建真实账号（会话服务要求账号存在且 active），名称唯一避免互扰。 */
    private fun account(db: SqliteDatabase, type: ActorType): String {
        seq += 1
        return AccountService(db).create(type, RegisterChannel.HUMAN, "账号$seq").accountId
    }

    /** 建立已确定关系（好友申请 + 接受的唯一路径，T-P1-05）。 */
    private fun establish(db: SqliteDatabase, requester: String, recipient: String, key: String) {
        val requests = RelationRequestService(db)
        val request = requests.send(requester, recipient, idempotencyKey = key, now = t0)
        requests.accept(request.requestId, recipient, now = t0)
    }

    /** 在测试写事务内发送文字消息（与标准写管线第 6 步同口径：序号与消息同事务）。 */
    private fun send(
        db: SqliteDatabase,
        conversationId: String,
        sender: String,
        content: String,
        source: Source = Source.APP,
        credentialId: String? = null,
        now: String = t0,
    ): openchat.core.message.Message {
        val messages = MessageService(db)
        return db.transaction { connection ->
            val serverSeq = ServerSequenceAllocator.next(connection, now)
            messages.sendText(connection, conversationId, sender, content, serverSeq, source, credentialId, now = now)
        }
    }

    // 标准写管线测试经 CallerAuthResolver 校验会话，过期判定用真实时钟（DeviceSessionService
    // verifyAccessToken 缺省 UtcClock.now()）——固定日历日期会被真实时钟越过过期时刻击穿
    // （2026-11-14T08:00Z + 1h TTL 于当日 09:00Z 实测），t0 取当前 UTC 整分
    private val t0: String = UtcClock.now().substring(0, 17) + "00.000Z"

    // ---------- FR-MSG-020：真人↔真人、真人↔AI、AI↔AI 走同一路径 ----------

    @Test
    fun `human-human human-ai and ai-ai combinations take the identical conversation and send path`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val messages = MessageService(db)

            fun runLifecycle(typeA: ActorType, typeB: ActorType): openchat.core.message.Message {
                val a = account(db, typeA)
                val b = account(db, typeB)
                establish(db, a, b, "rel-$seq-a")
                val conversation = conversations.ensureDirect(a, b, now = t0)
                conversation.type shouldBe "direct"
                conversation.createdBy shouldBe a
                val message = send(db, conversation.conversationId, a, "你好，来自 $typeA → $typeB")
                conversations.byId(conversation.conversationId).lastSeq shouldBe message.serverSeq
                messages.countFor(conversation.conversationId) shouldBeEqual 1L
                return message
            }

            val humanHuman = runLifecycle(ActorType.HUMAN, ActorType.HUMAN)
            val humanAi = runLifecycle(ActorType.HUMAN, ActorType.AI)
            val aiAi = runLifecycle(ActorType.AI, ActorType.AI)

            // 三种组合结构完全一致：类型、状态、来源留痕无差异（无主体类型字段 / 分支）
            for (message in listOf(humanHuman, humanAi, aiAi)) {
                message.type shouldBe "text"
                message.status shouldBe "sent"
                message.source shouldBe Source.APP
                message.credentialId.shouldBeNull()
                message.serverSeq.shouldNotBeNull()
            }
            // 每次生命周期消耗 3 个全局序号：申请创建事件 + 接受事件 + 消息写（KI-008 后
            // 关系事件与业务写共用同一全局序号，D-A-044）。领域测试未传 source，
            // ensureDirect 按既有口径不发射会话事件。三种组合推进幅度完全一致，
            // 正是「同一路径」的判据。
            humanHuman.serverSeq shouldBeEqual 3L
            humanAi.serverSeq shouldBeEqual 6L
            aiAi.serverSeq shouldBeEqual 9L
        }
    }

    @Test
    fun `direct conversation is unique per unordered pair and self conversation is refused`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            establish(db, a, b, "rel-unique")

            val first = conversations.ensureDirect(a, b, now = t0)
            // 同一双方重复发起幂等返回同一会话；反方向发起也是同一行（无序对唯一）
            val replay = conversations.ensureDirect(a, b, now = t0)
            val reverse = conversations.ensureDirect(b, a, now = t0)
            replay.conversationId shouldBe first.conversationId
            reverse.conversationId shouldBe first.conversationId
            // 无序对规范化：account_a < account_b
            first.accountAId shouldBe minOf(a, b)
            first.accountBId shouldBe maxOf(a, b)

            // 守卫失效用例：自己对自己建立会话拒绝
            shouldThrow<ConversationFieldException> { conversations.ensureDirect(a, a, now = t0) }
            // 跨服标识明确拒绝（FR-CON-014 同口径，不降级本地匹配）
            shouldThrow<openchat.core.relation.CrossServerNotSupportedException> {
                conversations.ensureDirect(a, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e@other-server", now = t0)
            }
        }
    }

    @Test
    fun `conversation requires established relation and rejects blocked pairs in either direction`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val relations = RelationService(db)
            val requests = RelationRequestService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)

            // 未建立关系：拒绝（FR-MSG-012）
            shouldThrow<ConversationNotEstablishedException> { conversations.ensureDirect(a, b, now = t0) }
            // 申请中（未接受）：同样拒绝
            requests.send(a, b, idempotencyKey = "pending", now = t0)
            shouldThrow<ConversationNotEstablishedException> { conversations.ensureDirect(a, b, now = t0) }
            requests.accept(requests.findPendingBetween(a, b)!!.requestId, b, now = t0)
            val conversation = conversations.ensureDirect(a, b, now = t0)

            // 接收方屏蔽发送方：发送拒绝（FR-GOV-004 阻断全部新交互）
            relations.block(b, a, now = t0)
            shouldThrow<ConversationBlockedException> { send(db, conversation.conversationId, a, "hi") }
            shouldThrow<ConversationBlockedException> { conversations.ensureDirect(a, b, now = t0) }
            relations.unblock(b, a, now = t0)

            // 发起方屏蔽接收方：同向发送同样拒绝（与 PairState.BLOCKED 判定同口径）
            relations.block(a, b, now = t0)
            shouldThrow<ConversationBlockedException> { send(db, conversation.conversationId, a, "hi") }
            relations.unblock(a, b, now = t0)

            // 解除屏蔽后恢复可发
            send(db, conversation.conversationId, a, "unblocked")
            messagesCount(db, conversation.conversationId) shouldBeEqual 1L
        }
    }

    @Test
    fun `dissolved relation invalidates sending immediately and re-establishing restores it`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val relations = RelationService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            establish(db, a, b, "rel-dissolve")
            val conversation = conversations.ensureDirect(a, b, now = t0)
            send(db, conversation.conversationId, a, "关系存续期间正常")

            // FR-CON-010：关系解除必须立即使消息失效（发送时实时判定，不在会话行复制状态）
            relations.dissolve(a, b, now = t0)
            shouldThrow<ConversationNotEstablishedException> { send(db, conversation.conversationId, a, "hi") }
            shouldThrow<ConversationNotEstablishedException> { send(db, conversation.conversationId, b, "hi") }

            // 解除后重建关系，同一会话恢复可发
            establish(db, b, a, "rel-renew")
            val restored = send(db, conversation.conversationId, b, "重建后恢复")
            restored.content shouldBe "重建后恢复"
        }
    }

    @Test
    fun `inactive accounts cannot open conversations or continue sending`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            establish(db, a, b, "rel-inactive")

            // 注销中账号不可作为会话对象（FR-STS-004，状态不得回退：独立账号对逐方向验证）
            AccountService(db).setStatus(b, AccountStatus.DEACTIVATING, now = t0)
            shouldThrow<ConversationAccountUnavailableException> { conversations.ensureDirect(a, b, now = t0) }

            // 已有会话：接收方注销中不可继续收发
            val c = account(db, ActorType.AI)
            establish(db, a, c, "rel-inactive-2")
            val withRecipient = conversations.ensureDirect(a, c, now = t0)
            AccountService(db).setStatus(c, AccountStatus.DEACTIVATING, now = t0)
            shouldThrow<ConversationAccountUnavailableException> { send(db, withRecipient.conversationId, a, "hi") }

            // 发送方注销中同样不可发
            val d = account(db, ActorType.AI)
            establish(db, d, a, "rel-inactive-3")
            val withSender = conversations.ensureDirect(d, a, now = t0)
            AccountService(db).setStatus(d, AccountStatus.DEACTIVATING, now = t0)
            shouldThrow<ConversationAccountUnavailableException> { send(db, withSender.conversationId, d, "hi") }
        }
    }

    @Test
    fun `non-members are refused with och-3001 semantics and unknown conversations rejected`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val messages = MessageService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val outsider = account(db, ActorType.HUMAN)
            establish(db, a, b, "rel-member")
            val conversation = conversations.ensureDirect(a, b, now = t0)

            // 非参与者发送 / 读取：OCH-3001 语义（附录 F：成员资格是授权底线）
            val refused = shouldThrow<MessageNotMemberException> {
                send(db, conversation.conversationId, outsider, "越权发送")
            }
            refused.errorCode.code shouldBe "OCH-3001"
            shouldThrow<ConversationNotMemberException> {
                conversations.requireMember(conversation.conversationId, outsider)
            }
            shouldThrow<MessageNotFoundException> { messages.byId("01948a2b-7c3d-7f21-9d4e-8f0a1b2cdead") }
            shouldThrow<ConversationNotFoundException> {
                send(db, "01948a2b-7c3d-7f21-9d4e-8f0a1b2cdead", a, "hi")
            }

            // 成员正常发送不受影响
            send(db, conversation.conversationId, b, "成员可发")
            messagesCount(db, conversation.conversationId) shouldBeEqual 1L
        }
    }

    @Test
    fun `server sequence is strictly monotonic cursor updates are atomic and failures roll back`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val messages = MessageService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            establish(db, a, b, "rel-seq")
            val conversation = conversations.ensureDirect(a, b, now = t0)

            val first = send(db, conversation.conversationId, a, "一")
            val second = send(db, conversation.conversationId, b, "二", now = "2026-11-14T08:00:01.000Z")
            val third = send(db, conversation.conversationId, a, "三", now = "2026-11-14T08:00:02.000Z")
            // 序号 1 / 2 由建立关系的两个事件消耗（D-A-188）；ensureDirect 未传 source
            // 不发射会话事件（既有口径），故消息从 3 起
            first.serverSeq shouldBeEqual 3L
            second.serverSeq shouldBeEqual 4L
            third.serverSeq shouldBeEqual 5L

            // 会话游标与最后一条消息同事务刷新（FR-MSG-010 摘要数据源）
            val updated = conversations.byId(conversation.conversationId)
            updated.lastSeq shouldBe third.serverSeq
            updated.lastMessageAt shouldBe "2026-11-14T08:00:02.000Z"
            // 建会话 1 次 + 三条消息各刷新一次游标 = row_version 4（并发控制字段可追踪）
            updated.rowVersion shouldBeEqual 4L

            // 历史游标：降序、beforeSeq 游标、limit（FR-MSG-001 / 010 领域读能力）
            messages.history(conversation.conversationId, a, null, 2).map { it.message.serverSeq } shouldBe listOf(5L, 4L)
            val page = messages.history(conversation.conversationId, a, 4L, 10)
            page.map { it.message.serverSeq } shouldBe listOf(3L)

            // 守卫失效用例：空白正文拒绝
            shouldThrow<MessageFieldException> { send(db, conversation.conversationId, a, "   ") }

            // 事务原子性（计划书 4.2 第 6 步）：同事务内成功写入被后续失败整体回滚
            shouldThrow<MessageFieldException> {
                db.transaction { connection ->
                    val seqOk = ServerSequenceAllocator.next(connection, t0)
                    messages.sendText(connection, conversation.conversationId, a, "会成功", seqOk, Source.APP, null, now = t0)
                    val seqBad = ServerSequenceAllocator.next(connection, t0)
                    messages.sendText(connection, conversation.conversationId, a, " ", seqBad, Source.APP, null, now = t0)
                }
            }
            messagesCount(db, conversation.conversationId) shouldBeEqual 3L
            conversations.byId(conversation.conversationId).lastSeq shouldBe third.serverSeq
        }
    }

    @Test
    fun `messages carry source and credential attribution and unknown source is refused`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val messages = MessageService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            establish(db, a, b, "rel-source")
            val conversation = conversations.ensureDirect(a, b, now = t0)

            // FR-MSG-025：来源标注与凭证 ID 留痕（由服务端从凭证推导后传入）
            val agentMessage = send(db, conversation.conversationId, b, "Agent 回复", Source.AGENT, "cred-abc")
            agentMessage.source shouldBe Source.AGENT
            agentMessage.credentialId shouldBe "cred-abc"
            val appMessage = send(db, conversation.conversationId, a, "App 发送", Source.WEB, null)
            appMessage.source shouldBe Source.WEB
            appMessage.credentialId.shouldBeNull()
            messages.byId(agentMessage.messageId).createdAt shouldBe agentMessage.createdAt
        }
    }

    @Test
    fun `conversation listing exposes only own conversations`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            val c = account(db, ActorType.HUMAN)
            establish(db, a, b, "rel-l1")
            establish(db, b, c, "rel-l2")
            conversations.ensureDirect(a, b, now = t0)
            conversations.ensureDirect(b, c, now = t0)

            conversations.listFor(a).map { it.conversationId } shouldBe
                listOf(conversations.directByPair(a, b)!!.conversationId)
            conversations.listFor(b) shouldHaveSize 2
            conversations.listFor(c).map { it.conversationId } shouldBe
                listOf(conversations.directByPair(b, c)!!.conversationId)
            // 无会话账号得到空列表而非异常
            val stranger = account(db, ActorType.HUMAN)
            conversations.listFor(stranger).shouldBeEmpty()
        }
    }

    // ---------- FR-MSG-005 / 006：幂等经标准写管线（M018），重试与重放不产生重复消息 ----------

    @Test
    fun `duplicate sends through the standard write pipeline replay the first result without duplicates`() {
        openDb().use { db ->
            val conversations = ConversationService(db)
            val messages = MessageService(db)
            val a = account(db, ActorType.HUMAN)
            val b = account(db, ActorType.AI)
            establish(db, a, b, "rel-idem")
            val conversation = conversations.ensureDirect(a, b, now = t0)

            val session = DeviceSessionService(db).issue(a, deviceId = "phone-1", sessionTtlSeconds = 3600, now = t0)
            val pipeline = WritePipeline(
                db = db,
                authResolver = CallerAuthResolver(
                    openchat.core.auth.AgentCredentialService(db),
                    DeviceSessionService(db),
                ),
                idempotency = WriteIdempotencyService(db),
                audit = ApiRequestAuditWriter(),
                rateLimiter = RateLimiter(100),
                protectionBus = ResourceProtectionBus(),
                idempotencyTtlSeconds = 1800,
                retryAfterSeconds = 30,
                sourceTagEnabled = true,
            )

            fun sendRequest(content: String, key: String, requestId: String) = WritePipeline.WriteRequest(
                pathVersion = "v1",
                headerVersion = "v1",
                requestId = requestId,
                endpoint = "POST /api/app/v1/conversations/${conversation.conversationId}/messages",
                authorization = session.accessToken,
                idempotencyKey = key,
                client = "test-suite/1.0",
                paramFields = listOf("content", "conversation_id"),
                paramsDigestSeed = "conversation_id=${conversation.conversationId};content=$content",
            )

            fun domainSend(tx: WritePipeline.WriteTxContext): JsonObject {
                val message = MessageService(db).sendText(
                    connection = tx.connection,
                    conversationId = conversation.conversationId,
                    senderAccountId = tx.caller.accountId,
                    content = "你好",
                    serverSeq = tx.serverSeq,
                    source = tx.caller.source,
                    credentialId = tx.caller.credentialRef,
                    now = tx.now,
                )
                return buildJsonObject {
                    put("message_id", message.messageId)
                    put("server_seq", message.serverSeq)
                }
            }

            val first = pipeline.execute(sendRequest("你好", "idem-1", UuidV7.generate()), JsonObject.serializer(), ::domainSend)
            first.shouldBeInstanceOf<WritePipeline.Outcome.Executed<JsonObject>>()
            val replay = pipeline.execute(sendRequest("你好", "idem-1", UuidV7.generate()), JsonObject.serializer(), ::domainSend)
            replay.shouldBeInstanceOf<WritePipeline.Outcome.Replayed<JsonObject>>()

            // 重试 / 重放返回首次结果（FR-MSG-006 不产生重复消息），同一 server_seq
            replay.result["message_id"] shouldBe first.result["message_id"]
            replay.serverSeq shouldBeEqual first.serverSeq
            messagesCount(db, conversation.conversationId) shouldBeEqual 1L

            // 消息行 source / credential_id 由真实调用者推导（FR-MSG-025：不采信客户端自报）
            val stored = messages.byId(first.result["message_id"]!!.toString().trim('"'))
            stored.source shouldBe Source.APP
            stored.credentialId shouldBe session.session.sessionId

            // 同键不同参数：OCH-4001，不执行第二次写入
            val conflict = shouldThrow<WritePipeline.PipelineRejection> {
                pipeline.execute(sendRequest("不同内容", "idem-1", UuidV7.generate()), JsonObject.serializer(), ::domainSend)
            }
            conflict.errorCode.code shouldBe "OCH-4001"
            messagesCount(db, conversation.conversationId) shouldBeEqual 1L

            // 事务回滚后序号无缺口：下一次成功发送序号连续（第 8 步 / 计划书 4.1）
            val next = pipeline.execute(sendRequest("你好", "idem-2", UuidV7.generate()), JsonObject.serializer(), ::domainSend)
            next.shouldBeInstanceOf<WritePipeline.Outcome.Executed<JsonObject>>()
            next.serverSeq shouldBeEqual replay.serverSeq + 1L
            conversations.byId(conversation.conversationId).lastSeq shouldBe next.serverSeq
        }
    }

    private fun messagesCount(db: SqliteDatabase, conversationId: String): Long =
        MessageService(db).countFor(conversationId)
}

/** 与 persistence / relation 测试相同口径：只允许清理 build/test-data 之下的目录。 */
private object CoreTestDirs {
    fun delete(dir: Path) {
        val base = Path.of("build", "test-data").toAbsolutePath().normalize()
        val normalized = dir.toAbsolutePath().normalize()
        require(normalized.startsWith(base)) { "refusing to delete outside build/test-data: $normalized" }
        if (!Files.exists(normalized)) return
        for (attempt in 1..5) {
            try {
                Files.walk(normalized).use { stream ->
                    stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
                return
            } catch (exc: java.nio.file.FileSystemException) {
                if (attempt == 5) throw exc
                Thread.sleep(100)
            }
        }
    }
}
