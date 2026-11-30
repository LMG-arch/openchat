package openchat.server.android.runtime

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import openchat.server.android.identity.IdentityStoreException
import openchat.server.android.identity.ServerIdentity
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

/**
 * D-A-427: a failed identity acquisition must never escape into `Application.onCreate`.
 */
class AndroidServerBootstrapTest {

    private val sample = ServerIdentity(
        serverId = "0190a000-0000-7000-8000-000000000000",
        certFingerprint = "0".repeat(64),
    )

    @Test
    fun `write failure is reported as unavailable instead of escaping`() {
        val logs = mutableListOf<String>()

        val result = AndroidServerBootstrap.acquireIdentity(
            load = { throw IOException("磁盘已满") },
            logger = { logs += it },
        )

        result shouldBe IdentityAcquisition.Unavailable("磁盘已满")
        logs.size shouldBe 1
        logs.single() shouldContain "磁盘已满"
        logs.single() shouldContain "initialization failed"
    }

    @Test
    fun `failed mkdirs is reported as unavailable instead of escaping`() {
        // `create()` raises a plain IllegalStateException when the identity directory
        // cannot be created; it is not an IdentityStoreException.
        val result = AndroidServerBootstrap.acquireIdentity(
            load = { throw IllegalStateException("无法创建身份目录: /data/identity") },
            logger = { _ -> },
        )

        result shouldBe IdentityAcquisition.Unavailable("无法创建身份目录: /data/identity")
    }

    @Test
    fun `broken existing identity keeps its own report`() {
        val logs = mutableListOf<String>()

        val result = AndroidServerBootstrap.acquireIdentity(
            load = { throw IdentityStoreException("手机服务器身份不完整") },
            logger = { logs += it },
        )

        result shouldBe IdentityAcquisition.Unavailable("手机服务器身份不完整")
        logs.single() shouldContain "unavailable"
    }

    @Test
    fun `failure without a message still produces a readable reason`() {
        val result = AndroidServerBootstrap.acquireIdentity(
            load = { throw IOException() },
            logger = { _ -> },
        )

        result shouldBe IdentityAcquisition.Unavailable("身份初始化失败（IOException）")
    }

    @Test
    fun `errors are not swallowed`() {
        assertThrows<OutOfMemoryError> {
            AndroidServerBootstrap.acquireIdentity(
                load = { throw OutOfMemoryError("oom") },
                logger = { _ -> },
            )
        }
    }

    @Test
    fun `successful acquisition is ready and not logged`() {
        val logs = mutableListOf<String>()

        val result = AndroidServerBootstrap.acquireIdentity(
            load = { sample },
            logger = { logs += it },
        )

        result shouldBe IdentityAcquisition.Ready(sample)
        logs shouldBe emptyList()
    }
}
