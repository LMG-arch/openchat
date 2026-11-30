package openchat.core.media

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.adapters.mediaasr.SimulatedTranscriptionAdapter
import openchat.adapters.mediaasr.TranscriptionAdapter
import openchat.adapters.mediaasr.TranscriptionRegistry
import openchat.adapters.mediaasr.TranscriptionRequest
import openchat.adapters.mediaasr.TranscriptionResult
import openchat.contracts.model.Source
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * 语音转写任务服务测试（T-P3-04 / FR-AUD-004 / 005 / 006 / 规格 13.3 / 附录 E 状态机）。
 *
 * 判据锚点：
 * - 状态机（FR-AUD-004 / 附录 E）：待处理 → 处理中 → 成功 / 失败 / 不支持；状态与字段
 *   一致性由 M025 表级 CHECK 固化；
 * - 转写失败不破坏原媒体（FR-AUD-005 计划书判据）：失败终态后原 media_asset 行仍
 *   available、受控文件仍在、逐字节可读；
 * - 事件语义（D-A-063）：成功发射 message.transcription_completed（含文本）；非成功
 *   终态统一发射 message.transcription_failed，payload.status 区分 failed / unsupported；
 * - CFG-13 空值合法降级：不产生任务行，语音照常收发。
 */
class TranscriptionServiceTest {

    private val roots = mutableListOf<Path>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T08:00:00.000Z"

    private val limits = MediaServiceLimits(
        maxFileBytes = 65536,
        maxVoiceSeconds = 2,
        storageBytesPerAccount = 131072,
    )

    private val dbs = mutableListOf<SqliteDatabase>()

    private fun openDb(): Pair<SqliteDatabase, Path> {
        val dir = Path.of("build", "test-data", "transcription-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        val db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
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
        return db to dir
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

    private fun account(db: SqliteDatabase): String {
        seq += 1
        return AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "账号$seq").accountId
    }

    /** 最小合法 WAV：16bit PCM 单声道 8000Hz（byteRate 16000B/s），静音载荷。 */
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

    private fun transcription(db: SqliteDatabase, dir: Path, adapter: TranscriptionAdapter?): TranscriptionService =
        TranscriptionService(db = db, mediaDir = dir.resolve("media"), adapter = adapter)

    private fun mediaService(db: SqliteDatabase, dir: Path, transcriptionService: TranscriptionService?): MediaService =
        MediaService(db = db, mediaDir = dir.resolve("media"), limits = limits, transcription = transcriptionService)

    /** 完成一个 voice 媒体的两步上传（服务端解析时长 = dataLength/16 ms）。 */
    private fun completedVoice(
        db: SqliteDatabase,
        dir: Path,
        owner: String,
        transcriptionService: TranscriptionService?,
    ): MediaAsset {
        val media = mediaService(db, dir, transcriptionService)
        val content = wavBytes(16000) // 1 s @8000Hz 16bit
        val asset = media.requestUpload(
            db.connection, owner, "voice", "wav", content.size.toLong(), null, null,
            1000, Source.APP, null, t0,
        )
        return media.completeUpload(db.connection, asset.mediaId, owner, content, Source.APP, null, t0)
    }

    private fun row(db: SqliteDatabase, mediaId: String): TranscriptionTask? =
        db.connection.prepareStatement(
            "SELECT media_id, state, text, reason, adapter, created_at, updated_at, row_version " +
                "FROM media_transcription WHERE media_id = ?",
        ).use { statement ->
            statement.setString(1, mediaId)
            statement.executeQuery().use { rs ->
                if (!rs.next()) return null
                TranscriptionTask(
                    mediaId = rs.getString("media_id"),
                    state = rs.getString("state"),
                    text = rs.getString("text"),
                    reason = rs.getString("reason"),
                    adapter = rs.getString("adapter"),
                    createdAt = rs.getString("created_at"),
                    updatedAt = rs.getString("updated_at"),
                    rowVersion = rs.getLong("row_version"),
                    ownerAccountId = "-",
                    assetSource = Source.APP,
                )
            }
        }

    private fun eventCount(db: SqliteDatabase, type: String): Long =
        db.connection.prepareStatement("SELECT COUNT(*) FROM event WHERE event_type = ?").use { statement ->
            statement.setString(1, type)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }

    private fun eventPayload(db: SqliteDatabase, type: String): String =
        db.connection.prepareStatement("SELECT payload FROM event WHERE event_type = ?").use { statement ->
            statement.setString(1, type)
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getString(1)
            }
        }

