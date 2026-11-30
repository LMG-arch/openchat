package openchat.core.media

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
 * 媒体领域服务测试（T-P3-01 / FR-MED-001 / 004 / 005 / FR-ACC-003 / 计划书 5.2 媒体批次
 * 判据「20 MB 上限、类型校验、校验值、越权读取被拒」）。
 *
 * 判据锚点：
 * - 大小上限（CFG-11）：申请声明超限 OCH-5002 不受理；实测以服务端复核为准；
 * - 类型校验（FR-MED-001 / 规格 I.5）：实际封装由 MediaInspector 从字节魔数复核，伪造类型
 *   （声明与实际不符）与损坏文件 OCH-1006；类型 / 封装配对封闭清单 OCH-1006；
 * - 校验值（FR-MED-001）：SHA-256 服务端固化；同字节重传幂等成功，异字节 OCH-4001；
 * - 越权读取被拒（FR-MED-005）：非所有者 / 不存在 / 已删除同形 OCH-3001 不暴露存在性；
 * - 访问授权撤销：available 撤销移除文件并发射 media.access_revoked；pending 撤销无文件
 *   无校验值；重复撤销幂等不再发事件（每个资源只发一次）。
 */
class MediaServiceTest {

    private val roots = mutableListOf<Path>()
    private var seq = 0
    private val testServerId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999"
    private val t0 = "2026-11-14T08:00:00.000Z"

    /** 测试上限：单文件 64 KB / 语音 2 s / 单账号 128 KB（判据可在小数值上验证）。 */
    private val limits = MediaServiceLimits(
        maxFileBytes = 65536,
        maxVoiceSeconds = 2,
        storageBytesPerAccount = 131072,
    )

    private val dbs = mutableListOf<SqliteDatabase>()

