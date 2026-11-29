"""审核页解封的可重入与刷新行为守卫（D-A-398，D-A-395 / D-A-397 同族）。

`unbanTarget()` 旧实现直接发一次 DELETE，且成功后不刷新队列；「解封」按钮对任意
`target_account_id` 行常显（举报视图不含封禁状态字段）。服务端 `ModerationService.liftBan`
对已解封账号返回 OCH-4002。于是：解封成功后界面不更新、按钮仍在，重复点击得到硬失败；
响应丢失后按传输层提示重试同样命中 OCH-4002，用户看到的是失败而非「已处于目标状态」。

本判据用 node 真实执行 `web/console/src/api/moderation.js`，注入假的 `request`，断言：

1. 正常路径：单次 DELETE、完整管理面路径、理由随体发送、幂等键按业务稳定、
   返回 `alreadyLifted=false` 且透传 payload；
2. OCH-4002：识别为「账号当前不在封禁中」，返回 `alreadyLifted=true`、payload 为空、不抛出；
3. OCH-3001（从未封禁）与传输层错误：原样抛出，不得误判为已解封；
4. 参数非法（缺 accountId / 理由空白 / 缺传输函数）：调用前拒绝，零请求；
5. 显式幂等键优先于派生键。

另含源码守卫：页面必须走编排函数、调用后必须刷新队列、页面不得再内联 DELETE 解封请求、
模块必须使用按账号稳定的幂等键、模板必须处理 `alreadyLifted`。
零路由 / 字段 / 错误码 / 事件 / 迁移 / 契约改动。
"""

from __future__ import annotations

import json
import shutil
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MODULE = REPO_ROOT / "web" / "console" / "src" / "api" / "moderation.js"
PAGE = REPO_ROOT / "web" / "console" / "src" / "pages" / "ModerationPage.vue"

NODE_HARNESS = r"""
import { pathToFileURL } from 'node:url'

const mod = await import(pathToFileURL(process.argv[1]).href)
const { liftBanOrAlreadyLifted } = mod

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
      },
    })
  }
}

const mkError = (code) => Object.assign(new Error(code), { code })

await run('happy', async () => {
  const calls = []
  const request = async (path, options = {}) => {
    calls.push({
      path,
      method: options.method ?? null,
      key: options.idempotentKey ?? null,
      body: options.body ?? null,
      authToken: options.authToken ?? null,
    })
    return { data: { account_id: 'a1', lifted_at: '2026-11-29T10:00:00Z' } }
  }
  const outcome = await liftBanOrAlreadyLifted({
    request, authToken: 'console-test-token', accountId: 'a1', reason: 'appeal passed',
  })
  return { calls, alreadyLifted: outcome.alreadyLifted, payload: outcome.payload }
})

await run('explicit_key', async () => {
  let key = null
  const request = async (_path, options = {}) => { key = options.idempotentKey ?? null; return { data: {} } }
  await liftBanOrAlreadyLifted({
    request, accountId: 'a2', reason: 'x', idempotentKey: 'console-unban-a2-custom',
  })
  return { key }
})

await run('already_lifted_4002', async () => {
  let called = 0
  const request = async () => { called += 1; throw mkError('OCH-4002') }
  const outcome = await liftBanOrAlreadyLifted({ request, accountId: 'a3', reason: 'x' })
  return { called, alreadyLifted: outcome.alreadyLifted, payload: outcome.payload }
})

async function notSwallowed(name, code) {
  let called = 0
  const request = async () => { called += 1; throw mkError(code) }
  try {
    await liftBanOrAlreadyLifted({ request, accountId: 'a4', reason: 'x' })
    return { name, called, threw: false }
  } catch (exc) {
    return { name, called, threw: true, code: exc?.code ?? null }
  }
}

out.push({ name: 'not_swallowed', result: [
  await notSwallowed('never_banned_3001', 'OCH-3001'),
  await notSwallowed('transport_timeout', 'CLIENT-TIMEOUT'),
] })

async function rejected(name, call) {
  let called = 0
  const request = async () => { called += 1; return { data: {} } }
  try {
    await call(request)
    return { name, called, threw: false }
  } catch (exc) {
    return { name, called, threw: true, errorName: exc?.name ?? null }
  }
}

out.push({ name: 'invalid_cases', result: [
  await rejected('missing_account', (request) =>
    liftBanOrAlreadyLifted({ request, reason: 'x' })),
  await rejected('blank_reason', (request) =>
    liftBanOrAlreadyLifted({ request, accountId: 'a5', reason: '   ' })),
  await rejected('missing_request', () =>
    liftBanOrAlreadyLifted({ accountId: 'a6', reason: 'x' })),
] })

console.log(JSON.stringify(out))
"""


