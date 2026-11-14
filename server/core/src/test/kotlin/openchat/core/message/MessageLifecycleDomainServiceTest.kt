package openchat.core.message

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.conversation.ConversationService
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 消息生命周期领域测试（撤回 / 仅自己删除 / 引用 / 转发 / 搜索 / 同步扩展，
 * T-P2-03 / FR-MSG-011 / 013 / 014 / 015 / 016 / 017 / H19 / R28）。
 *
 * 判据锚点：
 * - H19：撤回与仅自己删除语义分离——撤回由发送者本人在 CFG-38 窗口内发起、对双方生效
 *   （R28：窗口判定只用服务端时间与消息行 created_at）；仅自己删除写 MessageTombstone
 *   只影响本账号视图（对方历史、未读、摘要均不受影响）；
 * - 附录 F：两类标记独立存储（M022），不覆盖原记录——撤回后 message 行 content 原文
 *   仍在库，只在读取视角替换为「已撤回」占位；
 * - FR-MSG-016 / 017：引用保存发送时正文快照并按读者降级（撤回→「已撤回」、被读者
 *   删除→「已删除」）；转发由服务端复制正文并保留来源；
 * - FR-MSG-015：搜索按已加入会话隔离，排除已撤回与自己删除的消息。
 */
class MessageLifecycleDomainServiceTest {

    private val roots = mutableListOf<Path>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T08:00:00.000Z"
    private val recallWindowSeconds = 120L // CFG-38（19.2 冻结值）

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "lifecycle-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        db.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fingerprint', " +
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
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun account(db: SqliteDatabase): String {
        seq += 1
        return AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号$seq").accountId
    }

    private fun establish(db: SqliteDatabase, requester: String, recipient: String, key: String) {
        val requests = RelationRequestService(db)
        val request = requests.send(requester, recipient, idempotencyKey = key, now = t0)
        requests.accept(request.requestId, recipient, now = t0)
    }

    private fun directConversation(db: SqliteDatabase, a: String, b: String): String =
        ConversationService(db).ensureDirect(a, b, now = t0).conversationId

    private fun <T> inTx(db: SqliteDatabase, block: (java.sql.Connection, Long) -> T): T =
        db.transaction { connection ->
            val serverSeq = ServerSequenceAllocator.next(connection, t0)
            block(connection, serverSeq)
        }

    private fun send(db: SqliteDatabase, conversationId: String, sender: String, content: String): Message =
        inTx(db) { connection, serverSeq ->
            MessageService(db).sendText(
                connection, conversationId, sender, content, serverSeq, Source.APP, "cred-1", now = t0,
            )
        }

    private fun recall(
        db: SqliteDatabase,
        messageId: String,
        caller: String,
        now: String = t0,
        serverSeqOverride: Long? = null,
    ): RecallRecord = inTx(db) { connection, serverSeq ->
        MessageLifecycleService(db).recall(
            connection, messageId, caller, serverSeqOverride ?: serverSeq, Source.APP, "cred-1",
            recallWindowSeconds, now,
        )
    }

    private fun tombstone(
        db: SqliteDatabase,
        messageId: String,
        caller: String,
        now: String = t0,
    ): TombstoneRecord = inTx(db) { connection, serverSeq ->
        MessageLifecycleService(db).tombstone(
            connection, messageId, caller, serverSeq, Source.APP, "cred-1", now,
        )
    }

    // ---------- FR-MSG-013：撤回（发送者本人 / CFG-38 窗口 / 对双方生效 / 不覆盖原记录） ----------

    @Test
    fun `recall by sender within window applies to both parties without overwriting original`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            establish(db, a, b, "lc-rel-1")
            val conversationId = directConversation(db, a, b)
            val message = send(db, conversationId, a, "将被撤回的话")

            val record = recall(db, message.messageId, a, now = "2026-11-14T08:00:30.000Z")
            record.messageId shouldBe message.messageId
            record.recalledBy shouldBe a
            record.recalledAt shouldBe "2026-11-14T08:00:30.000Z"
            record.serverSeq.shouldNotBeNull()

            // 幂等：重复撤回返回既有标记，不产生第二行
            val replay = recall(db, message.messageId, a, now = "2026-11-14T08:00:31.000Z")
            replay.serverSeq shouldBe record.serverSeq
            replay.recalledAt shouldBe record.recalledAt

