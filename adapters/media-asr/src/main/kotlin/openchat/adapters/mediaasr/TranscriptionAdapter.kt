package openchat.adapters.mediaasr

/**
 * 语音转写适配器 SPI（T-P3-04 / FR-AUD-006 / 规格附录 I CFG-13 / 计划书 3.3 media-asr-adapter 模块）。
 *
 * 平台不内嵌大模型（规格边界 9）：转写经可插拔适配器接入，具体凭证只存服务端环境
 * （FR-AUD-006，凭证不入库、不进配置、不出服务端）。CFG-13 `OCH_MEDIA_TRANSCRIBE_ADAPTER`
 * 为空 = 不启用转写（合法降级，语音照常收发）；填了未登记标识 = 启动失败并列出可用标识
 * （[TranscriptionRegistry.require]，禁止回退到未登记的第三方服务）。
 *
 * 适配器实现是纯输入输出判定（不写库、不发事件、不碰原媒体文件）：转写失败绝不破坏
 * 原媒体（FR-AUD-005）由 server/core TranscriptionService 的单写路径保证——适配器返回值
 * 只是任务状态机的输入，media_asset 行与受控存储文件在任何转写结果下零写路径。
 * 本模块按计划书 3.3 只依赖 contracts（SPI 类型自包含，不反向依赖 server/core 领域层）。
 */
interface TranscriptionAdapter {
    val id: String

    /**
     * 对一段已受理的语音内容产出转写结果：成功文本、失败原因或不支持判定。
     * 实现只做纯输入输出判定；抛出异常按「失败」终态收敛（原因记稳定文案，
     * 不含内部堆栈，手册 2.4 稳定文案口径）。
     */
    fun transcribe(request: TranscriptionRequest): TranscriptionResult
}

/** 转写输入：已受理（available）的语音媒体行 + 内容字节（受控存储读取）。 */
data class TranscriptionRequest(
    val mediaId: String,
    val format: String,
    val durationMs: Long?,
    val content: ByteArray,
)

/** 转写结果三态（附录 E 终态：成功 / 失败 / 不支持；处理中状态由任务层持有）。 */
sealed interface TranscriptionResult {
    /** 转写成功，文本必非空。 */
    data class Text(val text: String) : TranscriptionResult

    /** 转写失败（适配器异常 / 服务不可用 / 解析失败等），原因进 reason 字段。 */
    data class Failed(val reason: String) : TranscriptionResult

    /** 适配器不支持该语音（封装 / 时长 / 语言等），原因进 reason 字段。 */
    data class Unsupported(val reason: String) : TranscriptionResult
}

/**
 * 模拟转写适配器（规格 666 行：开发模式下必须提供模拟转写适配器；计划书 media-asr-adapter
 * 模块「本地模拟实现可支持完整开发测试」）。确定性纯函数：同一段输入永远产出同一段文本，
 * 供验收与测试断言；不发起任何外部调用。
 */
class SimulatedTranscriptionAdapter : TranscriptionAdapter {
    override val id: String = IDENTIFIER

    override fun transcribe(request: TranscriptionRequest): TranscriptionResult {
        val digest = sha256Hex(request.content).take(12)
        val seconds = request.durationMs?.let { "%d".format(it / 1000) } ?: "-"
        return TranscriptionResult.Text(
            text = "[simulated] media=${request.mediaId} format=${request.format} " +
                "duration=${seconds}s sha256=$digest",
        )
    }

    companion object {
        /** CFG-13 登记标识（唯一已登记适配器；真实转写服务适配器随其接入在此注册）。 */
        const val IDENTIFIER = "simulated"

        private fun sha256Hex(content: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(content)
                .joinToString("") { "%02x".format(it) }
    }
}

/**
 * 适配器注册表（CFG-13 白名单的唯一事实源）：只有在此登记的适配器标识才允许出现在
 * OCH_MEDIA_TRANSCRIBE_ADAPTER。注册机制即真实适配器扩展点——接入真实转写服务时在
 * [ALL] 登记其标识与实现，配置侧零改动。
 */
object TranscriptionRegistry {
    val ALL: Map<String, TranscriptionAdapter> =
        mapOf(SimulatedTranscriptionAdapter.IDENTIFIER to SimulatedTranscriptionAdapter())

    /** 启动期解析 CFG-13：未登记标识启动失败并列出可用标识（CFG-13「缺失 / 非法」口径）。 */
    fun require(identifier: String): TranscriptionAdapter =
        ALL[identifier]
            ?: throw IllegalStateException(
                "OCH_MEDIA_TRANSCRIBE_ADAPTER 未登记: $identifier（可用值: ${ALL.keys.sorted().joinToString(", ")}）",
            )
}
