package openchat.core.obs

/**
 * 运行日志级别（CFG-56 `OCH_LOG_LEVEL` / 附录 I / 规格 2023 行）。
 *
 * 判据锚点：
 * - 规格 CFG-56「类型 / 单位：枚举字符串（**已登记的日志级别**）」——取值必须封闭在本枚举内，
 *   填未登记级别时启动失败并列出可用值，**禁止用「全量调试」兜底**（`OchRuntimeConfig` 装配期校验）；
 * - 「任何级别都不得打印凭证、密钥、消息正文或隐私数据」由 CK-13 / 脱密门禁在产物侧承担，
 *   与本枚举无耦合——本枚举只负责「写多详细」，不放宽任何脱密判据；
 * - 本类型放在 core 而不是 server-jvm：日志级别是跨模块的观测口径（relay / tools 将来同用），
 *   具体日志框架（logback）的绑定留在装配层，core 不依赖任何日志实现。
 */
enum class OpenchatLogLevel(val wire: String) {
    TRACE("trace"),
    DEBUG("debug"),
    INFO("info"),
    WARN("warn"),
    ERROR("error"),
    ;

    companion object {
        /** 未登记取值返回 null（调用方必须报错，禁止静默回落）。 */
        fun fromWire(value: String): OpenchatLogLevel? = entries.firstOrNull { it.wire == value }

        /** 已登记取值的有序清单（启动失败时点名可用值，口径同 `VerificationMethod`）。 */
        fun registeredValues(): List<String> = entries.map { it.wire }
    }
}
