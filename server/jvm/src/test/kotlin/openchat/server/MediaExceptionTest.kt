package openchat.server

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import openchat.core.media.MediaService
import openchat.core.media.MediaServiceLimits
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import openchat.persistence.UtcClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * 媒体异常测试集（T-P3-06 / 计划书 7.4「大图、损坏文件、伪造类型、上传中断、越权访问」，
 * DoD：全部返回稳定错误码且无残留脏数据）。
 *
 * 判据锚点（FR-MED-004 / 005 / 附录 F / 手册 2.4）：
 * - 大图（CFG-11）：声明超限受理前预检 OCH-5002（413）不落行；实测超限流式封顶 OCH-5002
 *   不留文件；pending 行保留可重试，按声明字节重传成功；
 * - 损坏文件：PNG 签名合法但 IHDR 残缺（MediaInspector 解析失败）→ OCH-1006（415）；
 * - 伪造类型：声明 png 实为 jpeg → OCH-1006（415）；
 * - 上传中断：实测字节与声明不一致 → OCH-1007（422），pending 行保留、所有者可轮询
 *   pending 元数据，补齐重传成功；完成后异字节重传 OCH-4001（409）；
 * - 越权访问：非所有者元数据 / 内容 / 删除与不存在资源同形 OCH-3001（403，错误码与
 *   文案完全一致不暴露存在性），且未授权删除零状态变更；
 * - 残留清点：每条失败路径后受控存储文件集与 available 行一一对应，无孤儿文件、
 *   无半写文件（受理失败清理不留孤儿，T-P3-01 判据在本测试集全场景复核）；
 *   OCH-1006 失败的 pending 行属可重试任务状态（行保留审计），非脏数据。
 */
class MediaExceptionTest {

    private val roots = mutableListOf<Path>()
    private val dbs = mutableListOf<SqliteDatabase>()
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