def run_harness() -> dict[str, dict]:
    node = shutil.which("node")
    if node is None:
        raise unittest.SkipTest(
            "node 不在 PATH 中：控制台构建依赖 node，解封编排判据必须真实执行模块"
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
    return {case["name"]: case for case in json.loads(stdout)}


class ConsoleModerationUnbanFlowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.cases = run_harness()

    def case(self, name: str) -> dict:
        self.assertIn(name, self.cases, f"缺少判据场景: {name}")
        return self.cases[name]

    def test_happy_path_single_stable_delete(self) -> None:
        result = self.case("happy").get("result")
        self.assertIsNotNone(result, self.case("happy"))
        calls = result["calls"]
        self.assertEqual(1, len(calls), "解封只能发一次请求")
        self.assertEqual(
            "/api/admin/v1/moderation/accounts/a1/ban", calls[0]["path"]
        )
        self.assertEqual("DELETE", calls[0]["method"])
        self.assertEqual("console-unban-a1", calls[0]["key"])
        self.assertEqual({"reason": "appeal passed"}, calls[0]["body"])
        self.assertEqual("console-test-token", calls[0]["authToken"])
        self.assertFalse(result["alreadyLifted"])
        self.assertEqual("a1", result["payload"]["data"]["account_id"])
        self.assertEqual("2026-11-29T10:00:00Z", result["payload"]["data"]["lifted_at"])

    def test_explicit_idempotency_key_wins(self) -> None:
        result = self.case("explicit_key").get("result")
        self.assertIsNotNone(result, self.case("explicit_key"))
        self.assertEqual("console-unban-a2-custom", result["key"])

    def test_och_4002_becomes_already_lifted(self) -> None:
        result = self.case("already_lifted_4002").get("result")
        self.assertIsNotNone(result, self.case("already_lifted_4002"))
        self.assertEqual(1, result["called"])
        self.assertTrue(result["alreadyLifted"], "OCH-4002 必须识别为「当前不在封禁中」")
        self.assertIsNone(result["payload"])

    def test_other_errors_are_not_swallowed(self) -> None:
        cases = self.case("not_swallowed").get("result")
        self.assertIsNotNone(cases, self.case("not_swallowed"))
        by_name = {entry["name"]: entry for entry in cases}
        self.assertEqual(2, len(by_name))
        for name, code in (
            ("never_banned_3001", "OCH-3001"),
            ("transport_timeout", "CLIENT-TIMEOUT"),
        ):
            entry = by_name[name]
            self.assertTrue(entry["threw"], f"{name} 不得被当成已解封")
            self.assertEqual(code, entry["code"])
            self.assertEqual(1, entry["called"])

    def test_invalid_arguments_rejected_before_any_request(self) -> None:
        cases = self.case("invalid_cases").get("result")
        self.assertIsNotNone(cases, self.case("invalid_cases"))
        self.assertEqual(3, len(cases))
        for entry in cases:
            self.assertTrue(entry["threw"], f"{entry['name']} 必须拒绝")
            self.assertEqual("TypeError", entry["errorName"], entry["name"])
            self.assertEqual(0, entry["called"], f"{entry['name']} 不得发起请求")


class ConsoleModerationUnbanSourceGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.page = PAGE.read_text(encoding="utf-8")
        self.module = MODULE.read_text(encoding="utf-8")

    def test_page_uses_orchestrator(self) -> None:
        self.assertIn("liftBanOrAlreadyLifted", self.page)
        self.assertIn(
            "liftBanOrAlreadyLifted({", self.page, "unbanTarget 必须走可重入编排"
        )

    def test_page_no_longer_inlines_delete_ban_request(self) -> None:
        self.assertNotIn(
            "/moderation/accounts/${accountId}/ban", self.page,
            "页面不得再内联 DELETE 解封请求（改由 moderation.js 统一承载）",
        )
        self.assertNotIn("method: 'DELETE'", self.page)

    def test_unban_refreshes_queue_after_outcome(self) -> None:
        start = self.page.index("async function unbanTarget")
        end = self.page.index("onMounted(", start)
        body = self.page[start:end]
        self.assertIn("await loadReports()", body, "解封成功 / 中性结果后必须刷新队列")
        self.assertIn("alreadyLifted", body)

    def test_module_uses_account_stable_key(self) -> None:
        self.assertIn("`console-unban-${accountId}`", self.module)
        self.assertIn("isAlreadyResolvedError(exc)", self.module)

    def test_template_renders_already_lifted(self) -> None:
        self.assertIn("lastResult.alreadyLifted", self.page)
        self.assertIn("当前不在封禁中", self.page)


if __name__ == "__main__":
    unittest.main()
