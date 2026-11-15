package openchat.adapters.push

/**
 * 推送适配器 SPI（T-P5-08 / 规格 C26、1338 行、附录 B「push-adapter」行 / 附录 I CFG-45、CFG-46）。
 *
 * 判据锚点：
 * - 系统通知采用**可插拔**适配器（FCM 或国内厂商通道）；**未配置时核心聊天、消息同步与
 *   WebSocket 完全照常**，只是没有系统通知（规格 1934 行）；
 * - 推送不是业务主数据通道（规格 637 行「不保存业务主数据，未配置推送不影响聊天」）：
 *   适配器只做「把一条已经落库的通知事实投递出去」这一件事，不参与消息入库；
 * - 凭证只由对应服务器管理员配置，**日志与开源示例不得包含真实凭证**（SEC-018）：
 *   CFG-46 只存环境变量名、凭证值只在适配器实例内部持有，[PushAdapter.id] 与
 *   toString 均不得暴露凭证；
 * - 已配置 / 未配置 / 失败三态均不得影响核心消息同步（规格 1117、1937 行）——
 *   失败隔离由 [PushNotificationDispatcher] 承担，适配器异常绝不向上抛。
 *
 * 本模块按计划书 3.3 只依赖 contracts（SPI 类型自包含），不反向依赖 server/core。
 */
interface PushAdapter {
    /** CFG-45 登记标识（唯一可出现在 OCH_PUSH_ADAPTER 的取值）。 */
    val id: String

    /**
     * 投递一条系统通知。
     *
     * 实现约定：只做输入输出判定，不写库、不发业务事件、不重试（重试策略若需要由上层
     * 按失败态决定，本任务不发明未登记的推送重试配置）。实现应自行限定阻塞时间；
     * 抛出异常一律由分发器收敛为失败态（不向上传播）。
     */
    fun deliver(request: PushDeliveryRequest): PushDeliveryResult
}

/**
 * 一次推送投递请求。
 *
 * [notificationId] 由服务端生成（调用方保证同一条通知重发使用同一 ID，供接收端去重）；
 * [data] 只允许载荷摘要类字段，禁止携带消息正文以外的私密内容（SEC-010 日志脱敏口径的
 * 同一精神：推送载荷不进日志）。
 */
data class PushDeliveryRequest(
    val notificationId: String,
    /** 接收账号 ID（内部 UUID；推送正文由消息内容决定，不由本模块生成）。 */
    val recipientAccountId: String,
    val title: String,
    val body: String,
    val data: Map<String, String> = emptyMap(),
) {
    init {
        require(notificationId.isNotBlank()) { "推送通知 ID 不能为空" }
        require(recipientAccountId.isNotBlank()) { "推送接收账号不能为空" }
    }

    /** 载荷不进日志：toString 只保留标识与字段个数（SEC-010 / SEC-018）。 */
    override fun toString(): String =
        "PushDeliveryRequest(notificationId=$notificationId, recipientAccountId=$recipientAccountId, " +
            "dataFields=${data.size})"
}

/**
 * 推送投递结果三态之外的业务终态（「已配置 / 未配置 / 失败」三态见
 * [PushDispatchOutcome]；本类型是「已配置」分支下适配器自报的结果）。
 */
sealed interface PushDeliveryResult {
    /** 适配器自报投递成功（服务商消息 ID 由适配器产生，可为空当服务商不返回）。 */
    data class Delivered(val providerMessageId: String? = null) : PushDeliveryResult

    /** 可重试失败（服务商超时 / 5xx / 限流）：调用方可按 CFG-35 建议退避后重发同一通知 ID。 */
    data class Retryable(val reason: String, val retryAfterSeconds: Long? = null) : PushDeliveryResult

    /** 不可重试失败（凭证失效 / 目标令牌失效 / 载荷被拒）：重发同一请求不会成功。 */
    data class Rejected(val reason: String) : PushDeliveryResult
}