    /** PNG 补齐到 [totalBytes]（解析只读 IHDR，尾部填充不影响受理——用于按声明字节重传）。 */
    private fun paddedPngBytes(width: Long, height: Long, totalBytes: Int): ByteArray {
        val base = pngBytes(width, height)
        require(totalBytes >= base.size) { "补齐目标必须不小于最小 PNG" }
        return base + ByteArray(totalBytes - base.size)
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

    /** 损坏 PNG：签名合法但 IHDR 数据段残缺（长度声明 13 字节只给 4 字节，解析必然失败）。 */
    private fun corruptedPngBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x0D))
        out.write("IHDR".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x08, 0x02, 0x00, 0x00))
        return out.toByteArray()
    }

    private inner class Stack {
        val db: SqliteDatabase
        val deviceTokenA: String
        val deviceTokenB: String
        val mediaDir: Path = Path.of("build", "test-data", "mediaexc-${System.nanoTime()}-media")
            .toAbsolutePath().also { Files.createDirectories(it) }

        init {
            val dir = Path.of("build", "test-data", "mediaexc-${System.nanoTime()}").toAbsolutePath()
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
            val accountA = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "甲").accountId
            val accountB = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "乙").accountId
            deviceTokenA = DeviceSessionService(db).issue(
                accountA, deviceId = "device-exc-a", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
            deviceTokenB = DeviceSessionService(db).issue(
                accountB, deviceId = "device-exc-b", sessionTtlSeconds = 3600, now = UtcClock.now(),
            ).accessToken
        }

        /** 装配 App 面媒体路由（生产装配口径：mediaAppV1 + 标准写管线）。 */
        fun install(test: ApplicationTestBuilder): HttpClient {
            val rateLimiter = RateLimiter(1000)
            val appResolver = CallerAuthResolver(
                AgentCredentialService(db), DeviceSessionService(db),
            )
            val media = MediaService(db = db, mediaDir = mediaDir, limits = limits, transcription = null)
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
                        transcription = null,
                    )
                }
            }
            return test.createClient { }
        }
    }

    // ---------- 便捷请求 ----------

    private suspend fun HttpClient.requestUpload(
        token: String,
        mediaType: String,
        format: String,
        byteSize: Int,
        idempotencyKey: String = "up-${System.nanoTime()}",
        width: Long = 320,
        height: Long = 240,
    ): HttpResponse = post("/api/app/v1/media/uploads") {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.Json)
        setBody("""{"media_type":"$mediaType","format":"$format","byte_size":$byteSize,"width":$width,"height":$height}""")
    }

    private suspend fun HttpClient.uploadContent(
        token: String,
        mediaId: String,
        content: ByteArray,
        idempotencyKey: String = "done-${System.nanoTime()}",
    ): HttpResponse = post("/api/app/v1/media/uploads/$mediaId/content") {
        header(HttpHeaders.Authorization, "Bearer $token")
        header("X-Openchat-Api-Version", "v1")
        header("X-Openchat-Idempotency-Key", idempotencyKey)
        contentType(ContentType.Application.OctetStream)
        setBody(content)
    }

    private suspend fun HttpClient.getMedia(path: String, token: String?): HttpResponse = get(path) {
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
        header("X-Openchat-Api-Version", "v1")
    }

    private suspend fun HttpClient.deleteMedia(token: String, mediaId: String): HttpResponse =
        delete("/api/app/v1/media/$mediaId") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Openchat-Api-Version", "v1")
            header("X-Openchat-Idempotency-Key", "del-${System.nanoTime()}")
        }

    private fun errorCode(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    private fun errorMessage(body: String): String =
        Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["message"]!!.jsonPrimitive.content

    /** 错误文案归一化（同形判据）：media_id 随调用者输入变化，比较模板而非逐字节。 */
    private fun normalizedMessage(body: String): String =
        errorMessage(body).replace(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "<id>")

    private fun dataOf(body: String) = Json.parseToJsonElement(body).jsonObject["data"]!!.jsonObject

    /** 残留清点：originals 受控存储文件数（文件集必须与 available 行一一对应；尚无受理成功时目录可缺省）。 */
    private fun Stack.originalsFileCount(): Int {
        val dir = mediaDir.resolve("originals")
        if (!Files.isDirectory(dir)) return 0
        return Files.list(dir).use { it.count().toInt() }
    }

    private fun Stack.rowCount(status: String): Int {
        db.connection.prepareStatement(
            "SELECT COUNT(*) FROM media_asset WHERE status = ?",
        ).use { statement ->
            statement.setString(1, status)
            statement.executeQuery().use { rs -> return rs.getInt(1) }
        }
    }

    // ---------- 异常矩阵（T-P3-06 五类） ----------

    @Test
    fun `oversize corrupted and forged uploads return stable codes with retryable pending`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // ---- 大图（声明超限）：受理前预检 OCH-5002（413），不落任何行 ----
            val oversizeDeclared = client.requestUpload(
                stack.deviceTokenA, "image", "png", limits.maxFileBytes.toInt() + 1,
            )
            oversizeDeclared.status.value shouldBe 413
            errorCode(oversizeDeclared.bodyAsText()) shouldBe "OCH-5002"
            stack.rowCount("pending") shouldBe 0
            stack.rowCount("available") shouldBe 0

            // ---- 大图（实测超限）：流式封顶 OCH-5002（413），pending 行保留、无文件 ----
            val bigId = dataOf(
                client.requestUpload(stack.deviceTokenA, "image", "png", 100).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            val oversizeActual = client.uploadContent(
                stack.deviceTokenA, bigId, ByteArray(limits.maxFileBytes.toInt() + 1),
            )
            oversizeActual.status.value shouldBe 413
            errorCode(oversizeActual.bodyAsText()) shouldBe "OCH-5002"
            stack.rowCount("pending") shouldBe 1
            stack.originalsFileCount() shouldBe 0
            // 按声明字节重传成功（任务行可重试，不因一次失败报废）
            val bigRetry = client.uploadContent(
                stack.deviceTokenA, bigId, paddedPngBytes(2L, 2L, 100),
            )
            bigRetry.status.value shouldBe 200
            dataOf(bigRetry.bodyAsText())["status"]!!.jsonPrimitive.content shouldBe "available"

            // ---- 损坏文件：PNG 签名合法但 IHDR 残缺 → OCH-1006（415），无文件 ----
            val corrupted = corruptedPngBytes()
            val corruptId = dataOf(
                client.requestUpload(
                    stack.deviceTokenA, "image", "png", corrupted.size, width = 1, height = 1,
                ).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            val corruptResult = client.uploadContent(stack.deviceTokenA, corruptId, corrupted)
            corruptResult.status.value shouldBe 415
            errorCode(corruptResult.bodyAsText()) shouldBe "OCH-1006"
            withClue("损坏受理失败必须不留文件（清理不留孤儿）") { stack.originalsFileCount() shouldBe 1 }
            // 解析失败的 pending 行保留（可重试任务状态）；客户端正确路径是重开一个资源
            val corruptRedo = client.requestUpload(
                stack.deviceTokenA, "image", "png", 33, width = 1, height = 1,
            )
            val corruptRedoId = dataOf(corruptRedo.bodyAsText())["media_id"]!!.jsonPrimitive.content
            client.uploadContent(stack.deviceTokenA, corruptRedoId, pngBytes(1L, 1L)).status.value shouldBe 200

            // ---- 伪造类型：声明 png 实为 jpeg → OCH-1006（415），无文件 ----
            val jpeg = jpegBytes(320, 240)
            val forgedId = dataOf(
                client.requestUpload(stack.deviceTokenA, "image", "png", jpeg.size).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            val forged = client.uploadContent(stack.deviceTokenA, forgedId, jpeg)
            forged.status.value shouldBe 415
            errorCode(forged.bodyAsText()) shouldBe "OCH-1006"
            val forgedRedoId = dataOf(
                client.requestUpload(stack.deviceTokenA, "image", "png", 33).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            client.uploadContent(stack.deviceTokenA, forgedRedoId, pngBytes(3L, 4L)).status.value shouldBe 200

            // ---- 残留清点：available 行 ↔ 受控存储文件一一对应；OCH-1006 行保留 pending ----
            stack.rowCount("available") shouldBe 3
            stack.rowCount("pending") shouldBe 2
            stack.originalsFileCount() shouldBe 3
        }
    }

    @Test
    fun `interrupted upload rejects mismatch keeps pending pollable and accepts completion`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)

            // ---- 上传中断：实测字节少于声明 → OCH-1007（422），pending 行保留、无文件 ----
            val image = pngBytes(2L, 3L)
            val mediaId = dataOf(
                client.requestUpload(stack.deviceTokenA, "image", "png", image.size).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            val partial = client.uploadContent(
                stack.deviceTokenA, mediaId, image.copyOfRange(0, 10),
            )
            partial.status.value shouldBe 422
            errorCode(partial.bodyAsText()) shouldBe "OCH-1007"
            stack.rowCount("pending") shouldBe 1
            stack.originalsFileCount() shouldBe 0

            // 所有者可轮询元数据（pending 视图在库可查——中断后状态可见）
            val pendingMeta = client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA)
            pendingMeta.status.value shouldBe 200
            dataOf(pendingMeta.bodyAsText())["status"]!!.jsonPrimitive.content shouldBe "pending"

            // 补齐重传成功（同 media_id 幂等续传）
            val completed = client.uploadContent(stack.deviceTokenA, mediaId, image)
            completed.status.value shouldBe 200
            dataOf(completed.bodyAsText())["status"]!!.jsonPrimitive.content shouldBe "available"
            stack.originalsFileCount() shouldBe 1

            // 完成后异字节重传 → OCH-4001（409 幂等冲突，已固化校验值不可覆盖）
            val divergent = client.uploadContent(stack.deviceTokenA, mediaId, pngBytes(9L, 9L))
            divergent.status.value shouldBe 409
            errorCode(divergent.bodyAsText()) shouldBe "OCH-4001"
            stack.rowCount("available") shouldBe 1

            // 受理路由指向不存在媒体 → OCH-3001 同形拒绝
            val unknownContent = client.uploadContent(
                stack.deviceTokenA, "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0abc", image,
            )
            unknownContent.status.value shouldBe 403
            errorCode(unknownContent.bodyAsText()) shouldBe "OCH-3001"
        }
    }

    @Test
    fun `unauthorized verbs deny non owner same shape as missing without state change`() {
        val stack = Stack()
        testApplication {
            val client = stack.install(this)
            val image = pngBytes(640L, 480L)
            val mediaId = dataOf(
                client.requestUpload(
                    stack.deviceTokenA, "image", "png", image.size, width = 640, height = 480,
                ).bodyAsText(),
            )["media_id"]!!.jsonPrimitive.content
            client.uploadContent(stack.deviceTokenA, mediaId, image).status.value shouldBe 200

            // ---- 越权访问三动词：元数据 / 内容 / 删除 → 全部 OCH-3001（403）----
            val deniedMeta = client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenB)
            deniedMeta.status.value shouldBe 403
            errorCode(deniedMeta.bodyAsText()) shouldBe "OCH-3001"
            val deniedContent = client.getMedia("/api/app/v1/media/$mediaId/content", stack.deviceTokenB)
            deniedContent.status.value shouldBe 403
            errorCode(deniedContent.bodyAsText()) shouldBe "OCH-3001"
            val deniedDelete = client.deleteMedia(stack.deviceTokenB, mediaId)
            deniedDelete.status.value shouldBe 403
            errorCode(deniedDelete.bodyAsText()) shouldBe "OCH-3001"

            // ---- 同形判据：越权与不存在错误码与文案完全一致（不暴露存在性）----
            val missingId = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c0abd"
            val missingMeta = client.getMedia("/api/app/v1/media/$missingId", stack.deviceTokenB)
            missingMeta.status.value shouldBe 403
            errorCode(missingMeta.bodyAsText()) shouldBe "OCH-3001"
            normalizedMessage(missingMeta.bodyAsText()) shouldBe normalizedMessage(deniedMeta.bodyAsText())
            val missingContent = client.getMedia("/api/app/v1/media/$missingId/content", stack.deviceTokenB)
            normalizedMessage(missingContent.bodyAsText()) shouldBe normalizedMessage(deniedContent.bodyAsText())

            // ---- 未授权删除零状态变更：行仍 available、文件仍在 ----
            stack.rowCount("available") shouldBe 1
            stack.rowCount("pending") shouldBe 0
            stack.originalsFileCount() shouldBe 1
            val ownerMeta = client.getMedia("/api/app/v1/media/$mediaId", stack.deviceTokenA)
            dataOf(ownerMeta.bodyAsText())["status"]!!.jsonPrimitive.content shouldBe "available"
        }
    }
}
