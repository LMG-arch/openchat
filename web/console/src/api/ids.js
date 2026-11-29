// 请求标识生成（D-A-396）：审核页的幂等键不能依赖安全上下文才有的 API。
//
// 背景：`Crypto.randomUUID()` 只在安全上下文（HTTPS 或 localhost）可用。管理控制台经
// 普通 HTTP 在局域网访问时它是 undefined，登录 / 处置 / 解封会在发请求前抛
// `TypeError: crypto.randomUUID is not a function`，审核页整体不可用。
// `Crypto.getRandomValues()` 不受安全上下文限制，可生成等价的随机字节。
//
// 生成结果只用于「同一次业务操作的重试可关联」的幂等键与登录请求标识，
// 不参与鉴权或加密；Math.random 兜底仅在既无 randomUUID 也无 getRandomValues 的
// 异常环境（如被裁剪的旧 WebView）下使用，保证控制台不因环境差异直接崩溃。

const HEX_BYTE = Array.from({ length: 256 }, (_, i) => i.toString(16).padStart(2, '0'))

/** 把 16 字节按 RFC 4122 UUID v4（版本位 0100、变体位 10xx）格式化。 */
function formatUuidV4(bytes) {
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const h = HEX_BYTE
  return `${h[bytes[0]]}${h[bytes[1]]}${h[bytes[2]]}${h[bytes[3]]}-`
    + `${h[bytes[4]]}${h[bytes[5]]}-`
    + `${h[bytes[6]]}${h[bytes[7]]}-`
    + `${h[bytes[8]]}${h[bytes[9]]}-`
    + `${h[bytes[10]]}${h[bytes[11]]}${h[bytes[12]]}${h[bytes[13]]}${h[bytes[14]]}${h[bytes[15]]}`
}

/**
 * 生成带前缀的请求标识。
 *
 * @param {string} [prefix] 前缀（缺省 `console-`）；传空串则返回裸 UUID。
 * @returns {string}
 */
export function newRequestId(prefix = 'console-') {
  const cryptoObj = globalThis.crypto
  if (cryptoObj && typeof cryptoObj.randomUUID === 'function') {
    return `${prefix}${cryptoObj.randomUUID()}`
  }
  const bytes = new Uint8Array(16)
  if (cryptoObj && typeof cryptoObj.getRandomValues === 'function') {
    cryptoObj.getRandomValues(bytes)
  } else {
    for (let i = 0; i < bytes.length; i += 1) {
      bytes[i] = Math.floor(Math.random() * 256)
    }
  }
  return `${prefix}${formatUuidV4(bytes)}`
}
