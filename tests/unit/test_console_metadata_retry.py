"""控制台只读元信息页的加载重试与晚到响应守卫（D-A-402）。

`OverviewPage.vue` / `ServerSettingsPage.vue` / `RegistrationConfigPage.vue` 原先只在
`onMounted` 里请求一次 `GET /api/server/v1/metadata`，失败后页面永久停在错误态：服务器
重启、升级或网络瞬断之后，运维只能切换路由或整页刷新才能恢复。

本判据用 node 真实执行 `web/console/src/api/metadataLoad.js` 的纯状态机与
`MetadataLoadController`，覆盖：成功、可重试错误、不可重试错误、响应缺 `data` 段、
失败后重试成功、并发重试时晚到旧响应被丢弃、非 Error 抛出物归一化、错误视图为空、
重试期间保留上次数据、构造函数类型校验。

另含源码守卫：三页都必须经 `useMetadata` + `MetadataLoadController` 加载、错误态
渲染错误码与消息并提供「重试」按钮；不得退回 `onMounted(async ...)` 的一次性请求。
零路由 / 字段 / 错误码 / 事件 / 迁移 / 契约改动。
"""

from __future__ import annotations

import json
import shutil
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MODULE = REPO_ROOT / "web" / "console" / "src" / "api" / "metadataLoad.js"
COMPOSABLE = REPO_ROOT / "web" / "console" / "src" / "composables" / "useMetadata.js"
PAGES = {
    "overview": REPO_ROOT / "web" / "console" / "src" / "pages" / "OverviewPage.vue",
    "settings": REPO_ROOT / "web" / "console" / "src" / "pages" / "ServerSettingsPage.vue",
    "registration": REPO_ROOT / "web" / "console" / "src" / "pages" / "RegistrationConfigPage.vue",
}

NODE_HARNESS = r"""
import { pathToFileURL } from 'node:url'

const mod = await import(pathToFileURL(process.argv[1]).href)
const {
  MetadataLoadController,
  createLoadState,
  beginAttempt,
  succeeded,
  metadataErrorView,
} = mod

const mk = (message, extra = {}) => Object.assign(new Error(message), extra)

// D-A-405：控制器在 ready 前按 server.schema.json 校验 required 字段；
// 状态机用例的数据必须是契约合法形态，否则会被判为 CLIENT-INVALID-RESPONSE。
const valid = (extra = {}) => ({
  server_id: 's1',
  display_name: '测试服务器',
  base_url: 'https://chat.example.test',
  cert_fingerprint: 'a'.repeat(64),
  server_version: '1.0.0',
  contract_version: '1.0.0',
  federation: { enabled: false, disabled_notice_enabled: true },
  registration: { self_enabled: true },
  media: { max_file_bytes: 1024, max_voice_seconds: 60, storage_bytes_per_account: 1048576 },
  ...extra,
})
const out = []

// 1. 正常成功
{
  const c = new MetadataLoadController(async () => ({ data: valid() }))
  const s = await c.load()
  out.push({
    name: 'success',
    result: { status: s.status, data: s.data, error: s.error, attempt: s.attempt },
  })
}

// 2. 可重试传输错误
{
  const c = new MetadataLoadController(async () => {
    throw mk('请求超时（30000 ms）', { code: 'CLIENT-TIMEOUT', retryable: true })
  })
  const s = await c.load()
  out.push({
    name: 'retryable_error',
    result: {
      status: s.status,
      code: s.error.code,
      retryable: s.error.retryable,
      data: s.data,
      view: metadataErrorView(s),
    },
  })
}

// 3. 不可重试错误：不得臆造「可重试」
{
  const c = new MetadataLoadController(async () => {
    throw mk('举报状态不符', { code: 'OCH-4002' })
  })
  const s = await c.load()
  out.push({
    name: 'non_retryable_error',
    result: { status: s.status, retryable: s.error.retryable, view: metadataErrorView(s) },
  })
}

// 4. 响应缺少对象形态的 data 段：按不可重试错误处理，不交给模板解引用
{
  const results = []
  for (const body of [{ data: null }, { data: [1, 2] }, null, {}]) {
    const c = new MetadataLoadController(async () => body)
    const s = await c.load()
    results.push({
      status: s.status,
      code: s.error?.code ?? null,
      retryable: s.error?.retryable ?? null,
      data: s.data,
    })
  }
  out.push({ name: 'invalid_data', result: results })
}

// 5. 失败后重试成功（attempt 递增）
{
  let calls = 0
  const c = new MetadataLoadController(async () => {
    calls += 1
    if (calls === 1) throw mk('无法连接服务器', { code: 'CLIENT-NETWORK', retryable: true })
    return { data: valid({ server_id: 'ok' }) }
  })
  const first = await c.load()
  const second = await c.load()
  out.push({
    name: 'retry_after_failure',
    result: {
      first: { status: first.status, code: first.error?.code ?? null, attempt: first.attempt },
      second: {
        status: second.status,
        data: second.data,
        error: second.error,
        attempt: second.attempt,
      },
    },
  })
}

// 6. 并发重试：晚到的旧响应必须被丢弃，不得覆盖新结果
{
  const deferred = () => {
    let resolve
    const promise = new Promise((r) => { resolve = r })
    return { promise, resolve }
  }
  const a = deferred()
  const b = deferred()
  const queue = [a.promise, b.promise]
  const c = new MetadataLoadController(() => queue.shift())
  const p1 = c.load()
  const p2 = c.load()
  b.resolve({ data: valid({ tag: 'B' }) })
  const s2 = await p2
  a.resolve({ data: valid({ tag: 'A' }) })
  const s1 = await p1
  out.push({
    name: 'stale_discarded',
    result: {
      second: { status: s2.status, tag: s2.data?.tag ?? null, attempt: s2.attempt },
      first: { status: s1.status, tag: s1.data?.tag ?? null, attempt: s1.attempt },
      final: {
        status: c.snapshot.status,
        tag: c.snapshot.data?.tag ?? null,
        attempt: c.snapshot.attempt,
      },
    },
  })
}

// 7. 非 Error 抛出物归一化
{
  const c = new MetadataLoadController(async () => {
    throw 'boom'
  })
  const s = await c.load()
  out.push({
    name: 'non_error_throw',
    result: {
      status: s.status,
      code: s.error.code,
      message: s.error.message,
      retryable: s.error.retryable,
      view: metadataErrorView(s),
    },
  })
}

// 8. 非错误态不渲染错误块
out.push({
  name: 'no_error_view',
  result: {
    initial: metadataErrorView(createLoadState()),
    ready: metadataErrorView(succeeded(beginAttempt(createLoadState()), { a: 1 })),
  },
})

// 9. 重试期间保留上一次数据（可区分首次加载与刷新）
{
  const ready = succeeded(beginAttempt(createLoadState()), { a: 1 })
  const loading = beginAttempt(ready)
  out.push({
    name: 'retry_keeps_previous_data',
    result: {
      status: loading.status,
      data: loading.data,
      error: loading.error,
      attempt: loading.attempt,
    },
  })
}

// 10. 构造函数拒绝非函数
{
  let threw = null
  try {
    new MetadataLoadController(null)
  } catch (exc) {
    threw = exc
  }
  out.push({
    name: 'requires_fetch',
    result: { name: threw?.name ?? null, message: threw?.message ?? null },
  })
}

console.log(JSON.stringify(out))
"""


