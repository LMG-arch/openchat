package openchat.server

import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 统一 Web 平台静态资源路由测试（T-P1-10）：
 * 判据「静态资源由本服务器提供；不依赖官方 Web 服务」（计划书 7.2 / 规格 664 行）。
 *
 * - `GET /` 重定向到 `/console/`；
 * - `/console/` 由本进程 classpath 提供打包的 Vite 构建产物；
 * - 守卫失效用例：不存在的资源返回 404，不用 index.html 掩盖（hash 路由不需要深路径回退）；
 * - 已构建 dist 时（`web/console/dist` 存在）额外断言真实构建产物被服务（未构建时跳过，
 *   主资源挂载点在构建产物缺失时合法为空，不影响 JVM 构建）。
 */
class ConsoleRoutesTest {

    private fun app(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { routing { consoleAssets() } }
        block()
    }

    @Test
    fun `根路径重定向到 console`() = app {
        val response = client.config { followRedirects = false }.get("/")
        response.status shouldBe HttpStatusCode.Found
        response.headers["Location"] shouldBe "/console/"
    }

    @Test
    fun `console 根目录服务 index_html`() = app {
        val response = client.get("/console/")
        response.status shouldBe HttpStatusCode.OK
        response.headers["Content-Type"]!!.startsWith("text/html") shouldBe true
        // 测试资源夹具优先命中，证明路由确实从 classpath「console」包解析资源
        response.bodyAsText().contains("fixture-marker-console-routes-test") shouldBe true
    }

    @Test
    fun `console 裸路径重定向到带斜杠形式`() = app {
        val response = client.config { followRedirects = false }.get("/console")
        response.status shouldBe HttpStatusCode.Found
        response.headers["Location"] shouldBe "/console/"
        // 默认客户端跟随重定向后取得 index
        val followed = client.get("/console")
        followed.status shouldBe HttpStatusCode.OK
        followed.bodyAsText().contains("fixture-marker-console-routes-test") shouldBe true
    }

    @Test
    fun `不存在的资源返回404而不是index_html`() = app {
        // 守卫失效用例：hash 路由不需要深路径回退，缺失资源不得被 default index 掩盖
        val response = client.get("/console/assets/no-such-bundle-abc123.js")
        response.status shouldBe HttpStatusCode.NotFound
    }

    @Test
    fun `console 路径之外不泄露其他资源`() = app {
        // /console 只开放 console 包；路径穿越请求被引擎或路由拒绝（400 / 404 视实现），绝不返回资源内容
        val traversal = client.get("/console/%2e%2e/%2e%2e/persistence/M001.sql")
        (traversal.status.value == 400 || traversal.status.value == 404) shouldBe true
        val outside = client.get("/console/%2fapi%2fserver%2fv1%2fmetadata")
        (outside.status.value == 400 || outside.status.value == 404) shouldBe true
    }

    @Test
    fun `已构建的真实前端产物被服务`() = app {
        // 测试夹具 console/index.html 在测试 classpath 上遮蔽 dist 的 index.html（同为 console 包），
        // 故以 dist 独有的构建产物（哈希命名的 JS bundle）证明真实前端产物经本服务器路由被服务
        val assets = Path.of("..", "..", "web", "console", "dist", "assets").toAbsolutePath().normalize()
        assumeTrue(Files.isDirectory(assets), "web/console 尚未执行 vite build，跳过真实产物断言")
        val bundle = Files.list(assets).use { entries ->
            entries.filter { it.fileName.toString().endsWith(".js") }.findFirst().orElse(null)
        }
        assumeTrue(bundle != null, "dist/assets 无 JS bundle，跳过")
        val response = client.get("/console/assets/${bundle.fileName}")
        response.status shouldBe HttpStatusCode.OK
        response.headers["Content-Type"]!!.contains("javascript") shouldBe true
    }
}
