package openchat.mockagent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.util.concurrent.TimeUnit

/**
 * mock-agent（T-P2-10 / 计划书 3.3 / AC-03）：可运行的模拟 Agent——只通过开放接口工作，
 * 不依赖 App 内部代码。Webhook（HTTPS 回调）与 / 或 WebSocket 双通道收事件，对他人发来的
 * 文字消息经 REST 回复，形成外部文字闭环。
 *
 * 装配顺序：HTTPS 回调先起（投递目标可用）→ 创建 Webhook 订阅（REST，创建侧 https 校验
 * D-A-050）→ WS 连接建立 → 打印 READY → 保持运行直到验收方结束进程。
 * READY 行是验收流程的同步点：之后发消息才能保证双通道都在线收事件；任一应启用的通道
 * 未就绪即以非零码退出，不打印 READY（禁止带病闭环）。
 */
fun main(args: Array<String>) {
    val options = Options.parse(args.toList())
    // 进程输出行缓冲直写 FileDescriptor.out：READY / 事件行是验收方的同步信号，必须即刻可见
    val log = PrintStream(FileOutputStream(FileDescriptor.out), true)
    val loop = AgentLoop(options, log)

    var callbackUrl: String? = null
    val callback = if (options.wantsWebhook) CallbackServer(options, log) { text ->
        loop.enqueue(AgentLoop.Receipt("webhook", text))
    } else null
    callback?.let { callbackUrl = it.start() }

    // Webhook 订阅（T-P2-09 路由面）：event_types 只订阅 message.created（CK-04 封闭清单内）
    if (callbackUrl != null) {
        val subscription = loop.rest.post(
            path = "/api/agent/v1/webhooks/subscriptions",
            token = options.token,
            idempotencyKey = "mockagent-subscription",
            body = """{"url":"$callbackUrl","event_types":["message.created"]}""",
        )
        if (!subscription.isSuccess) {
            log.println("MOCKAGENT SUBSCRIBE_FAILED http_status=${subscription.statusCode} " +
                "detail=${subscription.body?.take(300)}")
            failStartup(log, callback, loop, 3)
            return
        }
        log.println("MOCKAGENT SUBSCRIBED http_status=${subscription.statusCode}")
    }

    if (options.wantsWs) {
        val ws = WsChannel(options, log) { text -> loop.enqueue(AgentLoop.Receipt("ws", text)) }
        ws.launchIn(CoroutineScope(Dispatchers.IO + SupervisorJob()))
        if (!ws.latch.await(15, TimeUnit.SECONDS) || ws.currentState != WsChannel.State.CONNECTED) {
            log.println("MOCKAGENT WS_NOT_READY state=${ws.currentState}")
            failStartup(log, callback, loop, 4)
            return
        }
    }

    log.println("MOCKAGENT READY callback=$callbackUrl account=${options.accountId}")
    // 保持运行：进程生命周期由验收方管理（测试结束 destroy）
    Thread.currentThread().join()
}

/** 启动失败收尾：停回调、停处理队列、非零码退出（禁止带病闭环）。 */
private fun failStartup(log: PrintStream, callback: CallbackServer?, loop: AgentLoop, code: Int) {
    callback?.stop()
    loop.shutdown()
    log.println("MOCKAGENT STARTUP_FAILED exit_code=$code")
    kotlin.system.exitProcess(code)
}
