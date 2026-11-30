package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 认领文件路径守卫（D-A-426）：`server_id` 来自源数据库 / 迁移包等非受信输入，必须是单一文件名
 * 片段；含分隔符、`..`、空白或超长值不得让锁 / 诊断文件越出认领目录。
 */
class IdentityClaimRegistryPathGuardTest {

    private fun base(): Path = TestDirs.newRoot("claim-guard")

    @Test
    fun `traversal server id is rejected and writes nothing outside claims dir`() {
        val root = base()
        val claimsDir = root.resolve("claims")
        val registry = IdentityClaimRegistry(claimsDir)
        val dataRoot = DataRoot.of(root.resolve("data"), resolvedFrom = "test")

        val failure = shouldThrow<PersistenceException> { registry.claim("../escape", dataRoot) }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_7005
        failure.message!! shouldContain "服务器 ID"

        Files.notExists(root.resolve("escape.claim")) shouldBeEqual true
        Files.notExists(root.resolve("escape.claim.lock")) shouldBeEqual true
        Files.list(claimsDir).use { entries -> entries.count() } shouldBeEqual 0L
    }

    @Test
    fun `path fragments and blank ids are rejected`() {
        val registry = IdentityClaimRegistry(base().resolve("claims"))
        val dataRoot = DataRoot.of(base().resolve("data"), resolvedFrom = "test")

        for (bad in listOf("a/b", "a\\b", "/etc/x", "C:\\evil", "..", ".", "", "  ", "a b", "a\u0000b", "x".repeat(129))) {
            shouldThrow<PersistenceException> { registry.claim(bad, dataRoot) }
        }
    }

    @Test
    fun `valid uuid id keeps plain child file semantics and conflict detection`() {
        val root = base()
        val registry = IdentityClaimRegistry(root.resolve("claims"))
        val serverId = UuidV7.generate()
        val dataRoot = DataRoot.of(root.resolve("data"), resolvedFrom = "test")

        registry.claim(serverId, dataRoot).use { claim ->
            claim.claimFile.parent shouldBeEqual registry.claimFileOf(serverId).parent
            registry.claimFileOf(serverId).fileName.toString() shouldBeEqual "$serverId.claim"
            shouldThrow<PersistenceException> { registry.claim(serverId, dataRoot) }
        }
    }
}