    @Test
    fun `voice completion enqueues pending task but image and disabled adapter do not`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val ts = transcription(db, dir, SimulatedTranscriptionAdapter())
        val media = mediaService(db, dir, ts)

        // voice 完成 → pending 任务行（附录 E 起点，与 available 同事务）
        val voice = completedVoice(db, dir, owner, ts)
        val task = row(db, voice.mediaId)
        task.shouldNotBeNull()
        task.state shouldBe "pending"
        task.adapter shouldBe SimulatedTranscriptionAdapter.IDENTIFIER

        // image 完成 → 无任务行（转写只针对 voice）
        val imageOwner = account(db)
        val image = media.requestUpload(
            db.connection, imageOwner, "image", "png", 33, 1, 1, null, Source.APP, null, t0,
        )
        media.completeUpload(db.connection, image.mediaId, imageOwner, pngBytes(1, 1), Source.APP, null, t0)
        row(db, image.mediaId).shouldBeNull()

        // CFG-13 未配置（adapter = null）→ 不入队，语音照常受理（合法降级）
        val disabledOwner = account(db)
        val disabledVoice = completedVoice(db, dir, disabledOwner, null)
        disabledVoice.status shouldBe "available"
        row(db, disabledVoice.mediaId).shouldBeNull()
    }

    @Test
    fun `dispatch succeeds fixes text and emits transcription_completed with media intact`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val ts = transcription(db, dir, SimulatedTranscriptionAdapter())
        val media = mediaService(db, dir, ts)
        val voice = completedVoice(db, dir, owner, ts)
        val shaBefore = voice.sha256

        ts.dispatchDue(t0) shouldBe 1

        val task = row(db, voice.mediaId).shouldNotBeNull()
        task.state shouldBe "succeeded"
        task.text.shouldNotBeNull().shouldContain("[simulated]")
        task.reason.shouldBeNull()
        // 模拟适配器确定性：同字节内容产出同文本（本地模拟支持完整开发测试，规格 666 行）
        ts.dispatchDue(t0) shouldBe 0
        row(db, voice.mediaId).shouldNotBeNull().text shouldBe task.text

        // FR-AUD-005：转写不破坏原媒体——行仍 available、校验值不变、逐字节可读
        val after = media.byId(voice.mediaId)
        after.status shouldBe "available"
        after.sha256 shouldBe shaBefore
        media.readContent(voice.mediaId, owner).bytes shouldBe wavBytes(16000)

        // 事件语义：completed 一次，载荷含 media_id / status / text / adapter
        eventCount(db, "message.transcription_completed") shouldBe 1
        eventCount(db, "message.transcription_failed") shouldBe 0
        eventPayload(db, "message.transcription_completed").shouldContain("\"status\":\"succeeded\"")
        eventPayload(db, "message.transcription_completed").shouldContain("\"media_id\":\"${voice.mediaId}\"")
        eventPayload(db, "message.transcription_completed").shouldContain("\"text\":")
    }

    @Test
    fun `adapter failure keeps original voice readable and emits transcription_failed`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val failing = object : TranscriptionAdapter {
            override val id = "simulated"
            override fun transcribe(request: TranscriptionRequest): TranscriptionResult =
                TranscriptionResult.Failed("模拟转写失败（测试注入）")
        }
        val ts = transcription(db, dir, failing)
        val media = mediaService(db, dir, ts)
        val voice = completedVoice(db, dir, owner, ts)

        ts.dispatchDue(t0) shouldBe 1

        val task = row(db, voice.mediaId).shouldNotBeNull()
        task.state shouldBe "failed"
        task.reason shouldBe "模拟转写失败（测试注入）"
        task.text.shouldBeNull()

        // FR-AUD-005 计划书判据：转写失败不破坏原媒体、Agent 权限允许时仍可获取音频
        val after = media.byId(voice.mediaId)
        after.status shouldBe "available"
        media.readContent(voice.mediaId, owner).bytes shouldBe wavBytes(16000)

        eventCount(db, "message.transcription_completed") shouldBe 0
        eventCount(db, "message.transcription_failed") shouldBe 1
        eventPayload(db, "message.transcription_failed").shouldContain("\"status\":\"failed\"")
        eventPayload(db, "message.transcription_failed").shouldContain("\"reason\":")
        // 终态不重派：失败为终态（状态机无重试态），下一轮零处理
        ts.dispatchDue(t0) shouldBe 0
        eventCount(db, "message.transcription_failed") shouldBe 1
    }

    @Test
    fun `unsafe storage key is rejected before reading outside media dir`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val recorded = mutableListOf<TranscriptionRequest>()
        val recorder = object : TranscriptionAdapter {
            override val id = "recording"
            override fun transcribe(request: TranscriptionRequest): TranscriptionResult {
                recorded += request
                return TranscriptionResult.Text("不应被调用")
            }
        }
        val ts = transcription(db, dir, recorder)
        val media = mediaService(db, dir, ts)
        val voice = completedVoice(db, dir, owner, ts)

        // 数据根目录内、受控媒体目录之外的文件；盘符绝对路径可通过 storage_key 的
        // schema CHECK（不拦盘符），但必须被 MediaStorageKey 守卫拒绝（D-A-428 同族）。
        // 文件名不带扩展名：schema CHECK 的 `NOT GLOB '*[..]*'` 实际按字符类拒绝任何含 `.`
        // 的键，故用无点号的绝对路径构造「CHECK 放行、守卫必须拦截」的残余面。
        val outside = dir.resolve("outside-secret").toAbsolutePath()
        val outsideBytes = "OUTSIDE-MEDIA-DIR-CONTENT".toByteArray()
        Files.write(outside, outsideBytes)
        db.connection.prepareStatement(
            "UPDATE media_asset SET storage_key = ? WHERE media_id = ?",
        ).use { statement ->
            statement.setString(1, outside.toString().replace('\\', '/'))
            statement.setString(2, voice.mediaId)
            statement.executeUpdate()
        }

        ts.dispatchDue(t0) shouldBe 1

        val task = row(db, voice.mediaId).shouldNotBeNull()
        task.state shouldBe "failed"
        task.reason.shouldNotBeNull().shouldContain("受控存储键不安全")
        // 越界键不得被读取，更不得把包外内容交给适配器
        recorded.size shouldBe 0
        Files.readAllBytes(outside) shouldBe outsideBytes
        media.byId(voice.mediaId).status shouldBe "available"
        eventCount(db, "message.transcription_failed") shouldBe 1
    }

    @Test
    fun `normal storage key still reaches the adapter`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val recorded = mutableListOf<TranscriptionRequest>()
        val recorder = object : TranscriptionAdapter {
            override val id = "recording"
            override fun transcribe(request: TranscriptionRequest): TranscriptionResult {
                recorded += request
                return TranscriptionResult.Text("正常转写")
            }
        }
        val ts = transcription(db, dir, recorder)
        val media = mediaService(db, dir, ts)
        val voice = completedVoice(db, dir, owner, ts)

        ts.dispatchDue(t0) shouldBe 1

        recorded.size shouldBe 1
        recorded.single().mediaId shouldBe voice.mediaId
        recorded.single().content shouldBe wavBytes(16000)
        row(db, voice.mediaId).shouldNotBeNull().state shouldBe "succeeded"
    }

    @Test
    fun `unsupported result emits transcription_failed with unsupported status`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val unsupported = object : TranscriptionAdapter {
            override val id = "simulated"
            override fun transcribe(request: TranscriptionRequest): TranscriptionResult =
                TranscriptionResult.Unsupported("适配器不支持 mp4 封装语音（测试注入）")
        }
        val ts = transcription(db, dir, unsupported)
        completedVoice(db, dir, owner, ts)

        ts.dispatchDue(t0) shouldBe 1

        eventCount(db, "message.transcription_failed") shouldBe 1
        eventPayload(db, "message.transcription_failed").shouldContain("\"status\":\"unsupported\"")
        eventPayload(db, "message.transcription_failed").shouldContain("不支持")
    }

    @Test
    fun `enqueue is idempotent per media and crash leftover processing rows are re-dispatched`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val ts = transcription(db, dir, SimulatedTranscriptionAdapter())
        val voice = completedVoice(db, dir, owner, ts)

        // 入队幂等（事务重试 / 重传重复触发不覆盖既有行）
        ts.enqueue(db.connection, voice.mediaId, t0)
        db.connection.prepareStatement("SELECT COUNT(*) FROM media_transcription").use { statement ->
            statement.executeQuery().use { rs ->
                rs.next()
                rs.getLong(1) shouldBe 1
            }
        }

        // 崩溃遗留 processing 行（D-A-049 Webhook delivering 同口径）：下一轮重取并终态化
        db.connection.prepareStatement(
            "UPDATE media_transcription SET state = 'processing' WHERE media_id = ?",
        ).use { statement ->
            statement.setString(1, voice.mediaId)
            statement.executeUpdate()
        }
        ts.dispatchDue(t0) shouldBe 1
        row(db, voice.mediaId).shouldNotBeNull().state shouldBe "succeeded"
    }

    @Test
    fun `forMedia authorizes owner realtime and missing row returns null`() {
        val (db, dir) = openDb()
        val owner = account(db)
        val other = account(db)
        val ts = transcription(db, dir, SimulatedTranscriptionAdapter())

        // image 媒体无任务行 → null
        val imageOwner = account(db)
        val media = mediaService(db, dir, ts)
        val image = media.requestUpload(db.connection, imageOwner, "image", "png", 33, 1, 1, null, Source.APP, null, t0)
        media.completeUpload(db.connection, image.mediaId, imageOwner, pngBytes(1, 1), Source.APP, null, t0)
        ts.forMedia(image.mediaId, imageOwner).shouldBeNull()

        val voice = completedVoice(db, dir, owner, ts)
        ts.forMedia(voice.mediaId, owner).shouldNotBeNull().state shouldBe "pending"

        // 非所有者同形 OCH-3001（与 metadataFor 同口径，不暴露存在性）
        val denied = shouldThrow<MediaAccessDeniedException> { ts.forMedia(voice.mediaId, other) }
        denied.message.shouldContain("媒体资源不可访问")

        // 已删除同形拒绝（撤销后任务状态不再可读）
        media.delete(db.connection, voice.mediaId, owner, Source.APP, null, t0)
        shouldThrow<MediaAccessDeniedException> { ts.forMedia(voice.mediaId, owner) }
    }

    @Test
    fun `stranded task of deleted voice terminates without adapter call`() {
        val (db, dir) = openDb()
        val owner = account(db)
        var calls = 0
        val counting = object : TranscriptionAdapter {
            override val id = "simulated"
            override fun transcribe(request: TranscriptionRequest): TranscriptionResult {
                calls += 1
                return TranscriptionResult.Text("不应被调用")
            }
        }
        val ts = transcription(db, dir, counting)
        val media = mediaService(db, dir, ts)
        val voice = completedVoice(db, dir, owner, ts)
        // 媒体撤销后任务仍 pending → 轮次直接终止为 failed，不调用适配器
        media.delete(db.connection, voice.mediaId, owner, Source.APP, null, t0)

        ts.dispatchDue(t0) shouldBe 1
        calls shouldBe 0
        row(db, voice.mediaId).shouldNotBeNull().state shouldBe "failed"

        eventCount(db, "message.transcription_failed") shouldBe 1
        eventPayload(db, "message.transcription_failed").shouldContain("\"status\":\"failed\"")
    }

    @Test
    fun `registry rejects unregistered adapter identifier and simulated adapter is deterministic`() {
        val unknown = shouldThrow<IllegalStateException> { TranscriptionRegistry.require("nonexistent") }
        unknown.message.shouldContain("可用值: simulated")

        val adapter = TranscriptionRegistry.require("simulated")
        val request = TranscriptionRequest(
            mediaId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0001",
            format = "wav",
            durationMs = 1000,
            content = wavBytes(16000),
        )
        val first = adapter.transcribe(request)
        val second = adapter.transcribe(request)
        (first as TranscriptionResult.Text).text shouldBe (second as TranscriptionResult.Text).text
    }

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
}
