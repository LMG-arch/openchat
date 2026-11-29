"""审核页单步处置的可重入行为守卫（D-A-397 回归面，与 D-A-395 封禁编排同族）。

`resolveReport()` 只有一次 POST resolution。若服务端已处置成功但响应在传输层丢失
（超时 / 断网 / 502），用户重试时服务端对非 open 举报返回 OCH-4002「不可重复处置」。
旧实现把它当硬失败：不刷新队列、不提示已处置，陈旧 open 行上的按钮反复点击永远失败。

本判据用 node 真实执行 `web/console/src/api/moderation.js`，注入假的 `request`，断言：

1. resolved 正常路径：单次 POST、完整管理面路径、动作随体发送、幂等键按业务稳定、
   返回 `alreadyHandled=false` 且透传 payload；
2. dismissed 正常路径：请求体不得出现 `action` 键（契约面封闭），幂等键不含动作段；
3. OCH-4002：识别为「此前已被处置」，返回 `alreadyHandled=true`、payload 为空、不抛出；
4. 非 OCH-4002：原样抛出，不得误判为已处置（传输失败 ≠ 已处置）；
5. 参数非法（resolved 缺 action / dismissed 带 action / 理由空白）：调用前拒绝，零请求。

另含源码守卫：页面必须走编排函数、模板必须处理 `alreadyHandled`、页面不得再内联
resolution 请求。零路由 / 字段 / 错误码 / 事件 / 迁移 / 契约改动。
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
const { resolveReportOrAlreadyHandled } = mod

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
const TOKEN = 'console-test-token'

await run('resolved_happy', async () => {
  const calls = []
  const request = async (path, options = {}) => {
    calls.push({
      path,
      method: options.method ?? null,
      key: options.idempotentKey ?? null,
      body: options.body ?? null,
      authToken: options.authToken ?? null,
    })
    return { data: { action: 'ban' } }
  }
  const outcome = await resolveReportOrAlreadyHandled({
    request, authToken: TOKEN, reportId: 'r1', decision: 'resolved', action: 'ban', reason: 'abuse',
  })
  return { calls, alreadyHandled: outcome.alreadyHandled, payload: outcome.payload }
})

await run('dismissed_happy', async () => {
  const calls = []
  const request = async (path, options = {}) => {
    calls.push({ key: options.idempotentKey ?? null, body: options.body ?? null })
    return { data: { action: null } }
  }
  const outcome = await resolveReportOrAlreadyHandled({
    request, reportId: 'r9', decision: 'dismissed', reason: 'not-violation',
  })
  return { calls, alreadyHandled: outcome.alreadyHandled }
})

await run('already_handled_4002', async () => {
  let called = 0
  const request = async () => { called += 1; throw mkError('OCH-4002') }
  const outcome = await resolveReportOrAlreadyHandled({
    request, reportId: 'r2', decision: 'resolved', action: 'warn', reason: 'x',
  })
  return { called, alreadyHandled: outcome.alreadyHandled, payload: outcome.payload }
})

await run('other_error_not_swallowed', async () => {
  let called = 0
  const request = async () => { called += 1; throw mkError('CLIENT-TIMEOUT') }
  try {
    await resolveReportOrAlreadyHandled({
      request, reportId: 'r3', decision: 'resolved', action: 'warn', reason: 'x',
    })
    return { called, threw: false }
  } catch (exc) {
    return { called, threw: true, code: exc?.code ?? null }
  }
})

async function rejected(name, options) {
  let called = 0
  const request = async () => { called += 1; return { data: {} } }
  try {
    await resolveReportOrAlreadyHandled({ request, reportId: 'r4', reason: 'x', ...options })
    return { name, called, threw: false }
  } catch (exc) {
    return { name, called, threw: true, name_: exc?.name ?? null }
  }
}

out.push({ name: 'invalid_cases', result: [
  await rejected('resolved_without_action', { decision: 'resolved' }),
  await rejected('dismissed_with_action', { decision: 'dismissed', action: 'ban' }),
  await rejected('blank_reason', { decision: 'resolved', action: 'warn', reason: '   ' }),
] })

console.log(JSON.stringify(out))
"""