            // 对双方生效（FR-MSG-013）：双方历史读取都只见「已撤回」占位，原文不再经视图下发
            listOf(a, b).forEach { reader ->
                val view = MessageService(db).history(conversationId, reader, null, 10).single()
                view.recalled shouldBe true
                view.message.content shouldBe "将被撤回的话" // 原文仍在库（独立存储，附录 F）
                // 占位合成由 HTTP 出参层承担；领域 MessageRead.recalled 是唯一判定源
            }

            // 原始行未被覆盖（附录 F：不靠覆盖原记录实现）
            MessageService(db).byId(message.messageId).content shouldBe "将被撤回的话"
        }
    }

    @Test
    fun `recall rejects non sender non member and expired window`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            val outsider = account(db)
            establish(db, a, b, "lc-rel-2")
            val conversationId = directConversation(db, a, b)
            val message = send(db, conversationId, a, "只有我能撤回")

            // 非发送者（虽然是会话成员）→ OCH-3001
            shouldThrow<MessageNotMemberException> { recall(db, message.messageId, b) }
            // 非成员 → OCH-3001
            shouldThrow<MessageNotMemberException> { recall(db, message.messageId, outsider) }
            // 超窗（R28：服务端 created_at + CFG-38 窗口判定）→ OCH-4007
            val failure = shouldThrow<RecallWindowExpiredException> {
                recall(db, message.messageId, a, now = "2026-11-14T08:02:01.000Z") // 121 秒 > 120
            }
            failure.errorCode.name shouldBe "OCH_4007"
            // 恰在窗口边界内可撤回
            val message2 = send(db, conversationId, b, "边界内撤回")
            recall(db, message2.messageId, b, now = "2026-11-14T08:02:00.000Z") // 恰 120 秒
        }
    }

    // ---------- FR-MSG-014：仅自己删除（MessageTombstone，只影响自己的视图） ----------

    @Test
    fun `self view delete affects only the deleter and is idempotent`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            establish(db, a, b, "lc-rel-3")
            val conversationId = directConversation(db, a, b)
            val m1 = send(db, conversationId, a, "第一条")
            val m2 = send(db, conversationId, a, "第二条")
            send(db, conversationId, a, "第三条")

            // B（接收方）删除自己视图中的第二条：不要求是发送者
            val record = tombstone(db, m2.messageId, b)
            record.messageId shouldBe m2.messageId
            record.accountId shouldBe b
            record.deleteType shouldBe "self_view"

            // 幂等：重复删除返回既有标记
            val replay = tombstone(db, m2.messageId, b, now = "2026-11-14T08:00:05.000Z")
            replay.serverSeq shouldBe record.serverSeq

            // 删除者视图剔除，对方视图不受影响（FR-MSG-014；按 server_seq 降序）
            MessageService(db).history(conversationId, b, null, 10).map { it.message.content } shouldBe
                listOf("第三条", "第一条")
            MessageService(db).history(conversationId, a, null, 10).map { it.message.content } shouldBe
                listOf("第三条", "第二条", "第一条")

            // 未读数（FR-MSG-010）：B 推进已读到第一条后，第二、三条本应未读；删除第二条后未读只剩第三条
            inTx(db) { connection, serverSeq ->
                ReadPositionService(db).markRead(
                    connection, conversationId, b, m1.serverSeq, serverSeq, Source.APP, "cred-1", t0,
                )
            }
            ReadPositionService(db).unreadCount(conversationId, b) shouldBe 1L
            // b 的删除不动 a 的任何行：a 收到 b 随后发来的新消息，未读仍按未删除口径计 1
            send(db, conversationId, b, "第四条")
            ReadPositionService(db).unreadCount(conversationId, a) shouldBe 1L

            // 非成员删除 → OCH-3001
            val outsider = account(db)
            shouldThrow<MessageNotMemberException> { tombstone(db, m1.messageId, outsider) }
        }
    }

    // ---------- FR-MSG-016 / 017：引用快照与按读者降级、转发服务端复制 ----------

    @Test
    fun `quote snapshot degrades per reader and forward copies content server side`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            establish(db, a, b, "lc-rel-4")
            val conversationId = directConversation(db, a, b)
            val original = send(db, conversationId, a, "原文内容")

            // 引用：发送者自带新正文 + 服务端保存发送时快照（FR-MSG-016）
            val quoteMessage = inTx(db) { connection, serverSeq ->
                MessageService(db).sendText(
                    connection, conversationId, b, "引用回复", serverSeq, Source.APP, "cred-1",
                    quotedMessageId = original.messageId, quoteSummary = original.content, now = t0,
                )
            }
            quoteMessage.quotedMessageId shouldBe original.messageId
            quoteMessage.quoteSummary shouldBe "原文内容"

            // 无快照的引用拒绝；孤立 quote_summary 拒绝；引用 + 转发并用拒绝
            shouldThrow<MessageFieldException> {
                inTx(db) { connection, serverSeq ->
                    MessageService(db).sendText(
                        connection, conversationId, b, "引用回复", serverSeq, Source.APP, "cred-1",
                        quotedMessageId = original.messageId, quoteSummary = null, now = t0,
                    )
                }
            }
            shouldThrow<MessageFieldException> {
                inTx(db) { connection, serverSeq ->
                    MessageService(db).sendText(
                        connection, conversationId, b, "引用回复", serverSeq, Source.APP, "cred-1",
                        quotedMessageId = null, quoteSummary = "孤立快照", now = t0,
                    )
                }
            }
            shouldThrow<MessageFieldException> {
                inTx(db) { connection, serverSeq ->
                    MessageService(db).sendText(
                        connection, conversationId, b, "引用回复", serverSeq, Source.APP, "cred-1",
                        quotedMessageId = original.messageId, quoteSummary = original.content,
                        forwardFromMessageId = original.messageId, now = t0,
                    )
                }
            }

            // 原消息撤回后：引用预览按读者降级「已撤回」（FR-MSG-013 / 016）
            recall(db, original.messageId, a, now = "2026-11-14T08:00:20.000Z")
            MessageService(db).history(conversationId, b, null, 10).single { it.message.messageId == quoteMessage.messageId }
                .quoteSummaryForReader shouldBe "已撤回"

            // 原消息被读者删除后：该读者降级「已删除」，另一方仍见发送时快照（FR-MSG-016）
            val original2 = send(db, conversationId, a, "原文二号")
            val quote2 = inTx(db) { connection, serverSeq ->
                MessageService(db).sendText(
                    connection, conversationId, b, "引用二号", serverSeq, Source.APP, "cred-1",
                    quotedMessageId = original2.messageId, quoteSummary = original2.content, now = t0,
                )
            }
            tombstone(db, original2.messageId, b)
            MessageService(db).history(conversationId, b, null, 10)
                .single { it.message.messageId == quote2.messageId }
                .quoteSummaryForReader shouldBe "已删除"
            MessageService(db).history(conversationId, a, null, 10)
                .single { it.message.messageId == quote2.messageId }
                .quoteSummaryForReader shouldBe "原文二号"

            // 转发（FR-MSG-017）：来源守卫 + 服务端从原消息复制正文并保留来源
            //（路由层先 readableOriginal 取原正文再入库，此处按同序模拟）
            val forwardSource = MessageLifecycleService(db).readableOriginal(quoteMessage.messageId, b)
            val forwarded = inTx(db) { connection, serverSeq ->
                MessageService(db).sendText(
                    connection, conversationId, b, forwardSource.content, serverSeq, Source.APP, "cred-1",
                    forwardFromMessageId = quoteMessage.messageId, now = t0,
                )
            }
            forwarded.content shouldBe "引用回复" // 服务端从原消息复制
            forwarded.forwardFromMessageId shouldBe quoteMessage.messageId

            // 已撤回消息不可引用或转发（原文已不可读）
            val failure = shouldThrow<MessageFieldException> {
                inTx(db) { connection, serverSeq ->
                    MessageLifecycleService(db).readableOriginal(original.messageId, b)
                }
            }
            failure.message!! shouldBe "原消息已撤回，不可引用或转发（OCH-1007）: ${original.messageId}"
        }
    }

    // ---------- FR-MSG-015：搜索（会话隔离 / 排除撤回与自己删除 / 转义 / keyset 分页） ----------

    @Test
    fun `search isolates conversations excludes recalled and deleted and paginates keyset`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            val outsider = account(db)
            establish(db, a, b, "lc-rel-5")
            val abConversation = directConversation(db, a, b)
            establish(db, a, outsider, "lc-rel-6")
            val aoConversation = directConversation(db, a, outsider)

            send(db, abConversation, a, "会话甲的 needles 关键句")
            val recalled = send(db, abConversation, b, "被撤回的 needles")
            val deletedByA = send(db, abConversation, b, "甲删掉的 needles")
            send(db, aoConversation, outsider, "会话乙的 needles 不该被甲乙之外搜到")

            recall(db, recalled.messageId, b, now = "2026-11-14T08:00:20.000Z")
            tombstone(db, deletedByA.messageId, a)

            // a 的搜索：a 同属甲乙两会话，两会的命中按 server_seq 降序返回；
            // 自己已删除的剔除、已撤回剔除
            val hitsForA = MessageLifecycleService(db).search(a, "needles", null, 10)
            hitsForA.map { it.message.content } shouldBe
                listOf("会话乙的 needles 不该被甲乙之外搜到", "会话甲的 needles 关键句")

            // b 的搜索：甲删除的标记不影响 b（删除只影响删除者视图）；甲乙会话可见
            val hitsForB = MessageLifecycleService(db).search(b, "needles", null, 10)
            hitsForB.map { it.message.content } shouldBe
                listOf("甲删掉的 needles", "会话甲的 needles 关键句")

            // outsider 的搜索：甲乙会话对其隔离（FR-MSG-015 结果按会话隔离）
            val hitsForOutsider = MessageLifecycleService(db).search(outsider, "needles", null, 10)
            hitsForOutsider.map { it.message.content } shouldBe listOf("会话乙的 needles 不该被甲乙之外搜到")

            // LIKE 通配符按字面匹配（转义），不产生通配语义
            send(db, abConversation, a, "百分号%与下划线_")
            MessageLifecycleService(db).search(a, "%", null, 10).map { it.message.content } shouldBe
                listOf("百分号%与下划线_")
            MessageLifecycleService(db).search(a, "_____", null, 10).shouldBeEmpty()

            // keyset 游标分页：无漏项无重复（手册 2.6）
            send(db, abConversation, a, "序号一")
            send(db, abConversation, a, "序号二")
            send(db, abConversation, a, "序号三")
            val page1 = MessageLifecycleService(db).search(a, "序号", null, 2)
            page1.map { it.message.content } shouldBe listOf("序号三", "序号二")
            val page2 = MessageLifecycleService(db).search(a, "序号", page1.last().message.serverSeq, 2)
            page2.map { it.message.content } shouldBe listOf("序号一")

            // 空白关键字拒绝（OCH-1007）
            shouldThrow<MessageFieldException> { MessageLifecycleService(db).search(a, "   ", null, 10) }
        }
    }

    // ---------- FR-MSG-019：撤回 / 仅自己删除进入同一同步变更流 ----------

    @Test
    fun `sync merges recall visible to both parties and self delete only to deleter`() {
        openDb().use { db ->
            val a = account(db)
            val b = account(db)
            establish(db, a, b, "lc-rel-7")
            val conversationId = directConversation(db, a, b)
            val message = send(db, conversationId, a, "同步里的撤回")
            val recallRecord = recall(db, message.messageId, a, now = "2026-11-14T08:00:10.000Z")
            val tombstoneRecord = tombstone(db, message.messageId, b)

            val sync = ConversationSyncService(db)
            // 双方都收到撤回变更（FR-MSG-013：所有设备与 Agent 都收到撤回事件）
            listOf(a, b).forEach { account ->
                val changes = sync.changesAfter(account, 0, 50).items.filter { it.kind == "recall" }
                changes.shouldHaveSize(1)
                changes.single().recall!!.messageId shouldBe message.messageId
            }
            // 仅自己删除只有删除者收到（FR-MSG-014：不影响对方）
            sync.changesAfter(b, 0, 50).items.filter { it.kind == "self_delete" }
                .single().selfDelete!!.messageId shouldBe message.messageId
            sync.changesAfter(a, 0, 50).items.filter { it.kind == "self_delete" }.shouldBeEmpty()

            // 游标连续性：从撤回标记序号之后补拉，不再重复
            val afterRecall = sync.changesAfter(a, recallRecord.serverSeq, 50).items
            afterRecall.none { it.kind == "recall" } shouldBe true

            // 全局序号单调：撤回与删除标记序号互不相同且递增
            (tombstoneRecord.serverSeq > recallRecord.serverSeq) shouldBe true
        }
    }
}