/**
 * 模拟推送适配器（开发与验收用：**不接真实厂商凭证**，不发起任何外部调用）。
 *
 * 规格 666 行的同类先例（开发模式必须提供模拟转写适配器）在此沿用：同一请求永远产出
 * 同一结果，供确定性验收断言。它证明「已配置」分支的装配与分发链路可用，但**不冒充**
 * 真实 FCM / 厂商通道——真实适配器随其接入在 [PushAdapterRegistry] 登记（配置侧零改动）。
 *
 * 凭证处理（SEC-018）：构造期只校验非空，实例内部仅保留其 SHA-256 指纹前缀作为
 * 「哪把密钥」的诊断锚点，**不保存也不输出明文**。
 */
class SimulatedPushAdapter(credential: String) : PushAdapter {

    init {
        require(credential.isNotBlank()) { "推送适配器凭证不能为空（CFG-46 所指环境变量必须存在）" }
    }

    override val id: String = IDENTIFIER

    /** 凭证指纹前缀（诊断用；不可逆、不可用于投递）。 */
    private val credentialFingerprint: String = sha256Hex(credential).take(8)

    override fun deliver(request: PushDeliveryRequest): PushDeliveryResult =
        PushDeliveryResult.Delivered(providerMessageId = "simulated-$credentialFingerprint-${request.notificationId}")

    override fun toString(): String = "SimulatedPushAdapter(id=$id, credentialFingerprint=$credentialFingerprint)"