def run_harness() -> dict[str, object]:
    node = shutil.which("node")
    if node is None:
        raise unittest.SkipTest(
            "node 不在 PATH 中：控制台构建依赖 node，加载状态机判据必须真实执行模块"
        )
    completed = subprocess.run(
        [node, "--input-type=module", "-e", NODE_HARNESS, str(MODULE)],
        capture_output=True,
        timeout=120,
        check=False,
    )
    stderr = completed.stderr.decode("utf-8", errors="replace")
    if completed.returncode != 0:
        raise AssertionError(f"node harness 执行失败（exit={completed.returncode}）:\n{stderr}")
    stdout = completed.stdout.decode("utf-8", errors="replace").strip()
    if not stdout:
        raise AssertionError(f"node harness 无输出:\n{stderr}")
    return {case["name"]: case.get("result") for case in json.loads(stdout)}


class ConsoleMetadataLoadStateMachineTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.cases = run_harness()

    def result(self, name: str):
        self.assertIn(name, self.cases, f"缺少判据场景: {name}")
        return self.cases[name]

    def test_success_reaches_ready_with_data(self) -> None:
        result = self.result("success")
        self.assertEqual("ready", result["status"])
        self.assertEqual("s1", result["data"]["server_id"])
        self.assertIsNone(result["error"])
        self.assertEqual(1, result["attempt"])

    def test_retryable_error_offers_retry(self) -> None:
        result = self.result("retryable_error")
        self.assertEqual("error", result["status"])
        self.assertEqual("CLIENT-TIMEOUT", result["code"])
        self.assertTrue(result["retryable"])
        self.assertIsNone(result["data"], "失败态不得保留旧数据冒充成功")
        view = result["view"]
        self.assertEqual("CLIENT-TIMEOUT", view["code"])
        self.assertTrue(view["retryable"])
        self.assertIn("可重试", view["hint"])

    def test_non_retryable_error_does_not_promise_retry(self) -> None:
        result = self.result("non_retryable_error")
        self.assertEqual("error", result["status"])
        self.assertFalse(result["retryable"])
        self.assertNotIn("可重试", result["view"]["hint"])

    def test_missing_data_segment_is_client_invalid_response(self) -> None:
        results = self.result("invalid_data")
        self.assertEqual(4, len(results))
        for result in results:
            self.assertEqual("error", result["status"], result)
            self.assertEqual("CLIENT-INVALID-RESPONSE", result["code"], result)
            self.assertFalse(result["retryable"], "响应形态违例不应承诺重试即好")
            self.assertIsNone(result["data"])

    def test_retry_after_failure_recovers_and_counts_attempt(self) -> None:
        result = self.result("retry_after_failure")
        self.assertEqual("error", result["first"]["status"])
        self.assertEqual("CLIENT-NETWORK", result["first"]["code"])
        self.assertEqual(1, result["first"]["attempt"])
        self.assertEqual("ready", result["second"]["status"])
        self.assertEqual("ok", result["second"]["data"]["server_id"])
        self.assertIsNone(result["second"]["error"])
        self.assertEqual(2, result["second"]["attempt"])

    def test_stale_response_is_discarded(self) -> None:
        result = self.result("stale_discarded")
        self.assertEqual("ready", result["second"]["status"])
        self.assertEqual("B", result["second"]["tag"])
        self.assertEqual(2, result["second"]["attempt"])
        self.assertEqual("B", result["first"]["tag"], "晚到的旧响应不得覆盖新响应")
        self.assertEqual(2, result["first"]["attempt"])
        self.assertEqual("B", result["final"]["tag"])
        self.assertEqual(2, result["final"]["attempt"])
        self.assertEqual("ready", result["final"]["status"])

    def test_non_error_throw_is_normalized(self) -> None:
        result = self.result("non_error_throw")
        self.assertEqual("error", result["status"])
        self.assertEqual("CLIENT-UNKNOWN", result["code"])
        self.assertEqual("boom", result["message"])
        self.assertFalse(result["retryable"])
        self.assertEqual("CLIENT-UNKNOWN", result["view"]["code"])

    def test_error_view_is_null_when_not_in_error(self) -> None:
        result = self.result("no_error_view")
        self.assertIsNone(result["initial"])
        self.assertIsNone(result["ready"])

    def test_retry_keeps_previous_data_during_loading(self) -> None:
        result = self.result("retry_keeps_previous_data")
        self.assertEqual("loading", result["status"])
        self.assertEqual({"a": 1}, result["data"])
        self.assertIsNone(result["error"])
        self.assertEqual(2, result["attempt"])

    def test_controller_requires_fetch_function(self) -> None:
        result = self.result("requires_fetch")
        self.assertEqual("TypeError", result["name"])
        self.assertIn("fetchMetadata", result["message"])


class ConsoleMetadataRetrySourceGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.module = MODULE.read_text(encoding="utf-8")
        self.composable = COMPOSABLE.read_text(encoding="utf-8")
        self.pages = {name: path.read_text(encoding="utf-8") for name, path in PAGES.items()}

    def test_modules_are_declared(self) -> None:
        self.assertTrue(MODULE.is_file())
        self.assertTrue(COMPOSABLE.is_file())

    def test_controller_enforces_monotonic_attempt(self) -> None:
        self.assertIn("const attempt = ++this._seq", self.module)
        self.assertIn("if (attempt !== this._seq) return this._state", self.module)
        self.assertIn("async load()", self.module)

    def test_controller_never_throws_on_fetch_failure(self) -> None:
        start = self.module.index("async load()")
        end = self.module.index("\n  }\n}", start)
        body = self.module[start:end]
        self.assertIn("catch (exc)", body)
        self.assertIn("next = failed(this._state, exc)", body)

    def test_composable_bridges_snapshot_and_guards_disposal(self) -> None:
        self.assertIn("MetadataLoadController", self.composable)
        self.assertIn("const state = ref(controller.snapshot)", self.composable)
        self.assertIn("if (!disposed) state.value = snapshot", self.composable)
        self.assertIn("function dispose()", self.composable)
        # D-A-446：dispose 必须在组件卸载时真正接线，否则 disposed 永远是 false，
        # 晚到快照仍会写入已卸载组件的 ref（死代码 + 文档化保证不成立）。
        # 必须是独立语句而非注释掉的行，故用整行正则匹配。
        self.assertRegex(
            self.composable,
            r"(?m)^\s*onUnmounted\(dispose\)\s*$",
            "useMetadata 必须在 setup 内调用 onUnmounted(dispose)",
        )
        self.assertIn("import { onUnmounted, ref } from 'vue'", self.composable)

    def test_each_page_uses_shared_loader_and_retry_button(self) -> None:
        for name, page in self.pages.items():
            with self.subTest(page=name):
                self.assertIn("useMetadata()", page)
                self.assertIn("metadataErrorView(state.value)", page)
                self.assertIn('@click="load"', page, "错误态必须提供重试入口")
                self.assertIn('type="button"', page)
                self.assertIn("errorView.code", page)
                self.assertIn("errorView.message", page)

    def test_pages_no_longer_fetch_once_in_on_mounted(self) -> None:
        for name, page in self.pages.items():
            with self.subTest(page=name):
                self.assertNotIn("onMounted(async", page)
                self.assertIn("onMounted(load)", page)
                self.assertNotIn("fetchServerMetadata", page, "取数必须收敛到 composable / 控制器")


if __name__ == "__main__":
    unittest.main()
