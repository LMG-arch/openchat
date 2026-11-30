package openchat.persistence

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.string.shouldContain
import openchat.contracts.error.OchErrorCode
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** 数据根目录守卫（CFG-64 / 规格 10.16）：绝对路径、派生只读值、固定子目录、禁入目录、默认路径。 */
class DataRootTest {

    private fun base(): Path = TestDirs.newRoot("dataroot-base")

    @Test
    fun `relative path is rejected naming OCH_DATA_DIR`() {
        val failure = shouldThrow<PersistenceException> {
            DataRoot.of(Path.of("relative", "data"), resolvedFrom = "test")
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_1007
        failure.message!! shouldContain "OCH_DATA_DIR"
    }

    @Test
    fun `explicitly set derived variables are rejected`() {
        for (variable in listOf(PersistenceException.DB_PATH_VAR, PersistenceException.MEDIA_DIR_VAR)) {
            val failure = shouldThrow<PersistenceException> {
                DataRoot.fromEnvironment(
                    env = mapOf("OCH_DATA_DIR" to base().toString(), variable to "ignored"),
                )
            }
            failure.errorCode shouldBeEqual OchErrorCode.OCH_1007
            failure.message!! shouldContain variable
            failure.message!! shouldContain "只读值"
        }
    }

    @Test
    fun `windows default resolves under LOCALAPPDATA`() {
        val local = base()
        val root = DataRoot.fromEnvironment(
            env = mapOf("LOCALAPPDATA" to local.toString()),
            platform = Platform.WINDOWS,
        )
        root.path shouldBeEqual local.resolve("openchat").resolve("data")
        root.resolvedFrom shouldContain "平台默认"
    }

    @Test
    fun `linux default prefers XDG_DATA_HOME then HOME`() {
        val xdgBase = base()
        val xdg = DataRoot.fromEnvironment(
            env = mapOf("XDG_DATA_HOME" to xdgBase.toString()),
            platform = Platform.LINUX,
        )
        xdg.path shouldBeEqual xdgBase.resolve("openchat").resolve("data")

        val home = base()
        val fallback = DataRoot.fromEnvironment(
            env = mapOf("HOME" to home.toString()),
            platform = Platform.LINUX,
        )
        fallback.path shouldBeEqual home.resolve(".local").resolve("share").resolve("openchat").resolve("data")
    }

    @Test
    fun `blank XDG_DATA_HOME is treated as unset and falls back to HOME`() {
        val home = base()
        val root = DataRoot.fromEnvironment(
            env = mapOf("XDG_DATA_HOME" to "", "HOME" to home.toString()),
            platform = Platform.LINUX,
        )
        root.path shouldBeEqual home.resolve(".local").resolve("share").resolve("openchat").resolve("data")
    }

    @Test
    fun `blank XDG_DATA_HOME and HOME fail naming CFG-64 not relative path`() {
        val failure = shouldThrow<PersistenceException> {
            DataRoot.fromEnvironment(
                env = mapOf("XDG_DATA_HOME" to "   ", "HOME" to ""),
                platform = Platform.LINUX,
            )
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_1007
        failure.message!! shouldContain "CFG-64"
        failure.message!! shouldContain "OCH_DATA_DIR"
    }

    @Test
    fun `blank LOCALAPPDATA fails naming CFG-64 on windows`() {
        val failure = shouldThrow<PersistenceException> {
            DataRoot.fromEnvironment(
                env = mapOf("LOCALAPPDATA" to ""),
                platform = Platform.WINDOWS,
            )
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_1007
        failure.message!! shouldContain "CFG-64"
    }

    @Test
    fun `android default derives from app private files dir`() {
        val appFiles = base()
        val root = DataRoot.fromEnvironment(
            env = emptyMap(),
            platform = Platform.ANDROID,
            androidPrivateBaseDir = appFiles,
        )
        root.path shouldBeEqual appFiles.resolve("openchat").resolve("data")
    }

    @Test
    fun `missing data dir without derivable default fails naming CFG-64`() {
        shouldThrow<PersistenceException> {
            DataRoot.fromEnvironment(env = emptyMap(), platform = Platform.LINUX)
        }.message!! shouldContain "OCH_DATA_DIR"
    }

    @Test
    fun `env value wins over platform default`() {
        val explicit = base().resolve("explicit")
        val root = DataRoot.fromEnvironment(
            env = mapOf("OCH_DATA_DIR" to explicit.toString()),
            platform = Platform.WINDOWS,
        )
        root.path shouldBeEqual explicit.normalize()
        root.resolvedFrom shouldContain "OCH_DATA_DIR="
    }

    @Test
    fun `ensureStructure creates the ten fixed subdirs`() {
        val root = DataRoot.of(base().resolve("data"), resolvedFrom = "test")
        root.ensureStructure()
        root.requiredSubdirs.forEach { subdir ->
            Files.isDirectory(root.path.resolve(subdir)) shouldBeEqual true
        }
    }

    @Test
    fun `secrets dir inside data root is refused`() {
        val root = DataRoot.of(base().resolve("data"), resolvedFrom = "test")
        Files.createDirectories(root.path.resolve("secrets"))
        val failure = shouldThrow<PersistenceException> { root.ensureStructure() }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_1007
        failure.message!! shouldContain "secrets/"
    }

    @Test
    fun `backups dir inside data root is refused`() {
        val root = DataRoot.of(base().resolve("data"), resolvedFrom = "test")
        Files.createDirectories(root.path.resolve("backups"))
        shouldThrow<PersistenceException> { root.ensureStructure() }.message!! shouldContain "backups/"
    }

    @Test
    fun `startup tmp cleanup never follows symlinks outside the data root`() {
        val base = base()
        val outside = Files.createDirectories(base.resolve("outside"))
        val keep = Files.writeString(outside.resolve("keep.txt"), "must survive")
        val root = DataRoot.of(base.resolve("data"), resolvedFrom = "test")
        val tmp = Files.createDirectories(root.path.resolve("tmp"))
        val link = tmp.resolve("escape")
        val linked = try {
            Files.createSymbolicLink(link, outside)
            true
        } catch (_: Exception) {
            false
        }
        assumeTrue(linked, "filesystem does not permit symbolic links")

        root.ensureStructure()

        Files.exists(keep) shouldBeEqual true
        Files.exists(link, LinkOption.NOFOLLOW_LINKS) shouldBeEqual false
    }

    @Test
    fun `startup tmp cleanup still removes ordinary nested content`() {
        val root = DataRoot.of(base().resolve("data"), resolvedFrom = "test")
        root.ensureStructure()
        val nested = Files.createDirectories(root.path.resolve("tmp").resolve("nested").resolve("deeper"))
        Files.writeString(nested.resolve("upload.part"), "partial")

        root.ensureStructure()

        Files.exists(root.path.resolve("tmp").resolve("nested"), LinkOption.NOFOLLOW_LINKS) shouldBeEqual false
        Files.isDirectory(root.path.resolve("tmp"), LinkOption.NOFOLLOW_LINKS) shouldBeEqual true
    }

    @Test
    fun `isInsideRoot distinguishes data root subtree from outside paths`() {
        val root = DataRoot.of(base().resolve("data"), resolvedFrom = "test")
        root.isInsideRoot(root.path.resolve("media")) shouldBeEqual true
        root.isInsideRoot(root.path) shouldBeEqual true
        root.isInsideRoot(base().resolve("openchat-backups")) shouldBeEqual false
        // 传入数据根目录的父目录也不在根内，但传入根目录内部任意层级都在内
        root.isInsideRoot(root.path.resolve("db").resolve("wal")) shouldBeEqual true
    }

    @Test
    fun `filesystem root is rejected as data root`() {
        // 文件系统根（Linux `/`、Windows `C:\`）没有父目录：CFG-10 的「备份在数据根之外」
        // 无法满足，且 ensureStructure() 会在系统根创建固定子目录（D-A-423）。
        val filesystemRoot = base().root
        assumeTrue(filesystemRoot.parent == null, "当前平台文件系统根必须有 null 父目录")

        val failure = shouldThrow<PersistenceException> {
            DataRoot.of(filesystemRoot, resolvedFrom = "test")
        }
        failure.errorCode shouldBeEqual OchErrorCode.OCH_1007
        failure.message!! shouldContain "OCH_DATA_DIR"
        failure.message!! shouldContain "CFG-64"
        failure.message!! shouldContain "根目录"
    }

    @Test
    fun `default backup dir is a sibling of the data root`() {
        val root = DataRoot.of(base().resolve("data"), resolvedFrom = "test")
        root.backupDefaultDir shouldBeEqual root.path.parent.resolve("openchat-backups")
        root.isInsideRoot(root.backupDefaultDir) shouldBeEqual false
    }
}