def run_harness() -> dict[str, dict]:
    node = shutil.which("node")
    if node is None:
        raise unittest.SkipTest(
            "node 不在 PATH 中：控制台构建依赖 node，处置编排判据必须真实执行模块"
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


class ConsoleModerationResolveFlowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.cases = run_harness()

    def case(self, name: str) -> dict:
        self.assertIn(name, self.cases, f"缺少判据场景: {name}")
        return self.cases[name]

    def test_resolved_executes_single_stable_post(self) -> None:
        result = self.case("resolved_happy").get("result")
        self.assertIsNotNone(result, self.case("resolved_happy"))
        calls = result["calls"]
        self.assertEqual(1, len(calls), "单步处置只能发一次请求")
        self.assertEqual(
            "/api/admin/v1/moderation/reports/r1/resolution", calls[0]["path"]
        )
        self.assertEqual("POST", calls[0]["method"])
        self.assertEqual("console-resolve-r1-resolved-ban", calls[0]["key"])
        self.assertEqual(
            {"decision": "resolved", "action": "ban", "reason": "abuse"}, calls[0]["body"]
        )
        self.assertEqual("console-test-token", calls[0]["authToken"])
        self.assertFalse(result["alreadyHandled"])
        self.assertEqual("ban", result["payload"]["data"]["action"])

    def test_dismissed_omits_action_field(self) -> None:
        result = self.case("dismissed_happy").get("result")
        self.assertIsNotNone(result, self.case("dismissed_happy"))
        call = result["calls"][0]
        self.assertEqual("console-resolve-r9-dismissed", call["key"])
        self.assertEqual({"decision": "dismissed", "reason": "not-violation"}, call["body"])
        self.assertNotIn(
            "action", call["body"], "decision=dismissed 不得携带 action（契约面封闭）"
        )
        self.assertFalse(result["alreadyHandled"])

    def test_och_4002_becomes_already_handled(self) -> None:
        result = self.case("already_handled_4002").get("result")
        self.assertIsNotNone(result, self.case("already_handled_4002"))
        self.assertEqual(1, result["called"])
        self.assertTrue(result["alreadyHandled"], "OCH-4002 必须识别为「此前已被处置」")
        self.assertIsNone(result["payload"])

    def test_transport_errors_are_not_swallowed(self) -> None:
        result = self.case("other_error_not_swallowed").get("result")
        self.assertIsNotNone(result, self.case("other_error_not_swallowed"))
        self.assertTrue(result["threw"], "传输失败不得被当成已处置")
        self.assertEqual("CLIENT-TIMEOUT", result["code"])

    def test_invalid_arguments_rejected_before_any_request(self) -> None:
        cases = self.case("invalid_cases").get("result")
        self.assertIsNotNone(cases, self.case("invalid_cases"))
        self.assertEqual(3, len(cases))
        for entry in cases:
            self.assertTrue(entry["threw"], f"{entry['name']} 必须拒绝")
            self.assertEqual("TypeError", entry["name_"], entry["name"])
            self.assertEqual(0, entry["called"], f"{entry['name']} 不得发起请求")


class ConsoleModerationResolveSourceGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.page = PAGE.read_text(encoding="utf-8")

    def test_page_uses_orchestrator(self) -> None:
        self.assertIn("resolveReportOrAlreadyHandled", self.page)
        self.assertIn(
            "resolveReportOrAlreadyHandled({", self.page, "resolveReport 必须走可重入编排"
        )

    def test_page_no_longer_inlines_resolution_request(self) -> None:
        self.assertNotIn(
            "/moderation/reports/${report.report_id}/resolution",
            self.page,
            "页面不得再内联处置请求（改由 moderation.js 统一承载）",
        )

    def test_template_renders_already_handled(self) -> None:
        self.assertIn("lastResult.alreadyHandled", self.page)
        self.assertIn("此前已被处置", self.page)


if __name__ == "__main__":
    unittest.main()
