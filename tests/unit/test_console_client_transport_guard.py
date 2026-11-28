"""管理控制台 API 客户端的传输层错误分类守卫（D-A-392 回归面）。

`web/console/src/api/client.js` 的 `request()` 是总览 / 自助注册 / 服务器设置三页
共用的唯一数据入口。修复前有四类实测缺陷：

1. HTTP 非 2xx 且响应体是合法 JSON 但没有 `error` 字段（网关的 `{}` / `{"detail":...}`）
   被当作成功返回，页面随后读取 `metadata.display_name` 抛 TypeError 白屏。
2. 响应体为 JSON `null` / 数组 / 字符串时，`body.error` 直接抛 TypeError。
3. 非 JSON 响应被标注为 `OCH-7002`——该码在 `contracts/errors.yaml` 的语义是「迁移失败」，
   与前端传输层失败无关，属错误码误用。
4. 无超时：服务端不响应时 `fetch` 永久挂起，页面永远停在「正在加载…」。

本判据不读源码字符串猜测行为，而是用 node 真实执行 ESM 模块并注入 `fetchImpl`，
逐项断言可观察结果（成功返回 / 服务端错误保留 / 非 2xx / null 体 / 非 JSON /
超时 / 断网），另加两条源码结构断言（超时确实接线、不再误用 OCH-7002）。
"""

from __future__ import annotations

import json
import shutil
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
CLIENT = REPO_ROOT / "web" / "console" / "src" / "api" / "client.js"

NODE_HARNESS = r"""
import { pathToFileURL } from 'node:url'

const mod = await import(pathToFileURL(process.argv[1]).href)

const out = []
async function run(name, fn) {
  try {
    out.push({ name, result: await fn() })
  } catch (exc) {
    out.push({
      name,
      error: {
        code: exc?.code ?? null,
        name: exc?.name ?? null,
        message: exc?.message ?? String(exc),
        retryable: exc?.retryable ?? null,
        retryAfterSeconds: exc?.retryAfterSeconds ?? null,
        status: exc?.status ?? null,
      },
    })
  }
}

const jsonResponse = (obj, status = 200) =>
  new Response(JSON.stringify(obj), {
    status,
    headers: { 'content-type': 'application/json' },
  })

await run('success', async () => {
  let seen = null
  const body = await mod.request('/x', {
    fetchImpl: async (path, init) => {
      seen = { path, version: init.headers['X-Openchat-Api-Version'] }
      return jsonResponse({ data: { value: 7 }, meta: { requestId: 'r' } })
    },
  })
  return { value: body.data.value, path: seen.path, version: seen.version }
})

await run('server-error', async () => {
  await mod.request('/x', {
    fetchImpl: async () =>
      jsonResponse(
        { error: { code: 'OCH-5001', message: 'rate', retryable: true, retryAfterSeconds: 5 } },
        429,
      ),
  })
})

await run('http-500-empty', async () => {
  await mod.request('/x', { fetchImpl: async () => jsonResponse({}, 500) })
})

await run('null-body', async () => {
  await mod.request('/x', { fetchImpl: async () => jsonResponse(null, 200) })
})

await run('non-json', async () => {
  await mod.request('/x', {
    fetchImpl: async () => new Response('<html>bad gateway</html>', { status: 200 }),
  })
})

await run('timeout', async () => {
  await mod.request('/x', {
    timeoutMs: 25,
    fetchImpl: (_path, init) =>
      new Promise((_resolve, reject) => {
        init.signal.addEventListener('abort', () => {
          const exc = new Error('aborted')
          exc.name = 'AbortError'
          reject(exc)
        })
      }),
  })
})

await run('network', async () => {
  await mod.request('/x', {
    fetchImpl: async () => {
      throw new TypeError('fetch failed')
    },
  })
})

console.log(JSON.stringify(out))
"""


class ConsoleClientTransportGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        node = shutil.which("node")
        if node is None:
            raise AssertionError(
                "node 不在 PATH 中：控制台构建依赖 node，传输层判据必须真实执行模块"
            )
        completed = subprocess.run(
            [node, "--input-type=module", "-e", NODE_HARNESS, str(CLIENT)],
            cwd=REPO_ROOT,
            capture_output=True,
            # node 以 UTF-8 输出；Windows 默认按 locale（GBK）解码会在读取线程里
            # 抛 UnicodeDecodeError 并让 stdout 变成 None（D-A-392 实测）。
            encoding="utf-8",
            errors="replace",
            timeout=120,
        )
        if completed.returncode != 0:
            raise AssertionError(
                f"node harness 执行失败（exit={completed.returncode}）:\n{completed.stderr}"
            )
        lines = [line for line in completed.stdout.splitlines() if line.strip()]
        if not lines:
            raise AssertionError(f"node harness 无输出:\n{completed.stderr}")
        cls.observed = {row["name"]: row for row in json.loads(lines[-1])}

    def _error(self, name: str) -> dict:
        row = self.observed.get(name)
        self.assertIsNotNone(row, f"缺少用例结果: {name}")
        self.assertIn("error", row, f"用例 {name} 应失败，却成功返回: {row}")
        return row["error"]

    def test_success_returns_envelope_and_sends_api_version_header(self) -> None:
        row = self.observed["success"]
        self.assertIn("result", row, f"成功路径不应抛错: {row}")
        self.assertEqual(
            row["result"],
            {"value": 7, "path": "/x", "version": "v1"},
        )

    def test_server_structured_error_keeps_code_and_retry_metadata(self) -> None:
        error = self._error("server-error")
        self.assertEqual(error["code"], "OCH-5001")
        self.assertIs(error["retryable"], True)
        self.assertEqual(error["retryAfterSeconds"], 5)

    def test_non_2xx_without_error_field_is_not_treated_as_success(self) -> None:
        error = self._error("http-500-empty")
        self.assertEqual(error["code"], "CLIENT-HTTP-ERROR")
        self.assertEqual(error["status"], 500)
        self.assertIs(error["retryable"], True)

    def test_null_json_body_is_invalid_response(self) -> None:
        error = self._error("null-body")
        self.assertEqual(error["code"], "CLIENT-INVALID-RESPONSE")

    def test_non_json_body_is_invalid_response(self) -> None:
        error = self._error("non-json")
        self.assertEqual(error["code"], "CLIENT-INVALID-RESPONSE")

    def test_timeout_aborts_and_reports_retryable_client_timeout(self) -> None:
        error = self._error("timeout")
        self.assertEqual(error["code"], "CLIENT-TIMEOUT")
        self.assertIs(error["retryable"], True)

    def test_network_failure_is_retryable_client_network_error(self) -> None:
        error = self._error("network")
        self.assertEqual(error["code"], "CLIENT-NETWORK")
        self.assertIs(error["retryable"], True)

    def test_source_wires_timeout_and_does_not_misuse_migration_error_code(self) -> None:
        source = CLIENT.read_text(encoding="utf-8")
        self.assertIn("AbortController", source)
        self.assertIn("clearTimeout(timer)", source)
        self.assertIn("export const REQUEST_TIMEOUT_MS", source)
        self.assertNotIn(
            "OCH-7002",
            source,
            "OCH-7002 在 contracts/errors.yaml 的语义是「迁移失败」，不得用于前端传输层失败",
        )


if __name__ == "__main__":
    unittest.main()
