package openchat.mockagent

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * mock-agent 的 WebSocket 事件通道（T-P2-07 `/ws/agent/v1`，FG-16）：握手带 Agent 凭证
 * Bearer（4401 / 4403 语义见 CHG-006），连接建立后持续接收事件信封帧——信封与 Webhook
 * 逐字节同构（H20），处理语义与 Webhook 通道完全一致（同一 [AgentLoop]，event_id 去重）。
 *
 * 实时推送以连接级游标轮询实现（D-A-053，at-least-once）；mock-agent 不主动发 pull 控制
 * 帧——历史缺口补拉不是本工具的验收面（闭环只需在线期收事件）。断线即退出（进程由
 * 验收方管理生命周期），不内置重连循环——工具诚实呈现断线事实，不静默吞掉。
 */
class WsChannel(
    private val options: Options,
    private val log: PrintStream,
    private val onEnvelope: (String) -> Unit,
) {
    /** 连接生命周期（main 线程 READY 判定的依据；[latch] 在终态达成时放行等待方）。 */
    enum class State { CONNECTING, CONNECTED, FAILED, CLOSED }

    private val state = AtomicReference(State.CONNECTING)

    /**
     * 达到「连接成功或终态失败」时放行（main 线程 READY 判定的依据；连接成功即放行，
     * 断开 / 失败只更新 [currentState] 与日志，不阻塞装配流程）。重复 countDown 幂等。
     */
    val latch = CountDownLatch(1)

    val currentState: State get() = state.get()

    private val client = HttpClient(CIO) {
        install(WebSockets)
    }

    /** 阻塞运行（在调用方协程内）；断线 / 失败记日志并置终态后返回。 */
    suspend fun run() {
        try {
            client.webSocket({
                url(options.wsUrl("/ws/agent/v1"))
                header(HttpHeaders.Authorization, "Bearer ${options.token}")
            }) {
                state.set(State.CONNECTED)
                latch.countDown()
                log.println("MOCKAGENT WS_CONNECTED")
                for (frame in incoming) {
                    if (frame is Frame.Text) {
                        onEnvelope(frame.readText())
                    }
                }
                state.set(State.CLOSED)
                log.println("MOCKAGENT WS_CLOSED")
            }
        } catch (exc: Exception) {
            state.set(State.FAILED)
            log.println("MOCKAGENT WS_FAILED reason=${exc.javaClass.simpleName}: ${exc.message ?: "无消息"}")
        } finally {
            latch.countDown()
        }
    }

    /** 在 [scope] 内启动接收循环（main 只等 [latch] 后读状态继续装配流程）。 */
    fun launchIn(scope: CoroutineScope) {
        scope.launch { run() }
    }
}
