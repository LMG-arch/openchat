package openchat.core.account

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import openchat.persistence.DataRoot
import openchat.persistence.SqliteDatabase
import java.nio.file.Files
import java.nio.file.Path

/**
 * 账号领域服务测试（T-P1-01）。
 * 数据目录在 `build/test-data`（构建输出，不进 Git，D-A-008 口径）。
 */
class AccountDomainServiceTest {

    private val roots = mutableListOf<Path>()

    private fun openDb(): SqliteDatabase {
        val dir = Path.of("build", "test-data", "account-${System.nanoTime()}").toAbsolutePath()
        Files.createDirectories(dir)
        roots.add(dir)
        return SqliteDatabase.open(DataRoot.of(dir, resolvedFrom = "test"))
    }

    @AfterEach
    fun cleanup() {
        roots.forEach { TestDirsSupport.delete(it) }
    }

    @Test
    fun `account is created with profile and offline presence in one transaction`() {
        openDb().use { db ->
            val service = AccountService(db)
            val account = service.create(ActorType.HUMAN, RegisterChannel.HUMAN, "星语用户")

            account.status shouldBe AccountStatus.ACTIVE
            account.rowVersion shouldBe 1L

            val profile = AccountProfileService(db).byId(account.accountId)
            profile.displayName shouldBeEqual "星语用户"
            profile.profileVersion shouldBe 1L
            profile.avatarMediaId.shouldBeNull()

            val presence = AccountPresenceService(db).byId(account.accountId)
            presence.presenceState shouldBe PresenceState.OFFLINE
        }
    }

    @Test
    fun `actor type never gates any domain operation and is freely changeable`() {
        // H02 / T-P1-01 判据：actor_type 不出现在权限分支；类型可改且只影响展示。
        // 同一序列的操作对 human 与 ai 账号必须产生完全一致的结果。
        openDb().use { db ->
            val accounts = AccountService(db)
            val profiles = AccountProfileService(db)
            val presence = AccountPresenceService(db)

            val human = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "真人")
            val ai = accounts.create(ActorType.AI, RegisterChannel.AGENT, "智能体")

            for (account in listOf(human, ai)) {
                presence.setPresence(account.accountId, PresenceState.ONLINE, "app", null)
                    .presenceState shouldBe PresenceState.ONLINE
                presence.setPresence(account.accountId, PresenceState.INVISIBLE, "app", null)
                    .presenceState shouldBe PresenceState.INVISIBLE
                profiles.update(
                    accountId = account.accountId, displayName = "改名-${account.actorType.wire}",
                    signature = "签名", source = "app", credentialId = null,
                ).profileVersion shouldBe 2L
                accounts.setStatus(account.accountId, AccountStatus.DEACTIVATING)
                    .status shouldBe AccountStatus.DEACTIVATING
            }

            // 类型可改：human -> ai、ai -> human 双向均可，只改变 actor_type 本身。
            val flippedHuman = accounts.updateActorType(human.accountId, ActorType.AI)
            flippedHuman.actorType shouldBe ActorType.AI
            flippedHuman.status shouldBe AccountStatus.DEACTIVATING
            flippedHuman.registerChannel shouldBe RegisterChannel.HUMAN
            accounts.updateActorType(ai.accountId, ActorType.HUMAN)
                .actorType shouldBe ActorType.HUMAN
        }
    }

    @Test
    fun `presence rules reject illegal transitions`() {
        openDb().use { db ->
            val accounts = AccountService(db)
            val presence = AccountPresenceService(db)
            val account = accounts.create(ActorType.AI, RegisterChannel.AGENT, "bot")

            // deactivating presence 只能在账号进入注销流程后设置
            shouldThrow<AccountStateException> {
                presence.setPresence(account.accountId, PresenceState.DEACTIVATING, "app", null)
            }
            presence.setPresence(account.accountId, PresenceState.OFFLINE, "app", null)

            // 注销完成后（终态）不得再设置任何在线状态
            accounts.setStatus(account.accountId, AccountStatus.DEACTIVATING)
            presence.setPresence(account.accountId, PresenceState.DEACTIVATING, "app", null)
            accounts.setStatus(account.accountId, AccountStatus.DEACTIVATED)
            shouldThrow<AccountStateException> {
                presence.setPresence(account.accountId, PresenceState.ONLINE, "app", null)
            }
        }
    }

    @Test
    fun `account status must not regress and deactivated is terminal`() {
        openDb().use { db ->
            val accounts = AccountService(db)
            val account = accounts.create(ActorType.HUMAN, RegisterChannel.HUMAN, "用户")
            accounts.setStatus(account.accountId, AccountStatus.DEACTIVATING)
            shouldThrow<AccountStateException> {
                accounts.setStatus(account.accountId, AccountStatus.ACTIVE)
            }
            accounts.setStatus(account.accountId, AccountStatus.DEACTIVATED)
            shouldThrow<AccountStateException> {
                accounts.setStatus(account.accountId, AccountStatus.DEACTIVATING)
            }
        }
    }

    @Test
    fun `profile update records source and bumps versions, with optimistic concurrency`() {
        openDb().use { db ->
            val profiles = AccountProfileService(db)
            val account = AccountService(db).create(ActorType.HUMAN, RegisterChannel.HUMAN, "用户")
            val current = profiles.byId(account.accountId)

            shouldThrow<ProfileVersionConflictException> {
                profiles.update(
                    accountId = account.accountId, displayName = "并发冲突",
                    source = "app", credentialId = "cred", expectedRowVersion = current.rowVersion + 5,
                )
            }

            val updated = profiles.update(
                accountId = account.accountId, displayName = "新昵称", bio = "简介",
                source = "agent", credentialId = "cred-1",
            )
            updated.displayName shouldBeEqual "新昵称"
            updated.bio shouldBe "简介"
            updated.profileVersion shouldBe 2L
            updated.rowVersion shouldBe current.rowVersion + 1
            updated.source shouldBeEqual "agent"
            updated.credentialId shouldBe "cred-1"
        }
    }

    @Test
    fun `unknown account lookups fail with explicit not-found`() {
        openDb().use { db ->
            val missing = "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e"
            shouldThrow<AccountNotFoundException> { AccountService(db).byId(missing) }
            shouldThrow<AccountNotFoundException> { AccountProfileService(db).byId(missing) }
            shouldThrow<AccountNotFoundException> { AccountPresenceService(db).byId(missing) }
        }
    }
}

/** 与 persistence 模块 TestDirs 相同口径：只允许清理 build/test-data 之下的目录。 */
private object TestDirsSupport {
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
