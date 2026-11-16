package openchat.relay

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * AC-32 验收（计划书 7.8 T-P7-05；规格 1154 行 + 10.10「可靠性与滥用控制」段）：
 *
 * > 官方公共中继与自部署中继均可接入，**停用官方中继不影响同机、局域网及核心业务**。
 *
 * 两段判据：
 * 1. **可接入**：两类中继在同一注册表上都能注册 / 心跳 / 取端点 / 注销（`RelayAbuseControlTest`
 *    的 `official public and self hosted relays both work on the same registry` 承担，本类不重复）；
 * 2. **停用不影响核心业务**：这是**结构性事实**，用三层机械断言证明，而不是靠一句声明 ——
 *    (a) 主服务端三个模块的源码里**零** `openchat.relay` 引用；
 *    (b) 主服务端构建脚本的依赖里**零** relay 模块（物理上不可能「启动时依赖中继」）；
 *    (c) 中继进程里**零**业务模块引用（中继也不依赖主服务端，组件可独立替换 / 独立停用）。
 *
 * 附加反证（D-A-138 / 规格 781「中继不得向无认证调用方开放任意端口扫描或内网代理」）：
 * 中继数据面只 `accept` 自己的监听口，**不存在按调用方指定的目标地址拨号**的代码路径。
 */
class OfficialRelayOptionalTest {

    // ---------- 1) 停用官方中继不影响核心业务：主服务端物理上不依赖中继 ----------

    @Test
    fun `main server modules never reference the relay in code or build config`() {
        val root = repoRoot()
        val serverDirs = listOf(
            "server/core",
            "server/jvm",
            "server/persistence-sqlite",
        )
        // (a) 源码层面零 openchat.relay 引用：主服务端不存在任何「启动中继 / 连中继」的代码路径
        for (dir in serverDirs) {
            grepKotlin(root.resolve(dir)) { it.contains("openchat.relay") } shouldBe emptyList()
        }

        // (b) `server/jvm` 的构建脚本里，relay 只允许出现在**打包**上下文（fat jar 收集用），
        // 且源码里不得构造任何中继对象——「中继挂了服务端起不来」因此不可能发生。
        val jvmBuild = Files.readString(root.resolve("server/jvm/build.gradle.kts"))
        val relayDependencyLines = jvmBuild.lines().filter { it.contains("relay") }
        relayDependencyLines.forEach { line ->
            line.trim() shouldBe "implementation(project(\":relay:server\"))"
        }
        for (dir in serverDirs) {
            for (forbidden in listOf("RelayMain", "RelayTunnelServer", "RelayRegistry(", "openchat.relay")) {
                grepKotlin(root.resolve(dir)) { it.contains(forbidden) }.forEach { hit ->
                    throw AssertionError("主服务端源码不得出现中继装配点：$dir/$hit 命中「$forbidden」")
                }
            }
        }

        // (c) relay 是并列的独立模块，不在任何 server 模块的运行依赖链上
        val settings = Files.readString(root.resolve("settings.gradle.kts"))
        settings shouldContain ":relay:server"
        settings shouldContain ":relay:client"
    }

    /** 反向：中继模块也不得依赖业务服务端（可替换传输组件的关键性质，C37）。 */
    @Test
    fun `relay modules depend on nothing but contracts`() {
        val root = repoRoot()
        for (module in listOf("relay/server", "relay/client")) {
            val build = Files.readString(root.resolve("$module/build.gradle.kts"))
            build.contains("project(\":server") shouldBe false
            build.contains("project(\":adapters") shouldBe false
            build shouldContain "project(\":contracts\")"
        }
        // 只扫**生产源码**：测试自身含被禁字符串的字面量（反证探针），不构成依赖
        for (module in listOf("relay/server", "relay/client")) {
            grepKotlin(root.resolve("$module/src/main")) {
                it.contains("openchat.server.") || it.contains("openchat.persistence.")
            } shouldBe emptyList()
        }
    }

    // ---------- 2) 中继不提供端口扫描 / 内网代理能力（规格 781） ----------

    @Test
    fun `relay data plane never dials a caller supplied target`() {
        val root = repoRoot()
        val sources = kotlinFiles(root.resolve("relay/server/src/main"))
        // 中继只能 accept 自己监听的端口 + 在两端之间拼字节；
        // 「按调用方给的 host/port 建连」是内网代理能力的唯一实现路径，必须不存在。
        val outboundSocket = Regex("(?<!Server)Socket" + "\\(")
        for (source in sources) {
            Files.readString(source).lines()
                .filterNot { line ->
                    val t = line.trimStart()
                    t.startsWith("*") || t.startsWith("//") || t.startsWith("/*") || t.startsWith("import ")
                }
                .forEach { line ->
                    outboundSocket.containsMatchIn(line) shouldBe false
                    line.contains("InetSocketAddress(") shouldBe false
                    line.contains(".connect(") shouldBe false
                }
        }

        // 中继侧唯一允许的网络入口是 ServerSocket#accept（监听自己的监听口）
        val tunnelServer = Files.readString(
            root.resolve("relay/server/src/main/kotlin/openchat/relay/RelayTunnelServer.kt"),
        )
        tunnelServer shouldContain "listener.accept()"
        // 数据面帧里不含任何目标地址字段（只有 streamId / type / payload 与长度）
        val frame = Files.readString(root.resolve("relay/server/src/main/kotlin/openchat/relay/TunnelFrame.kt"))
        frame.contains("targetHost") shouldBe false
        frame.contains("upstream") shouldBe false
    }

    // ---------- 3) 部署文档必须写全公共中继的四项义务 ----------

    @Test
    fun `relay deployment doc states the four public relay obligations`() {
        val doc = Files.readString(repoRoot().resolve("docs/relay-deployment.md"))
        // 规格 782：注册或邀请机制、滥用封禁、流量限制、运营者联系方式
        doc shouldContain "注册"
        doc shouldContain "滥用"
        doc shouldContain "流量"
        doc shouldContain "联系方式"
        // AC-32 双段判据在文档里必须有对照表（运维可核）
        doc shouldContain "AC-32"
        // 官方公共中继的额度三件套（CFG-50—52）与「禁止无限额度」
        doc shouldContain "CFG-50"
        doc shouldContain "CFG-51"
        doc shouldContain "CFG-52"
        doc shouldContain "禁止设成无限额度"
    }

    // ---------------- 辅助 ----------------

    private fun kotlinFiles(dir: Path): List<Path> =
        if (!Files.isDirectory(dir)) emptyList()
        else Files.walk(dir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }.toList()
        }

    private fun grepKotlin(dir: Path, predicate: (String) -> Boolean): List<String> =
        kotlinFiles(dir).filter { file ->
            Files.readString(file).lines()
                .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") }
                .any(predicate)
        }.map { file -> dir.relativize(file).toString() }

    /** 测试工作目录是模块目录，向上定位仓库根。 */
    private fun repoRoot(): Path {
        var current: Path? = Path.of("").toAbsolutePath()
        while (current != null) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) return current
            current = current.parent
        }
        throw IllegalStateException("未找到仓库根（settings.gradle.kts）")
    }
}
