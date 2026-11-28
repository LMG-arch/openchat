package openchat.server

import openchat.persistence.DataRoot
import openchat.persistence.Platform
import java.nio.file.Path

/**
 * JVM 启动期的「数据根 + 运行时配置」装配（CFG-64 / 规格 10.16.2；D-A-389）。
 *
 * 顺序要求：`OCH_DATA_DIR` 的缺省解析必须先于配置装配发生。此前 `main()` 直接依赖
 * `OchRuntimeConfig.required("OCH_DATA_DIR")`，与规格「缺失时按三端默认路径初始化」相悖，
 * 使 `DataRoot.fromEnvironment()` 的平台默认路径成为只有测试在用的死代码。
 *
 * 本装配把解析结果以 `OCH_DATA_DIR` 注入环境快照后再交给 `OchRuntimeConfig`：
 * - 显式绝对路径 → 原样使用；
 * - 空值 / 缺失 → Windows `%LOCALAPPDATA%\openchat\data\`、Linux
 *   `$XDG_DATA_HOME/openchat/data/`（未设置时 `~/.local/share/openchat/data/`）；
 * - 相对路径 / 无法确定默认值 / 单设派生只读变量 → 启动失败并点名变量（`OCH-1007`）。
 *
 * `dataRoot.resolvedFrom` 由启动日志打印，运维可据此核对「为什么落在这个目录」。
 */
data class ServerRuntime(
    val config: OchRuntimeConfig,
    val dataRoot: DataRoot,
)

/** 按规格 10.16.2 解析数据根后装配运行期配置；任何失败都在启动期显式抛出。 */
fun loadServerRuntime(
    env: Map<String, String> = System.getenv(),
    platform: Platform = Platform.detect(),
    androidPrivateBaseDir: Path? = null,
): ServerRuntime {
    val dataRoot = DataRoot.fromEnvironment(env, platform, androidPrivateBaseDir)
    // 只覆盖 OCH_DATA_DIR 一项：其余变量仍按部署环境原样校验，缺一个就点名一个。
    val effectiveEnv = env.toMutableMap()
    effectiveEnv[DataRoot.DATA_DIR_VAR] = dataRoot.path.toString()
    val config = OchRuntimeConfig.fromEnv(effectiveEnv::get)
    return ServerRuntime(config = config, dataRoot = dataRoot)
}
