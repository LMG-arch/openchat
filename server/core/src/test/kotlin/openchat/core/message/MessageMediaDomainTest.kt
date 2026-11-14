package openchat.core.message

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import openchat.contracts.model.Source
import openchat.adapters.mediaasr.SimulatedTranscriptionAdapter
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.conversation.ConversationService
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.media.MediaAccessDeniedException
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.media.MediaStillReferencedException
import openchat.core.media.TranscriptionService
import openchat.core.relation.RelationRequestService
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * 消息-媒体引用领域测试（T-P3-05 / FR-MED-006 / FR-MED-004 第二步「消息引用」/
 * FR-MSG-017 / FR-AUD-004 / 附录 F / AC-04 / AC-07）。
 *
 * 判据锚点：
 * - 媒体消息：类型由媒体派生（image / voice）、正文恒空串（附录 F）、M026 引用行
 *   position=0 与消息行 / message.created 事件同事务（CHG-011 载荷带 media 段，规格 211 行）；
 * - 发送守卫：直接发送必须自有 available（非自有 / 不存在 OCH-3001，pending OCH-1007）；
 * - 转发（FR-MSG-017）：服务端复制引用行不复制文件、保留来源，且重新校验媒体访问权限
 *   （所有者或引用派生可读，D-A-068）——接收方转发收到的媒体可行，无关账号被拒；
 * - 引用派生授权（D-A-067）：会话参与者经引用行实时可读他人媒体（内容 / 元数据 / 转写段），
 *   无关账号同形 OCH-3001；撤回标记不解除引用；
 * - OCH-4008：仍被引用的媒体所有者删除被拒（附录 F 引用计数，撤回不解除）；
 * - FR-AUD-004：已成功转写的语音文本纳入搜索；转写事件接收面扩至会话参与者（D-A-063）。
 */
class MessageMediaDomainTest {

    private val roots = mutableListOf<Path>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T08:00:00.000Z"
    private val limits = MediaServiceLimits(65536, 2, 131072)

    private var db: SqliteDatabase? = null
    private var media: MediaService? = null
    private var transcription: TranscriptionService? = null