    companion object {
        /** CFG-45 登记标识（唯一已登记适配器；真实厂商适配器随其接入在此登记）。 */
        const val IDENTIFIER = "simulated"

        private fun sha256Hex(value: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

/**
 * 推送适配器注册表（CFG-45 白名单的唯一事实源）：只有在此登记的标识才允许出现在
 * OCH_PUSH_ADAPTER；填了未登记标识必须**启动失败并列出可用值**，
 * 禁止偷偷改走其他厂商（规格 1938 行「缺失 / 非法」口径）。
 *
 * 注册机制即真实适配器扩展点：接入 FCM 或国内厂商通道时在 [ALL] 登记其标识与工厂，
 * 配置侧与调用侧零改动。
 */
object PushAdapterRegistry {

    /** 标识 → 工厂（凭证明文只进工厂，不落配置、不落日志）。 */
    val ALL: Map<String, (String) -> PushAdapter> = mapOf(
        SimulatedPushAdapter.IDENTIFIER to { credential -> SimulatedPushAdapter(credential) },
    )

    fun registeredIdentifiers(): List<String> = ALL.keys.sorted()

    /**
     * 按 CFG-45 标识 + CFG-46 取到的凭证构造适配器。
     * 未登记标识抛 [IllegalStateException] 并列出可用值；凭证缺失同样失败（不降级为空实现）。
     */
    fun create(identifier: String, credential: String): PushAdapter =
        ALL[identifier]?.invoke(credential)
            ?: throw IllegalStateException(
                "OCH_PUSH_ADAPTER 未登记: $identifier（可用值: ${registeredIdentifiers().joinToString(", ")}）",
            )
}

/**
 * 推送分发结果三态（规格 1937 行「三态降级（已配置 / 未配置 / 失败）」的机读表达）。
 * 三态都**不是**业务失败：任何一态都不得阻塞消息入库、事件投递或 WebSocket 推送。
 */
sealed interface PushDispatchOutcome {
    /** 未配置（CFG-45 / 46 皆空）：合法降级，纯 no-op，应用内提醒照常。 */
    data object NotConfigured : PushDispatchOutcome

    /** 已配置且适配器自报成功。 */
    data class Delivered(val adapterId: String, val providerMessageId: String?) : PushDispatchOutcome

    /** 已配置但投递失败（含适配器抛异常）；[retryable] 由适配器失败态或异常语义决定。 */
    data class Failed(
        val adapterId: String,
        val retryable: Boolean,
        val reason: String,
        val retryAfterSeconds: Long? = null,
    ) : PushDispatchOutcome
}

/**
 * 推送分发器（T-P5-08 降级与故障隔离的唯一入口）。
 *
 * 判据锚点：
 * - **[adapter] 为 null = 未配置**：`dispatch` 返回 [PushDispatchOutcome.NotConfigured]，
 *   不抛异常、不写任何数据、不查任何表——核心聊天路径完全不知道推送是否存在；
 * - **失败隔离**：适配器抛出的任何 Throwable（含 Error 之外的一切运行期异常、超时异常、
 *   凭据错误）都在此收敛为 [PushDispatchOutcome.Failed]，**绝不向上传播**——规格 1937 行
 *   「推送失败不得阻塞消息入库或事件投递」必须由调用链的每个入口都成立，因此本类
 *   `dispatch` 方法在签名上不声明任何 checked 语义且不抛出（`@Throws` 无）；
 * - **不发明推送重试配置**：可重试失败只带适配器自报的建议退避（若无则 null），
 *   是否退避重发由上层任务（T-P8-01 三态接入）决定；本层不落库、不排定时器。
 *
 * 装配期即决定三态之一（[fromEnvironment]）：CFG-45 空 → 未配置；CFG-45 已登记且
 * CFG-46 所指环境变量存在 → 已配置；其余情形由 server-jvm 配置校验在启动期拦截
 * （本类不重复做配置诊断，只做防御性失败）。
 */
class PushNotificationDispatcher(private val adapter: PushAdapter?) {

    /** 当前三态中的静态两态（已配置与否）；失败态按次投递产生。 */
    val configured: Boolean get() = adapter != null

    /** CFG-45 标识（未配置为 null）；不含凭证。 */
    val adapterId: String? get() = adapter?.id

    /**
     * 投递一条通知。**任何情况下不抛出**（故障隔离）：未配置返回 [PushDispatchOutcome.NotConfigured]，
     * 适配器失败返回 [PushDispatchOutcome.Failed]。
     */
    fun dispatch(request: PushDeliveryRequest): PushDispatchOutcome {
        val target = adapter ?: return PushDispatchOutcome.NotConfigured
        val id = target.id
        return try {
            when (val result = target.deliver(request)) {
                is PushDeliveryResult.Delivered ->
                    PushDispatchOutcome.Delivered(adapterId = id, providerMessageId = result.providerMessageId)
                is PushDeliveryResult.Retryable -> PushDispatchOutcome.Failed(
                    adapterId = id,
                    retryable = true,
                    reason = result.reason,
                    retryAfterSeconds = result.retryAfterSeconds,
                )
                is PushDeliveryResult.Rejected -> PushDispatchOutcome.Failed(
                    adapterId = id,
                    retryable = false,
                    reason = result.reason,
                )
            }
        } catch (exc: Throwable) {
            // 稳定文案，不回显异常消息里的可能凭证片段，不带堆栈（手册 2.4 稳定文案口径）
            PushDispatchOutcome.Failed(
                adapterId = id,
                retryable = true,
                reason = "推送适配器异常（${exc.javaClass.simpleName}），已隔离不影响核心消息同步",
            )
        }
    }

    override fun toString(): String =
        "PushNotificationDispatcher(state=${if (adapter == null) "not-configured" else "configured:$adapterId"})"

    companion object {
        /** 未配置推送（合法降级：核心聊天照常，仅无系统通知）。 */
        fun unconfigured(): PushNotificationDispatcher = PushNotificationDispatcher(adapter = null)

        /**
         * 按 CFG-45 / CFG-46 装配（启动期）：标识为空 = 未配置；否则从 [credentialEnvName]
         * 指向的环境变量读取凭证并构造已登记适配器。
         *
         * 配置不合法（标识未登记 / 凭证缺失）由 server-jvm 的启动期校验点名拦截
         * （OchRuntimeConfig）；本函数在防御性地收到非法组合时构造**未配置**分发器，
         * 而不是带病启用——避免把「配置错误」伪装成「推送可用」。
         */
        fun fromEnvironment(
            identifier: String?,
            credentialEnvName: String?,
            env: (String) -> String? = System::getenv,
        ): PushNotificationDispatcher {
            val id = identifier?.trim().takeUnless { it.isNullOrEmpty() } ?: return unconfigured()
            val envName = credentialEnvName?.trim().takeUnless { it.isNullOrEmpty() } ?: return unconfigured()
            val credential = env(envName)?.trim().takeUnless { it.isNullOrEmpty() } ?: return unconfigured()
            val adapter = runCatching { PushAdapterRegistry.create(id, credential) }.getOrNull()
                ?: return unconfigured()
            return PushNotificationDispatcher(adapter)
        }
    }
}