    private fun openDb(): Pair<SqliteDatabase, Path> {
        val dir = Path.of("build", "test-data", "media-${System.nanoTime()}").toAbsolutePath()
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

    private fun service(db: SqliteDatabase, dir: Path): MediaService =
        MediaService(db = db, mediaDir = dir.resolve("media"), limits = limits)

    /** 最小合法 PNG（8 字节签名 + IHDR 宽高），解析器只消费这些结构；恒 33 字节。 */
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

    /** 最小合法 JPEG（SOI + APP0 + SOF0 段），高度在前宽度在后。 */
    private fun jpegBytes(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
        out.write("JFIF\u0000".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00))
        out.write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08))
        out.write(byteArrayOf((height shr 8).toByte(), height.toByte()))
        out.write(byteArrayOf((width shr 8).toByte(), width.toByte()))
        out.write(byteArrayOf(0x03, 0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01))
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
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

    private fun requestImage(
        db: SqliteDatabase,
        media: MediaService,
        owner: String,
        byteSize: Long = 100,
        width: Long = 320,
        height: Long = 240,
    ): MediaAsset = media.requestUpload(
        connection = db.connection,
        ownerAccountId = owner,
        mediaType = "image",
        format = "png",
        byteSize = byteSize,
        width = width,
        height = height,
        durationMs = null,
        source = Source.APP,
        credentialId = null,
        now = t0,
    )

    // ---------- 上传申请：上限 / 配对 / 配额守卫（FR-MED-004 第一步） ----------

    @Test
    fun `request upload guards file limit type pairing voice duration and storage quota`() {
        val (db, dir) = openDb()
        val media = service(db, dir)
        val owner = account(db)

        // 声明大小超 CFG-11 → OCH-5002
        shouldThrow<MediaTooLargeException> {
            requestImage(db, media, owner, byteSize = limits.maxFileBytes + 1)
        }.errorCode shouldBe openchat.contracts.error.OchErrorCode.OCH_5002

        // 类型 / 封装配对不在契约登记清单 → OCH-1006
        shouldThrow<MediaTypeNotSupportedException> {
            media.requestUpload(
                db.connection, owner, "image", "gif", 100, 1, 1, null, Source.APP, null, t0,
            )
        }
        shouldThrow<MediaTypeNotSupportedException> {
            media.requestUpload(
                db.connection, owner, "voice", "png", 100, null, null, 1000, Source.APP, null, t0,
            )
        }

        // voice 时长声明超 CFG-12 → OCH-1007（超长语音按输入错误拒绝，不自动裁剪）
        shouldThrow<MediaFieldException> {
            media.requestUpload(
                db.connection, owner, "voice", "wav", 100, null, null,
                limits.maxVoiceSeconds * 1000 + 1, Source.APP, null, t0,
            )
        }.message shouldContain "CFG-12"

        // image 携带 duration_ms / voice 携带 width（配对不一致）→ OCH-1007
        shouldThrow<MediaFieldException> {
            media.requestUpload(
                db.connection, owner, "image", "png", 100, 1, 1, 500, Source.APP, null, t0,
            )
        }
        shouldThrow<MediaFieldException> {
            media.requestUpload(
                db.connection, owner, "voice", "wav", 100, 1, null, 500, Source.APP, null, t0,
            )
        }

        // 单账号存储总量超 CFG-32 → OCH-5004（不删历史数据腾空间）：
        // 两次满额申请恰好占满 128 KB，第三次 1 字节申请越界
        val quotaOwner = account(db)
        requestImage(db, media, quotaOwner, byteSize = limits.maxFileBytes)
        requestImage(db, media, quotaOwner, byteSize = limits.maxFileBytes)
        shouldThrow<MediaStorageLimitException> {
            requestImage(db, media, quotaOwner, byteSize = 1)
        }.errorCode shouldBe openchat.contracts.error.OchErrorCode.OCH_5004

        // 合法申请：pending 行、校验值为空、storage_key 相对键不出服务端
        val asset = requestImage(db, media, owner)
        asset.status shouldBe "pending"
        asset.sha256 shouldBe null
        asset.storageKey shouldBe "originals/${asset.mediaId}"
        asset.sizeBytes shouldBe 100L
    }

    // ---------- 内容受理：实测校验 / 校验值 / 幂等（FR-MED-004 第二步 / FR-MED-001） ----------

    @Test
    fun `complete upload verifies actual size and type fixes checksum and overrides declared facts`() {
        val (db, dir) = openDb()
        val media = service(db, dir)
        val owner = account(db)
        val content = pngBytes(640L, 480L)

        // 实测大小与申请声明不一致 → OCH-1007（以实测为准，拒绝受理不产生脏数据）
        val undersized = requestImage(db, media, owner, byteSize = 100, width = 1, height = 1)
        shouldThrow<MediaFieldException> {
            media.completeUpload(
                db.connection, undersized.mediaId, owner, content, Source.APP, null, t0,
            )
        }.message shouldContain "不一致"

        // 伪造类型：声明 png 实为 jpeg → OCH-1006（魔数复核不采信自报）
        val forged = requestImage(
            db, media, owner, byteSize = jpegBytes(320, 240).size.toLong(), width = 1, height = 1,
        )
        shouldThrow<MediaTypeNotSupportedException> {
            media.completeUpload(
                db.connection, forged.mediaId, owner, jpegBytes(320, 240), Source.APP, null, t0,
            )
        }

        // 合法受理：尺寸 / 校验值以服务端解析为权威，声明值（1x1）被覆盖
        val asset = requestImage(db, media, owner, byteSize = content.size.toLong(), width = 1, height = 1)
        val completed = media.completeUpload(
            db.connection, asset.mediaId, owner, content, Source.APP, null, t0,
        )
        completed.status shouldBe "available"
        completed.width shouldBe 640L
        completed.height shouldBe 480L
        completed.sha256.shouldNotBeNull()
        completed.sha256!! shouldBe MediaService.sha256Hex(content)

        // 受控存储：文件恰在数据根 media/originals/ 下（FR-ACC-003）
        val stored = dir.resolve("media").resolve(completed.storageKey)
        Files.readAllBytes(stored) shouldBe content

        // media.upload_completed 同事务发射，载荷含校验值
        eventCount(db, "media.upload_completed") shouldBe 1
        eventPayload(db, "media.upload_completed") shouldContain completed.sha256!!

        // 同字节重传幂等成功（FR-MED-004 可恢复重传），不产生第二条事件
        val replayed = media.completeUpload(
            db.connection, asset.mediaId, owner, content, Source.APP, null, t0,
        )
        replayed.sha256 shouldBe completed.sha256
        eventCount(db, "media.upload_completed") shouldBe 1

        // 异字节重传 → OCH-4001 幂等冲突
        shouldThrow<MediaContentConflictException> {
            media.completeUpload(
                db.connection, asset.mediaId, owner, pngBytes(1L, 1L), Source.APP, null, t0,
            )
        }.errorCode shouldBe openchat.contracts.error.OchErrorCode.OCH_4001
    }

    @Test
    fun `voice upload parses duration server side and rejects over limit or corrupted audio`() {
        val (db, dir) = openDb()
        val media = service(db, dir)
        val owner = account(db)

        // 服务端解析时长为权威（16000B/s，data 32000B → 恰 2000ms，与声明一致复核通过）
        val asset = media.requestUpload(
            db.connection, owner, "voice", "wav", wavBytes(32000).size.toLong(), null, null,
            2000, Source.APP, null, t0,
        )
        val completed = media.completeUpload(
            db.connection, asset.mediaId, owner, wavBytes(32000), Source.APP, null, t0,
        )
        completed.durationMs shouldBe 2000L
        completed.width.shouldBeNull()
        completed.height.shouldBeNull()

        // 受理时实测时长超 CFG-12 → OCH-1007（服务端解析复核，不自动裁剪）：
        // 声明 1000ms 在限内，实际内容 32016B → 2001ms 超限
        val over = media.requestUpload(
            db.connection, owner, "voice", "wav", wavBytes(32016).size.toLong(), null, null,
            1000, Source.APP, null, t0,
        )
        shouldThrow<MediaFieldException> {
            media.completeUpload(
                db.connection, over.mediaId, owner, wavBytes(32016), Source.APP, null, t0,
            )
        }.message shouldContain "CFG-12"

        // 损坏音频（fmt 采样率字段被破坏）→ OCH-1006
        val corruptAsset = media.requestUpload(
            db.connection, owner, "voice", "wav", wavBytes(32000).size.toLong(), null, null,
            2000, Source.APP, null, t0,
        )
        val corrupted = wavBytes(32000).also {
            it[28] = 0x00; it[29] = 0x00; it[30] = 0x00; it[31] = 0x00
        }
        shouldThrow<MediaTypeNotSupportedException> {
            media.completeUpload(
                db.connection, corruptAsset.mediaId, owner, corrupted, Source.APP, null, t0,
            )
        }
    }

    @Test
    fun `failed completion leaves no dirty residue and row stays retryable`() {
        val (db, dir) = openDb()
        val media = service(db, dir)
        val owner = account(db)
        // 损坏内容（PNG 签名被破坏）：受理被拒后无文件落盘、行停留 pending 可重试
        // （规格 I.5 不产生脏残留；M024 pending 行无校验值）
        val corrupted = pngBytes(1L, 1L).also { it[0] = 0x00 }
        val asset = requestImage(db, media, owner, byteSize = corrupted.size.toLong())
        shouldThrow<MediaTypeNotSupportedException> {
            media.completeUpload(db.connection, asset.mediaId, owner, corrupted, Source.APP, null, t0)
        }
        Files.exists(dir.resolve("media").resolve(asset.storageKey)) shouldBe false
        media.byId(asset.mediaId).status shouldBe "pending"
        // 同一 media_id 修复内容后可完成（受理失败不消耗申请）
        val fixed = pngBytes(5L, 6L)
        val retried = media.completeUpload(
            db.connection, asset.mediaId, owner,
            fixed, Source.APP, null, t0,
        )
        retried.status shouldBe "available"
        retried.width shouldBe 5L
    }

    @Test
    fun `residual file from uncommitted completion is atomically replaced on retransmission`() {
        val (db, dir) = openDb()
        val media = service(db, dir)
        val owner = account(db)
        val content = pngBytes(7L, 9L)
        val asset = requestImage(db, media, owner, byteSize = content.size.toLong())

        // 模拟「文件已写、受理事务提交失败」留下的残留（KDoc 自愈契约，D-A-437）：
        // DB 行仍 pending，磁盘已有无 DB 行的同名文件。残留比本次内容更长——
        // 若实现改为 CREATE_NEW 则重传直接失败；若漏截断则成功但留下尾部旧字节。
        val target = dir.resolve("media").resolve(asset.storageKey)
        Files.createDirectories(target.parent)
        val residual = ByteArray(content.size + 64) { 0x5A }
        Files.write(target, residual)
        media.byId(asset.mediaId).status shouldBe "pending"

        // 重传同一 media_id：按相同 storage_key 原子覆盖替换，行转 available、事件恰一条
        val completed = media.completeUpload(
            db.connection, asset.mediaId, owner, content, Source.APP, null, t0,
        )
        completed.status shouldBe "available"
        completed.sha256 shouldBe MediaService.sha256Hex(content)
        Files.readAllBytes(target) shouldBe content
        eventCount(db, "media.upload_completed") shouldBe 1
    }

    // ---------- 受控读取：越权被拒（FR-MED-005 / 计划书 5.2 判据） ----------

    @Test
    fun `controlled read denies non owner missing and deleted resources the same way`() {
        val (db, dir) = openDb()
        val media = service(db, dir)
        val owner = account(db)
        val outsider = account(db)
        val asset = requestImage(db, media, owner, byteSize = pngBytes(2L, 3L).size.toLong())
        val content = pngBytes(2L, 3L)
        media.completeUpload(db.connection, asset.mediaId, owner, content, Source.APP, null, t0)

        // 非所有者：同形 OCH-3001（不暴露资源存在性）
        shouldThrow<MediaAccessDeniedException> {
            media.readContent(asset.mediaId, outsider)
        }.errorCode shouldBe openchat.contracts.error.OchErrorCode.OCH_3001
        shouldThrow<MediaAccessDeniedException> {
            media.metadataFor(asset.mediaId, outsider)
        }

        // 不存在：与越权同形
        shouldThrow<MediaAccessDeniedException> {
            media.readContent("01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000", outsider)
        }

        // pending 内容不可读（受理前无内容）
        val pending = requestImage(db, media, owner)
        shouldThrow<MediaAccessDeniedException> {
            media.readContent(pending.mediaId, owner)
        }

        // 撤销后所有者读取也同形拒绝
        media.delete(db.connection, asset.mediaId, owner, Source.APP, null, t0)
        shouldThrow<MediaAccessDeniedException> {
            media.readContent(asset.mediaId, owner)
        }
        shouldThrow<MediaAccessDeniedException> {
            media.metadataFor(asset.mediaId, owner)
        }

        // 所有者正常路径：元数据 + 内容 + 校验值
        val live = requestImage(db, media, owner, byteSize = pngBytes(2L, 3L).size.toLong())
        media.completeUpload(db.connection, live.mediaId, owner, content, Source.APP, null, t0)
        media.metadataFor(live.mediaId, owner).mediaId shouldBe live.mediaId
        val read = media.readContent(live.mediaId, owner)
        read.bytes shouldBe content
        read.asset.sha256 shouldBe MediaService.sha256Hex(content)
    }

    // ---------- 访问授权撤销（FR-MED-005 撤销面 / media.access_revoked） ----------

    @Test
    fun `delete revokes access removes file and is idempotent`() {
        val (db, dir) = openDb()
        val media = service(db, dir)
        val owner = account(db)
        val asset = requestImage(db, media, owner, byteSize = pngBytes(2L, 2L).size.toLong())
        media.completeUpload(
            db.connection, asset.mediaId, owner, pngBytes(2L, 2L), Source.APP, null, t0,
        )
        val target = dir.resolve("media").resolve(asset.storageKey)
        Files.exists(target) shouldBe true

        // available 撤销：行保留（status=deleted 审计不覆盖原记录）、文件移除、事件发射
        val revoked = media.delete(db.connection, asset.mediaId, owner, Source.APP, null, t0)
        revoked.status shouldBe "deleted"
        revoked.sha256.shouldNotBeNull() // 行保留审计：available 撤销固化校验值不变
        Files.exists(target) shouldBe false
        eventCount(db, "media.access_revoked") shouldBe 1
        eventPayload(db, "media.access_revoked") shouldContain asset.mediaId

        // 重复撤销幂等：不再发事件（每个资源只发一次）
        media.delete(db.connection, asset.mediaId, owner, Source.APP, null, t0)
        eventCount(db, "media.access_revoked") shouldBe 1

        // pending 撤销：撤销的是上传授权本身——无文件无校验值，同样发射事件
        val pending = requestImage(db, media, owner)
        val pendingRevoked = media.delete(db.connection, pending.mediaId, owner, Source.APP, null, t0)
        pendingRevoked.status shouldBe "deleted"
        pendingRevoked.sha256.shouldBeNull() // M024 CHECK 允许 deleted 携带 NULL 校验值
        Files.exists(dir.resolve("media").resolve(pending.storageKey)) shouldBe false
        eventCount(db, "media.access_revoked") shouldBe 2

        // 撤销后存储配额释放：可重新申请大额资源（CFG-32 按未删除行汇总）
        media.storageBytesFor(owner) shouldBe 0
        requestImage(db, media, owner, byteSize = limits.maxFileBytes)
    }
}