    /** 打开测试库；[withTranscription] = CFG-13 已配置（voice 受理即入队转写）。 */
    private fun openDb(withTranscription: Boolean = false): SqliteDatabase {
        val dir = Path.of("build", "test-data", "msgmedia-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        val mediaDir = dir.resolve("media").also { Files.createDirectories(it) }
        roots.add(dir)
        val database = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
        database.connection.prepareStatement(
            "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fingerprint', " +
                "'active', ?, ?)",
        ).use { statement ->
            statement.setString(1, testServerId)
            statement.setString(2, t0)
            statement.setString(3, t0)
            statement.executeUpdate()
        }
        transcription = if (withTranscription) {
            TranscriptionService(db = database, mediaDir = mediaDir, adapter = SimulatedTranscriptionAdapter())
        } else {
            null
        }
        media = MediaService(
            db = database, mediaDir = mediaDir, limits = limits, transcription = transcription,
        )
        db = database
        return database
    }

    @AfterEach
    fun cleanup() {
        db?.close()
        db = null
        media = null
        transcription = null
        roots.forEach { dir ->
            Files.walk(dir).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
        roots.clear()
    }

    private fun account(database: SqliteDatabase): String {
        seq += 1
        return AccountService(database).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号$seq").accountId
    }

    private fun establish(database: SqliteDatabase, requester: String, recipient: String, key: String) {
        val requests = RelationRequestService(database)
        val request = requests.send(requester, recipient, idempotencyKey = key, now = t0)
        requests.accept(request.requestId, recipient, now = t0)
    }

    private fun directConversation(database: SqliteDatabase, a: String, b: String): String =
        ConversationService(database).ensureDirect(a, b, now = t0).conversationId

    private fun <T> inTx(database: SqliteDatabase, block: (java.sql.Connection, Long) -> T): T =
        database.transaction { connection ->
            val serverSeq = ServerSequenceAllocator.next(connection, t0)
            block(connection, serverSeq)
        }

    /** 最小合法 PNG（8 字节签名 + IHDR 宽高），恒 33 字节。 */
    private fun pngBytes(width: Long, height: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (width shr 24).toByte(), (width shr 16).toByte(), (width shr 8).toByte(), width.toByte(),
            ),
        )
        out.write(
            byteArrayOf(
                (height shr 24).toByte(), (height shr 16).toByte(), (height shr 8).toByte(), height.toByte(),
            ),
        )
        out.write(byteArrayOf(0x08, 0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        return out.toByteArray()
    }

    /** 最小合法 WAV：16bit PCM 单声道 8000Hz，dataLength 字节静音载荷。 */
    private fun wavBytes(dataLength: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val riffSize = 36 + dataLength
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (riffSize and 0xFF).toByte(), ((riffSize shr 8) and 0xFF).toByte(),
                ((riffSize shr 16) and 0xFF).toByte(), ((riffSize shr 24) and 0xFF).toByte(),
            ),
        )
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x10, 0x00, 0x00, 0x00))
        out.write(
            byteArrayOf(
                0x01, 0x00, 0x01, 0x00,
                (8000 and 0xFF).toByte(), ((8000 shr 8) and 0xFF).toByte(), 0x00, 0x00,
                0x80.toByte(), 0x3E, 0x00, 0x00, // byteRate 16000
                0x02, 0x00, 0x10, 0x00,
            ),
        )
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(
            byteArrayOf(
                (dataLength and 0xFF).toByte(), ((dataLength shr 8) and 0xFF).toByte(),
                ((dataLength shr 16) and 0xFF).toByte(), ((dataLength shr 24) and 0xFF).toByte(),
            ),
        )
        out.write(ByteArray(dataLength))
        return out.toByteArray()
    }

    /** 上传并受理一张 available 图片（服务端权威尺寸 640x480）。 */
    private fun availableImage(database: SqliteDatabase, owner: String, width: Long = 640L, height: Long = 480L): String {
        val content = pngBytes(width, height)
        val asset = media!!.requestUpload(
            connection = database.connection, ownerAccountId = owner, mediaType = "image",
            format = "png", byteSize = content.size.toLong(), width = width, height = height,
            durationMs = null, source = Source.APP, credentialId = null, now = t0,
        )
        media!!.completeUpload(
            database.connection, asset.mediaId, owner, content, Source.APP, null, t0,
        )
        return asset.mediaId
    }

    /** 上传并受理一段 available 语音（1s，服务端权威时长 1000ms）。 */
    private fun availableVoice(database: SqliteDatabase, owner: String): String {
        val content = wavBytes(16000)
        val asset = media!!.requestUpload(
            connection = database.connection, ownerAccountId = owner, mediaType = "voice",
            format = "wav", byteSize = content.size.toLong(), width = null, height = null,
            durationMs = 1000, source = Source.APP, credentialId = null, now = t0,
        )
        media!!.completeUpload(
            database.connection, asset.mediaId, owner, content, Source.APP, null, t0,
        )
        return asset.mediaId
    }

    private fun sendMedia(
        database: SqliteDatabase,
        conversationId: String,
        sender: String,
        mediaId: String,
        forwardFrom: String? = null,
    ): Message = inTx(database) { connection, serverSeq ->
        MessageService(database).sendMedia(
            connection, conversationId, sender, mediaId, serverSeq, Source.APP, "cred-1",
            forwardFromMessageId = forwardFrom, now = t0,
        )
    }

    private fun sendText(
        database: SqliteDatabase,
        conversationId: String,
        sender: String,
        content: String,
        quotedMessageId: String? = null,
        quoteSummary: String? = null,
    ): Message = inTx(database) { connection, serverSeq ->
        MessageService(database).sendText(
            connection, conversationId, sender, content, serverSeq, Source.APP, "cred-1",
            quotedMessageId = quotedMessageId, quoteSummary = quoteSummary, now = t0,
        )
    }

    private fun recall(database: SqliteDatabase, messageId: String, caller: String) {
        inTx(database) { connection, serverSeq ->
            MessageLifecycleService(database).recall(
                connection, messageId, caller, serverSeq, Source.APP, "cred-1",
                windowSeconds = 120, now = t0,
            )
        }
    }

    private fun eventPayload(database: SqliteDatabase, type: String): String =
        database.connection.prepareStatement("SELECT payload FROM event WHERE event_type = ?").use { statement ->
            statement.setString(1, type)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getString(1)
            }
        }

    // ---------- 发送媒体消息：类型派生 / 引用行 / 事件载荷（FR-MED-006 / CHG-011） ----------

    @Test
    fun `send media message derives type writes reference row and emits created payload with media segment`() {
        val database = openDb()
        val alice = account(database)
        val bob = account(database)
        establish(database, alice, bob, "rel-1")
        val conversationId = directConversation(database, alice, bob)
        val mediaId = availableImage(database, alice)

        val sent = sendMedia(database, conversationId, alice, mediaId)

        // 类型由媒体派生、正文恒为空串（附录 F 媒体不写正文）
        sent.type shouldBe "image"
        sent.content shouldBe ""
        sent.quotedMessageId shouldBe null
        sent.forwardFromMessageId shouldBe null

        // M026 引用行：position=0（附录 F 排序位置）
        val ref = MessageService(database).mediaRefFor(sent.messageId)
        ref.shouldNotBeNull()
        ref.asset.mediaId shouldBe mediaId
        ref.position shouldBe 0L

        // message.created 载荷带 media 段（CHG-011 / 规格 211 行：受控媒体访问方式与必要元数据）
        val payload = eventPayload(database, "message.created")
        payload shouldContain "\"type\":\"image\""
        payload shouldContain "\"media\":{"
        payload shouldContain "\"media_id\":\"$mediaId\""
        payload shouldContain "\"position\":0"
        payload shouldContain "\"byte_size\":33"

        // 会话最近消息游标与消息行同事务刷新
        ConversationService(database).byId(conversationId).lastSeq shouldBe sent.serverSeq
    }

    // ---------- 发送守卫：非自有 / 未受理 / 不存在 / 非成员（OCH-3001 / OCH-1007） ----------

    @Test
    fun `media send guards reject unowned pending missing media and non member`() {
        val database = openDb()
        val alice = account(database)
        val bob = account(database)
        val carol = account(database)
        establish(database, alice, bob, "rel-1")
        establish(database, bob, carol, "rel-2")
        val conversationId = directConversation(database, alice, bob)
        val ownMedia = availableImage(database, alice)
        val bobMedia = availableImage(database, bob)

        // 非自有媒体（他人资源）→ OCH-3001 同形不暴露存在性
        shouldThrow<MediaAccessDeniedException> {
            sendMedia(database, conversationId, bob, ownMedia)
        }.errorCode shouldBe OchErrorCode.OCH_3001

        // 不存在资源 → 同形 OCH-3001
        shouldThrow<MediaAccessDeniedException> {
            sendMedia(database, conversationId, alice, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000")
        }

        // pending（未完成内容受理）→ OCH-1007
        val pendingContent = pngBytes(2L, 2L)
        val pending = media!!.requestUpload(
            connection = database.connection, ownerAccountId = alice, mediaType = "image",
            format = "png", byteSize = pendingContent.size.toLong(), width = 2, height = 2,
            durationMs = null, source = Source.APP, credentialId = null, now = t0,
        )
        shouldThrow<MessageFieldException> {
            sendMedia(database, conversationId, alice, pending.mediaId)
        }.message shouldContain "OCH-1007"

        // 非会话成员（carol 与 alice 无会话）在媒体守卫前被会话守卫拒绝
        shouldThrow<MessageNotMemberException> {
            sendMedia(database, conversationId, carol, bobMedia)
        }

        // bob 自有媒体正常发送（守卫不误伤合法路径）
        val bobConversation = directConversation(database, bob, carol)
        val sent = sendMedia(database, bobConversation, bob, bobMedia)
        sent.type shouldBe "image"
    }

    // ---------- 转发：复制引用行 / 保留来源 / 重校验媒体访问（FR-MSG-017 / D-A-068） ----------

    @Test
    fun `forward copies reference row keeps source and revalidates media access`() {
        val database = openDb()
        val alice = account(database)
        val bob = account(database)
        val carol = account(database)
        val dave = account(database)
        establish(database, alice, bob, "rel-1")
        establish(database, bob, carol, "rel-2")
        establish(database, carol, dave, "rel-3")
        val abConversation = directConversation(database, alice, bob)
        val bcConversation = directConversation(database, bob, carol)
        val cdConversation = directConversation(database, carol, dave)
        val mediaId = availableImage(database, alice)
        val original = sendMedia(database, abConversation, alice, mediaId)

        // bob（引用派生可读的接收方）转发收到的图片给 carol：复制引用行、保留来源、不复制文件
        val forwarded = sendMedia(database, bcConversation, bob, mediaId, forwardFrom = original.messageId)
        forwarded.type shouldBe "image"
        forwarded.forwardFromMessageId shouldBe original.messageId
        MessageService(database).mediaRefFor(forwarded.messageId).shouldNotBeNull().asset.mediaId shouldBe mediaId

        // carol 经新引用行派生授权读取同一媒体（授权随引用传播，附录 F）
        media!!.readContent(mediaId, carol).bytes shouldBe pngBytes(640L, 480L)

        // dave（与该媒体无任何引用关系）转发被拒：重新校验媒体访问权限（FR-MSG-017），
        // 非所有者且无引用 OCH-3001 同形
        shouldThrow<MediaAccessDeniedException> {
            sendMedia(database, cdConversation, dave, mediaId, forwardFrom = forwarded.messageId)
        }.errorCode shouldBe OchErrorCode.OCH_3001

        // 直接发送（非转发路径）他人媒体同样拒绝：引用面只有「自有」与「转发重校验」两个白名单入口
        shouldThrow<MediaAccessDeniedException> {
            sendMedia(database, bcConversation, bob, mediaId)
        }
    }

    // ---------- 引用派生授权：内容 / 元数据 / 转写段（AC-04 / D-A-067） ----------

    @Test
    fun `derived reference access authorizes participant for content metadata and transcription`() {
        val database = openDb(withTranscription = true)
        val alice = account(database)
        val bob = account(database)
        val carol = account(database)
        establish(database, alice, bob, "rel-1")
        val conversationId = directConversation(database, alice, bob)
        val mediaId = availableVoice(database, alice)

        // 语音受理即入队转写（T-P3-04）；发送语音消息后接收面扩至会话参与者（D-A-063）
        val sent = sendMedia(database, conversationId, alice, mediaId)
        sent.type shouldBe "voice"

        // 接收方实时派生鉴权：内容 / 元数据 / 转写段全部可查（AC-04：真人发语音，授权读取）
        media!!.metadataFor(mediaId, bob).mediaId shouldBe mediaId
        media!!.readContent(mediaId, bob).asset.sizeBytes shouldBe 16044L
        transcription!!.dispatchDue(t0) shouldBe 1
        transcription!!.forMedia(mediaId, bob)!!.state shouldBe "succeeded"

        // 无关账号（与该媒体无引用关系）同形 OCH-3001 不暴露存在性
        shouldThrow<MediaAccessDeniedException> { media!!.readContent(mediaId, carol) }
        shouldThrow<MediaAccessDeniedException> { media!!.metadataFor(mediaId, carol) }
        shouldThrow<MediaAccessDeniedException> { transcription!!.forMedia(mediaId, carol) }

        // 撤回标记不解除引用（附录 F）：接收方派生授权在撤回后仍然有效
        recall(database, sent.messageId, alice)
        media!!.readContent(mediaId, bob).asset.mediaId shouldBe mediaId
        transcription!!.forMedia(mediaId, bob)!!.state shouldBe "succeeded"
    }

    // ---------- OCH-4008：仍被引用的媒体所有者删除被拒（附录 F 引用计数） ----------

    @Test
    fun `owner delete of referenced media is rejected and recall does not lift the guard`() {
        val database = openDb()
        val alice = account(database)
        val bob = account(database)
        establish(database, alice, bob, "rel-1")
        val conversationId = directConversation(database, alice, bob)
        val referenced = availableImage(database, alice)
        val unreferenced = availableImage(database, alice)

        // 未被引用的媒体正常删除（既有口径不变）
        database.transaction { connection ->
            media!!.delete(connection, unreferenced, alice, Source.APP, null, t0)
        }

        // 仍被引用的媒体删除 → OCH-4008（附录 F 引用计数）
        val original = sendMedia(database, conversationId, alice, referenced)
        database.transaction { connection ->
            val exc = shouldThrow<MediaStillReferencedException> {
                media!!.delete(connection, referenced, alice, Source.APP, null, t0)
            }
            exc.errorCode shouldBe OchErrorCode.OCH_4008
        }

        // 撤回消息不解除引用（M026 引用不解除）：删除守卫持续生效
        recall(database, original.messageId, alice)
        database.transaction { connection ->
            shouldThrow<MediaStillReferencedException> {
                media!!.delete(connection, referenced, alice, Source.APP, null, t0)
            }
        }
    }

    // ---------- 引用快照占位（FR-MSG-016：媒体消息引用预览为按类型稳定文案） ----------

    @Test
    fun `quote snapshot of media messages uses typed placeholder and quote of media message works`() {
        val database = openDb()
        val alice = account(database)
        val bob = account(database)
        establish(database, alice, bob, "rel-1")
        val conversationId = directConversation(database, alice, bob)
        val mediaId = availableImage(database, alice)
        val original = sendMedia(database, conversationId, alice, mediaId)

        // 媒体消息快照取按类型稳定占位（正文恒空串不可作为快照，附录 F）
        MessageService.quoteSnapshotFor(original) shouldBe "[图片]"
        val voiceId = availableVoice(database, alice)
        val voiceMessage = sendMedia(database, conversationId, alice, voiceId)
        MessageService.quoteSnapshotFor(voiceMessage) shouldBe "[语音]"

        // 引用一条媒体消息：快照占位随引用行下发，原消息可读守卫放行（FR-MSG-016）
        val quoted = sendText(
            database, conversationId, bob, "看看这张图", quotedMessageId = original.messageId,
            quoteSummary = MessageService.quoteSnapshotFor(original),
        )
        quoted.quotedMessageId shouldBe original.messageId
        quoted.quoteSummary shouldBe "[图片]"
    }

    // ---------- FR-AUD-004：已成功转写的语音文本纳入搜索 ----------

    @Test
    fun `search matches transcribed voice text but not before settlement`() {
        val database = openDb(withTranscription = true)
        val alice = account(database)
        val bob = account(database)
        establish(database, alice, bob, "rel-1")
        val conversationId = directConversation(database, alice, bob)
        val voiceId = availableVoice(database, alice)
        sendText(database, conversationId, alice, "纯文字消息一条")
        val voiceMessage = sendMedia(database, conversationId, alice, voiceId)

        val lifecycle = MessageLifecycleService(database)

        // 转写尚未推进：语音消息不可被搜到（无 succeeded 文本）
        val before = lifecycle.search(bob, voiceId, beforeServerSeq = null, limit = 20)
        before.map { it.message.messageId } shouldBe emptyList()

        // 转写推进成功：按转写文本子串命中语音消息（模拟文本含 media=<id>）
        transcription!!.dispatchDue(t0) shouldBe 1
        val hits = lifecycle.search(bob, "media=$voiceId", beforeServerSeq = null, limit = 20)
        hits.map { it.message.messageId } shouldBe listOf(voiceMessage.messageId)

        // 文字搜索口径不变
        val textHits = lifecycle.search(bob, "纯文字", beforeServerSeq = null, limit = 20)
        textHits.map { it.message.content } shouldBe listOf("纯文字消息一条")
    }
}
