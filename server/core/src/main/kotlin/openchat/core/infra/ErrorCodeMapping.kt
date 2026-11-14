package openchat.core.infra

import openchat.contracts.error.OchErrorCode

/**
 * 稳定错误码提取（手册 2.5：每个失败响应必须带契约登记的 OCH- 码；R: 全工程唯一映射点）。
 *
 * 领域异常按约定携带 `val errorCode: OchErrorCode` 属性（auth / account / relation /
 * discovery 各模型统一口径）；[WritePipeline.ErrorCodeCarrier] 是管线内部异常的显式实现。
 * 提取经 Java 反射读取 `getErrorCode()`，避免为每个领域异常逐一改签名。
 */
fun carriedErrorCode(exc: Throwable): OchErrorCode? = when (exc) {
    is WritePipeline.ErrorCodeCarrier -> exc.errorCode
    else ->
        try {
            exc.javaClass.methods
                .firstOrNull {
                    it.name == "getErrorCode" && OchErrorCode::class.java.isAssignableFrom(it.returnType)
                }
                ?.invoke(exc) as? OchErrorCode
        } catch (_: Exception) {
            null
        }
}
