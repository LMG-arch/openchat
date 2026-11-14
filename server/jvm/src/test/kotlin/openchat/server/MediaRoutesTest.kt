package openchat.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import openchat.adapters.mediaasr.SimulatedTranscriptionAdapter
import openchat.core.account.AccountService
import openchat.core.account.ActorType
import openchat.core.account.RegisterChannel
import openchat.core.auth.AgentCredentialService
import openchat.core.auth.DeviceSessionService
import openchat.core.infra.ApiRequestAuditWriter
import openchat.core.infra.CallerAuthResolver
import openchat.core.infra.RateLimiter
import openchat.core.infra.ResourceProtectionBus
import openchat.core.infra.WriteIdempotencyService
import openchat.core.infra.WritePipeline
import openchat.core.conversation.ConversationService
import openchat.core.infra.ServerSequenceAllocator
import openchat.core.message.MessageService
import openchat.core.relation.RelationRequestService
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.core.media.TranscriptionService
import openchat.contracts.model.Source
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * `/api/app/v1` 与 `/api/agent/v1` 媒体路由测试（T-P3-01 / FG-11 / CT-11 /
 * FR-MED-001 / 004 / 005 / 006 前置 / 手册 2.12 R06）。
 *
 * 判据锚点：
 * - 两步上传经 HTTP 全链路：申请（JSON）→ 受理（octet-stream 实测字节）→ 元数据 →
 *   内容受控读取（X-Openchat-Media-Sha256 校验值响应头）→ 撤销后同形拒绝；
 * - 大小上限（CFG-11）：Content-Length 预检与流式封顶 OCH-5002，不读入超限体内存；
 * - 类型校验：伪造封装（声明与实际不符）OCH-1006；越权读取 OCH-3001 同形不暴露存在性；
 * - 双入口共用同一实现（mediaV1）：Agent 面仅 Agent 凭证（设备会话 OCH-2001），
 *   App 面接受设备会话与 Agent 凭证；source 按真实调用面留痕（R06 / CT-21 前置）。
 */
class MediaRoutesTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
    private var seq = 0
    private val t0 = "2026-11-14T09:00:00.000Z"

    /** 测试上限：单文件 64 KB / 语音 2 s / 单账号 128 KB。 */
    private val limits = MediaServiceLimits(65536, 2, 131072)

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

    /** 最小合法 PNG（恒 33 字节，8 字节签名 + IHDR 宽高）。 */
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

    /** 最小合法 JPEG（SOI + APP0 + SOF0）。 */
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

    private inner class Stack(private val withTranscription: Boolean = false) {
        val db: SqliteDatabase
        val credentials: AgentCredentialService
        val accountA: String
        val accountB: String
        val deviceTokenA: String
        val deviceTokenB: String
        val agentTokenA: String
        val conversationId: String
        val mediaDir: Path = Path.of("build", "test-data", "mediaroutes-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }

        /** CFG-13 装配的转写任务服务（T-P3-04）；null = 未启用转写（既有用例口径不变）。 */
        val transcription: TranscriptionService?

        init {
            val dir = Path.of("build", "test-data", "mediaroutes-${System.nanoTime()}").toAbsolutePath()
            Files.createDirectories(dir)
            roots.add(dir)
            db = SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test")).also { dbs.add(it) }
            db.connection.prepareStatement(
                "INSERT INTO server_identity (id, server_id, identity_public_key, cert_fingerprint, " +
                    "status, created_at, updated_at) VALUES (1, ?, 'test-public-key', 'test-fp', " +
                    "'active', ?, ?)",
            ).use { statement ->
                statement.setString(1, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c9999")
                statement.setString(2, t0)
                statement.setString(3, t0)
                statement.executeUpdate()
            }
            accountA = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            accountB = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            val requests = RelationRequestService(db)
            val request = requests.send(accountA, accountB, idempotencyKey = "rel-key", now = t0)
            requests.accept(request.requestId, accountB, now = t0)
            conversationId = ConversationService(db).ensureDirect(accountA, accountB, now = t0)
                .conversationId
            deviceTokenA = DeviceSessionService(db).issue(
                accountA, deviceId = "device-media", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            deviceTokenB = DeviceSessionService(db).issue(
                accountB, deviceId = "device-media-b", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            credentials = AgentCredentialService(db)
            agentTokenA = credentials.issue(
                accountA, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            transcription = if (withTranscription) {
                TranscriptionService(db = db, mediaDir = mediaDir, adapter = SimulatedTranscriptionAdapter())
            } else {
                null
            }
        }

        /** 装配 App 面 + Agent 面媒体路由（生产装配口径：两入口共用 mediaV1）。 */
        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val appResolver = CallerAuthResolver(credentials, DeviceSessionService(db))
            val agentResolver = CallerAuthResolver(credentials, DeviceSessionService(db), agentOnly = true)
            val media = MediaService(
                db = db,
                mediaDir = mediaDir,
                limits = limits,
                transcription = transcription,
            )
            test.application {
                routing {
                    mediaAppV1(
                        pipeline = WritePipeline(
                            db = db,
                            authResolver = appResolver,
                            idempotency = WriteIdempotencyService(db),
                            audit = ApiRequestAuditWriter(),
                            rateLimiter = rateLimiter,
                            protectionBus = ResourceProtectionBus(),
                            idempotencyTtlSeconds = 1800,
                            retryAfterSeconds = 30,
                            sourceTagEnabled = true,
                        ),
                        rateLimiter = rateLimiter,
                        authResolver = appResolver,
                        media = media,
                        limits = limits,
                        sourceTagEnabled = true,
                        transcription = transcription,
                    )
                    mediaAgentV1(
                        pipeline = WritePipeline(
                            db = db,
                            authResolver = agentResolver,
                            idempotency = WriteIdempotencyService(db),
                            audit = ApiRequestAuditWriter(),
                            rateLimiter = rateLimiter,
                            protectionBus = ResourceProtectionBus(),
                            idempotencyTtlSeconds = 1800,
                            retryAfterSeconds = 30,
                            sourceTagEnabled = true,
                        ),
                        rateLimiter = rateLimiter,
                        authResolver = agentResolver,
                        media = media,
                        limits = limits,
                        sourceTagEnabled = true,
                        transcription = transcription,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.requestUpload(
        path: String,
        token: String,
        mediaType: String,
        format: String,
        byteSize: Int,
        idempotencyKey: String = "up-${System.nanoTime()}",
        version: String? = "v1",
        width: Long? = 320,
        height: Long? = 240,
        durationMs: Long? = 1000,
    ): HttpResponse = post(path) {
        header(HttpHeaders.Authorization, "Bearer $token")
        version?.let { header("X-Openchat-Api-Version", it) }
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        val dims = when (mediaType) {
            "image" -> ""","width":$width,"height":$height"""
            "voice" -> ""","duration_ms":$durationMs"""
            else -> ""
        }
        setBody("""{"media_type":"$mediaType","format":"$format","byte_size":$byteSize$dims}""")
    }

    private suspend fun HttpClient.uploadContent(
        path: String,
        token: String,
        mediaId: String,
        content: ByteArray,
        idempotencyKey: String = "done-${System.nanoTime()}",
        version: String? = "v1",
    ): HttpResponse = post(path) {
        header(HttpHeaders.Authorization, "Bearer $token")
        version?.let { header("X-Openchat-Api-Version", it) }
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.OctetStream)
        setBody(content)
    }

    private suspend fun HttpClient.getMedia(
        path: String,
        token: String?,
        version: String? = "v1",
    ): HttpResponse = get(path) {
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        version?.let { header("X-Openchat-Api-Version", it) }
    }

    private suspend fun HttpClient.deleteMedia(
        path: String,
        token: String,
        idempotencyKey: String = "del-${System.nanoTime()}",
    ): HttpResponse = delete(path) {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
    }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    // ---------- App 面全链路（FR-MED-004 / 005） ----------

    @Test
    fun `two step upload serves controlled read and revocation end to end`() {
        val stack = Stack()
        val content = pngBytes(640L, 480L)
        testApplication {
            val client = stack.install(this)

            // 第一步：申请 → pending（校验值缺省）
            val requested = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", content.size,
            )
            requested.status.value shouldBe 200
            val pending = dataOf(requested.bodyAsText())
            pending["status"]!!.jsonPrimitive.content shouldBe "pending"
            pending.containsKey("sha256") shouldBe false
            val mediaId = pending["media_id"]!!.jsonPrimitive.content

            // 第二步：受理 → available（服务端解析尺寸覆盖声明 320x240，校验值固化）
            val completed = client.uploadContent(
                "/api/app/v1/media/uploads/$mediaId/content", stack.deviceTokenA, mediaId, content,
            )
            completed.status.value shouldBe 200
            val available = dataOf(completed.bodyAsText())
            available["status"]!!.jsonPrimitive.content shouldBe "available"
            available["width"]!!.jsonPrimitive.long shouldBe 640L
            available["height"]!!.jsonPrimitive.long shouldBe 480L
            val sha256 = available["sha256"]!!.jsonPrimitive.content
            sha256.shouldNotBeNull()

            // 受控读取：元数据 + 内容（校验值响应头逐字节自证）
            val metadata = client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA)
            metadata.status.value shouldBe 200
            dataOf(metadata.bodyAsText())["media_id"]!!.jsonPrimitive.content shouldBe mediaId
            val contentResponse = client.getMedia("/api/app/v1/media/$mediaId/content", stack.deviceTokenA)
            contentResponse.status.value shouldBe 200
            contentResponse.bodyAsBytes() shouldBe content
            contentResponse.headers["X-Openchat-Media-Sha256"] shouldBe sha256

            // 越权读取（他人账号）→ OCH-3001 同形，不暴露存在性
            val tokenB = DeviceSessionService(stack.db).issue(
                stack.accountB, deviceId = "device-b", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            client.getMedia("/api/app/v1/media/$mediaId", tokenB).let {
                it.status.value shouldBe 403
                errorCode(it.bodyAsText()) shouldBe "OCH-3001"
            }
            client.getMedia("/api/app/v1/media/$mediaId/content", tokenB).let {
                it.status.value shouldBe 403
                errorCode(it.bodyAsText()) shouldBe "OCH-3001"
            }
            // 不存在资源与越权同形
            client.getMedia(
                "/api/app/v1/media/01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000", stack.deviceTokenA,
            ).let {
                it.status.value shouldBe 403
                errorCode(it.bodyAsText()) shouldBe "OCH-3001"
            }

            // 撤销 → 读取同形拒绝（所有者同样拒）
            val revoked = client.deleteMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA)
            revoked.status.value shouldBe 200
            dataOf(revoked.bodyAsText())["status"]!!.jsonPrimitive.content shouldBe "deleted"
            client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA).let {
                it.status.value shouldBe 403
                errorCode(it.bodyAsText()) shouldBe "OCH-3001"
            }
            client.getMedia("/api/app/v1/media/$mediaId/content", stack.deviceTokenA).let {
                it.status.value shouldBe 403
                errorCode(it.bodyAsText()) shouldBe "OCH-3001"
            }
        }
    }

    // ---------- 输入门与守卫（CFG-11 / FR-MED-001 / 手册 2.3 / 2.6） ----------

    @Test
    fun `upload guards oversize forged type unregistered params version and auth`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // 未认证 → OCH-2001
            val anonymous = client.requestUpload(
                "/api/app/v1/media/uploads", "not-a-token", "image", "png", 100,
            )
            errorCode(anonymous.bodyAsText()) shouldBe "OCH-2001"

            // 版本门（头缺失 / 不一致）→ OCH-4003
            val wrongVersion = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", 100, version = "v2",
            )
            errorCode(wrongVersion.bodyAsText()) shouldBe "OCH-4003"

            // 未登记查询参数 → OCH-1005
            val unregistered = client.getMedia(
                "/api/app/v1/media/01948a2b-7c3d-7f21-9d4e-8f0a1b2c0000?owner=x", stack.deviceTokenA,
            )
            errorCode(unregistered.bodyAsText()) shouldBe "OCH-1005"

            // 路径参数非 UUID v7 → OCH-1007
            val badId = client.getMedia("/api/app/v1/media/not-a-uuid", stack.deviceTokenA)
            errorCode(badId.bodyAsText()) shouldBe "OCH-1007"

            // 声明大小超 CFG-11 → OCH-5002（受理前预检）
            val oversizeDeclared = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png",
                limits.maxFileBytes.toInt() + 1,
            )
            errorCode(oversizeDeclared.bodyAsText()) shouldBe "OCH-5002"

            // 实测超限（流式封顶，分块 / 无长度头同样拒绝）→ OCH-5002
            val mediaId = dataOf(
                client.requestUpload(
                    "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", 100,
                ).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            val oversizeActual = client.uploadContent(
                "/api/app/v1/media/uploads/$mediaId/content", stack.deviceTokenA, mediaId,
                ByteArray(65537),
            )
            errorCode(oversizeActual.bodyAsText()) shouldBe "OCH-5002"

            // 伪造类型：声明 png 实为 jpeg → OCH-1006
            val forgedId = dataOf(
                client.requestUpload(
                    "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png",
                    jpegBytes(320, 240).size,
                ).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            val forged = client.uploadContent(
                "/api/app/v1/media/uploads/$forgedId/content", stack.deviceTokenA, forgedId,
                jpegBytes(320, 240),
            )
            errorCode(forged.bodyAsText()) shouldBe "OCH-1006"

            // 受理路由路径参数非法 → OCH-1007
            val badContentPath = client.uploadContent(
                "/api/app/v1/media/uploads/not-a-uuid/content", stack.deviceTokenA, "not-a-uuid",
                pngBytes(1L, 1L),
            )
            errorCode(badContentPath.bodyAsText()) shouldBe "OCH-1007"

            // 请求体缺失（空 octet-stream）→ OCH-1001
            val emptyBody = client.uploadContent(
                "/api/app/v1/media/uploads/$mediaId/content", stack.deviceTokenA, mediaId,
                ByteArray(0),
            )
            errorCode(emptyBody.bodyAsText()) shouldBe "OCH-1001"
        }
    }

    @Test
    fun `uploads request replays idempotently on same key`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val key = "idem-fixed"
            val first = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", 100,
                idempotencyKey = key,
            )
            val second = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", 100,
                idempotencyKey = key,
            )
            // 幂等重放返回首次结果（data 段一致；request_id 为本次请求事实，允许不同）
            dataOf(second.bodyAsText()) shouldBe dataOf(first.bodyAsText())
            // 同键异参 → OCH-4001（幂等冲突）
            val conflict = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", 200,
                idempotencyKey = key,
            )
            errorCode(conflict.bodyAsText()) shouldBe "OCH-4001"
        }
    }

    // ---------- Agent 面对等（FR-MED-006 前置 / R06 / 手册 2.12） ----------

    @Test
    fun `agent face media routes admit agent credential only and tag agent source`() {
        val stack = Stack()
        val content = pngBytes(2L, 3L)
        testApplication {
            val client = stack.install(this)

            // 设备会话打 Agent 面 → OCH-2001（入口类别不匹配，D-A-056 同口径）
            val deviceOnAgent = client.requestUpload(
                "/api/agent/v1/media/uploads", stack.deviceTokenA, "image", "png", content.size,
            )
            errorCode(deviceOnAgent.bodyAsText()) shouldBe "OCH-2001"

            // Agent 凭证全链路与 App 面同一实现：申请 → 受理 → 读取（source=agent）
            val requested = client.requestUpload(
                "/api/agent/v1/media/uploads", stack.agentTokenA, "image", "png", content.size,
            )
            requested.status.value shouldBe 200
            val mediaId = dataOf(requested.bodyAsText())["media_id"]!!.jsonPrimitive.content
            val completed = client.uploadContent(
                "/api/agent/v1/media/uploads/$mediaId/content", stack.agentTokenA, mediaId, content,
            )
            completed.status.value shouldBe 200
            val view = dataOf(completed.bodyAsText())
            view["source"]!!.jsonPrimitive.content shouldBe "agent"
            view["status"]!!.jsonPrimitive.content shouldBe "available"
            val sha256 = view["sha256"]!!.jsonPrimitive.content

            val read = client.getMedia("/api/agent/v1/media/$mediaId/content", stack.agentTokenA)
            read.status.value shouldBe 200
            read.bodyAsBytes() shouldBe content
            read.headers["X-Openchat-Media-Sha256"] shouldBe sha256

            // Agent 凭证同样可走 App 面（CallerAuthResolver 完整解析，R06 能力对等）
            val appFaceRequested = client.requestUpload(
                "/api/app/v1/media/uploads", stack.agentTokenA, "image", "png", content.size,
            )
            appFaceRequested.status.value shouldBe 200
            val appFaceView = dataOf(appFaceRequested.bodyAsText())
            appFaceView["media_id"]!!.jsonPrimitive.content.shouldNotBeNull()
            appFaceView["source"]!!.jsonPrimitive.content shouldBe "agent"
        }
    }
    // ---------- 语音转写元数据面（T-P3-04 / FR-AUD-004 / 规格 13.3 状态独立更新） ----------

    /** 最小合法 WAV：16bit PCM 单声道 8000Hz，静音载荷。 */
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

    @Test
    fun `voice metadata exposes transcription status and result after dispatch`() {
        val stack = Stack(withTranscription = true)
        val content = wavBytes(16000) // 1 s @8000Hz 16bit
        testApplication {
            val client = stack.install(this)
            val requested = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "voice", "wav", content.size,
            )
            requested.status.value shouldBe 200
            val mediaId = dataOf(requested.bodyAsText())["media_id"]!!.jsonPrimitive.content
            val completed = client.uploadContent(
                "/api/app/v1/media/uploads/$mediaId/content", stack.deviceTokenA, mediaId, content,
            )
            completed.status.value shouldBe 200

            // 受理响应即带 pending 转写段（与 available 同事务入队，FR-AUD-004 起点）
            dataOf(completed.bodyAsText())["transcription"]!!.jsonObject["status"]!!
                .jsonPrimitive.content shouldBe "pending"
            // 元数据轮询：pending（状态独立更新，规格 13.3——不依赖事件也能查）
            val pending = client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA)
            dataOf(pending.bodyAsText())["transcription"]!!.jsonObject["status"]!!
                .jsonPrimitive.content shouldBe "pending"

            stack.transcription!!.dispatchDue(UtcClock.now()) shouldBe 1

            val done = client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA)
            val view = dataOf(done.bodyAsText())["transcription"]!!.jsonObject
            view["status"]!!.jsonPrimitive.content shouldBe "succeeded"
            view["text"]!!.jsonPrimitive.content shouldContain "[simulated]"
            view["adapter"]!!.jsonPrimitive.content shouldBe "simulated"

            // Agent 面同口径（R06 / 手册 2.12）：Agent 凭证读同一元数据带同一转写段
            val agentView = client.getMedia("/api/agent/v1/media/$mediaId", stack.agentTokenA)
            dataOf(agentView.bodyAsText())["transcription"]!!.jsonObject["status"]!!
                .jsonPrimitive.content shouldBe "succeeded"

            // 非所有者元数据同形拒绝 OCH-3001（转写段不泄露存在性）
            val tokenB = DeviceSessionService(stack.db).issue(
                stack.accountB, deviceId = "device-b", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            client.getMedia("/api/app/v1/media/$mediaId", tokenB).let {
                it.status.value shouldBe 403
                errorCode(it.bodyAsText()) shouldBe "OCH-3001"
            }

            // image 元数据不带转写段（explicitNulls=false 省略，契约 anyOf null 语义）
            val image = client.requestUpload(
                "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", 33,
            )
            val imageId = dataOf(image.bodyAsText())["media_id"]!!.jsonPrimitive.content
            client.uploadContent(
                "/api/app/v1/media/uploads/$imageId/content", stack.deviceTokenA, imageId, pngBytes(1, 1),
            )
            val imageView = client.getMedia("/api/app/v1/media/$imageId", stack.deviceTokenA)
            dataOf(imageView.bodyAsText()).containsKey("transcription") shouldBe false
        }
    }

    // ---------- 引用派生授权与删除守卫路由面（T-P3-05 / FR-MED-006 / AC-04 / AC-17 / OCH-4008） ----------

    @Test
    fun `referenced media authorizes participant over both faces and blocks owner delete with OCH-4008`() {
        val stack = Stack()
        val content = pngBytes(640L, 480L)
        testApplication {
            val client = stack.install(this)

            // 甲两步上传一张 available 图片（全链路上传路径既有用例已覆盖）
            val mediaId = dataOf(
                client.requestUpload(
                    "/api/app/v1/media/uploads", stack.deviceTokenA, "image", "png", content.size,
                ).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            client.uploadContent(
                "/api/app/v1/media/uploads/$mediaId/content", stack.deviceTokenA, mediaId, content,
            ).status.value shouldBe 200

            // 甲发送媒体消息（领域路径直接落引用行；POST /messages 路由已由 AppRoutesTest 覆盖）
            stack.db.transaction { connection ->
                val serverSeq = ServerSequenceAllocator.next(connection, t0)
                MessageService(stack.db).sendMedia(
                    connection, stack.conversationId, stack.accountA, mediaId, serverSeq,
                    Source.APP, null, now = t0,
                )
            }

            // 接收方乙经引用派生授权（AC-04）：内容逐字节一致 + 校验值响应头 + 元数据可查
            val read = client.getMedia("/api/app/v1/media/$mediaId/content", stack.deviceTokenB)
            read.status.value shouldBe 200
            read.bodyAsBytes() shouldBe content
            read.headers["X-Openchat-Media-Sha256"].shouldNotBeNull()
            client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenB).status.value shouldBe 200

            // Agent 面对等（AC-17 / FR-MED-006）：乙的 Agent 凭证同样经引用派生可读
            val agentTokenB = stack.credentials.issue(
                stack.accountB, maxPerAccount = 5, ttlSeconds = 3_600, now = UtcClock.now(),
            ).token
            val agentRead = client.getMedia("/api/agent/v1/media/$mediaId/content", agentTokenB)
            agentRead.status.value shouldBe 200
            agentRead.bodyAsBytes() shouldBe content

            // 所有者删除仍被引用的媒体 → 409 OCH-4008（附录 F 引用计数，撤回不解除引用）
            val delete = client.deleteMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA)
            delete.status.value shouldBe 409
            errorCode(delete.bodyAsText()) shouldBe "OCH-4008"
        }
    }

}
