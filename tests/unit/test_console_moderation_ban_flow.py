"""审核页封禁编排的可重入行为守卫（D-A-395 回归面）。

审查 SUGGESTION-1：`banTarget()` 先处置举报（POST resolution）再封禁账号（POST ban），
两步独立事务。第一步成功、第二步因超时 / 断网失败后，用户重试时第一步返回 OCH-4002
（举报已 resolved，不可重复处置），旧实现把它当终态，永远到不了封禁，账号凭证与会话
不吊销（AC-13 被架空）。

本判据用 node 真实执行 `web/console/src/api/moderation.js`（纯 ESM，不依赖 Vue），
注入假的 `request` 传输函数，断言可观察行为：

1. 正常路径：两次调用、方法均为 POST、幂等键按业务稳定（同一举报可重试复用）、顺序为
   resolution → ban、返回 `preconditionSatisfied=false`；
2. 第一步 OCH-4002：不抛出，继续执行第二步，返回 `preconditionSatisfied=true`；
3. 第一步非 OCH-4002：原样抛出，第二步不得执行（不得把传输错误当成「已处置」）；
4. 第一步 OCH-4002 + 第二步失败：错误照常抛出且携带 `preconditionSatisfied=true`，
   页面据此提示「处置已记录，请重试封禁执行」；
5. 第一步成功 + 第二步失败：错误同样携带 `preconditionSatisfied=true`（真实主路径，
   D-A-400）；
6. 缺少 reason：调用前拒绝，不发起任何请求。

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

NODE_HARNESS = r"""
import { pathToFileURL } from 'node:url'

const mod = await import(pathToFileURL(process.argv[1]).href)
const { banWithResolution } = mod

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
        preconditionSatisfied: exc?.preconditionSatisfied ?? null,
      },
    })
  }
}

const mkError = (code) => Object.assign(new Error(code), { code })

await run('happy_path', async () => {
  const calls = []
  const request = async (path, options = {}) => {
    calls.push({
      path,
      method: options.method ?? null,
      key: options.idempotentKey ?? null,
      body: options.body ?? null,
      authToken: options.authToken ?? null,
    })
    return path.includes('/resolution')
      ? { data: { action: 'ban' } }
      : { data: { account_id: 'a1', banned_at: '2026-11-29T00:00:00Z' } }
  }
  const outcome = await banWithResolution({
    request, authToken: 'adm-token', reportId: 'r1', accountId: 'a1',
    reason: 'serious-violation', note: 'ban-note',
  })
  return {
    calls,
    preconditionSatisfied: outcome.preconditionSatisfied,
    payload: outcome.payload,
  }
})

await run('reentrant_4002', async () => {
  const calls = []
  const request = async (path) => {
    calls.push(path)
    if (path.includes('/resolution')) throw mkError('OCH-4002')
    return { data: { account_id: 'a1', banned_at: 'now' } }
  }
  const outcome = await banWithResolution({
    request, authToken: 'adm-token', reportId: 'r1', accountId: 'a1',
    reason: 'serious-violation', note: 'ban-note',
  })
  return { calls, preconditionSatisfied: outcome.preconditionSatisfied }
})

await run('non_4002_stops', async () => {
  const calls = []
  const request = async (path) => {
    calls.push(path)
    if (path.includes('/resolution')) throw mkError('OCH-1002')
    return { data: {} }
  }
  try {
    await banWithResolution({ request, reportId: 'r1', accountId: 'a1', reason: 'serious-violation' })
    return { calls, threw: false }
  } catch (exc) {
    return { calls, threw: true, code: exc?.code ?? null }
  }
})

await run('second_failure_marks_precondition', async () => {
  const calls = []
  const request = async (path) => {
    calls.push(path)
    if (path.includes('/resolution')) throw mkError('OCH-4002')
    throw mkError('CLIENT-TIMEOUT')
  }
  try {
    await banWithResolution({ request, reportId: 'r1', accountId: 'a1', reason: 'serious-violation' })
    return { calls, threw: false }
  } catch (exc) {
    return {
      calls,
      threw: true,
      code: exc?.code ?? null,
      preconditionSatisfied: exc?.preconditionSatisfied ?? null,
    }
  }
})

await run('first_success_second_failure_marks_precondition', async () => {
  const calls = []
  const request = async (path) => {
    calls.push(path)
    if (path.includes('/resolution')) return { data: { action: 'ban' } }
    throw mkError('CLIENT-TIMEOUT')
  }
  try {
    await banWithResolution({ request, reportId: 'r1', accountId: 'a1', reason: 'serious-violation' })
    return { calls, threw: false }
  } catch (exc) {
    return {
      calls,
      threw: true,
      code: exc?.code ?? null,
      preconditionSatisfied: exc?.preconditionSatisfied ?? null,
    }
  }
})

await run('missing_reason_rejected', async () => {
  let called = false
  const request = async () => { called = true; return { data: {} } }
  try {
    await banWithResolution({ request, reportId: 'r1', accountId: 'a1', reason: '   ' })
    return { called, threw: false }
  } catch (exc) {
    return { called, threw: true, name: exc?.name ?? null }
  }
})

console.log(JSON.stringify(out))
"""


def run_harness() -> dict[str, dict]:
    node = shutil.which("node")
    if node is None:
        raise unittest.SkipTest(
            "node 不在 PATH 中：控制台构建依赖 node，封禁编排判据必须真实执行模块"
        )
    completed = subprocess.run(
        [node, "--input-type=module", "-e", NODE_HARNESS, str(MODULE)],
        capture_output=True,
        timeout=120,
        check=False,
    )
    stderr = completed.stderr.decode("utf-8", errors="replace")
    if completed.returncode != 0:
        raise AssertionError(
            f"node harness 执行失败（exit={completed.returncode}）:\n{stderr}"
        )
    stdout = completed.stdout.decode("utf-8", errors="replace").strip()
    if not stdout:
        raise AssertionError(f"node harness 无输出:\n{stderr}")
    cases = json.loads(stdout)
    return {case["name"]: case for case in cases}


class ConsoleModerationBanFlowTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.cases = run_harness()

    def case(self, name: str) -> dict:
        self.assertIn(name, self.cases, f"缺少判据场景: {name}")
        return self.cases[name]

    def test_happy_path_executes_two_stable_ordered_posts(self) -> None:
        result = self.case("happy_path").get("result")
        self.assertIsNotNone(result, self.case("happy_path"))
        calls = result["calls"]
        self.assertEqual(2, len(calls))
        self.assertTrue(calls[0]["path"].endswith("/moderation/reports/r1/resolution"))
        self.assertTrue(calls[1]["path"].endswith("/moderation/accounts/a1/ban"))
        self.assertEqual(["POST", "POST"], [c["method"] for c in calls])
        self.assertEqual(
            ["console-ban-r1-resolution", "console-ban-r1-ban"],
            [c["key"] for c in calls],
            "幂等键必须按业务稳定，重试同一举报复用同键",
        )
        self.assertEqual(
            {"decision": "resolved", "action": "ban", "reason": "ban-note"},
            calls[0]["body"],
        )
        self.assertEqual({"report_id": "r1", "reason": "serious-violation"}, calls[1]["body"])
        self.assertEqual(["adm-token", "adm-token"], [c["authToken"] for c in calls])
        self.assertFalse(result["preconditionSatisfied"])
        self.assertEqual("a1", result["payload"]["data"]["account_id"])

    def test_och_4002_is_treated_as_satisfied_and_ban_still_runs(self) -> None:
        result = self.case("reentrant_4002").get("result")
        self.assertIsNotNone(result, self.case("reentrant_4002"))
        self.assertTrue(result["preconditionSatisfied"])
        self.assertEqual(2, len(result["calls"]), "第一步已处置也必须继续封禁")
        self.assertTrue(result["calls"][1].endswith("/moderation/accounts/a1/ban"))

    def test_other_errors_stop_before_ban(self) -> None:
        result = self.case("non_4002_stops").get("result")
        self.assertIsNotNone(result, self.case("non_4002_stops"))
        self.assertTrue(result["threw"])
        self.assertEqual("OCH-1002", result["code"])
        self.assertEqual(1, len(result["calls"]), "非 OCH-4002 不得继续封禁")

    def test_ban_failure_after_precondition_marks_error_for_hint(self) -> None:
        result = self.case("second_failure_marks_precondition").get("result")
        self.assertIsNotNone(result, self.case("second_failure_marks_precondition"))
        self.assertTrue(result["threw"])
        self.assertEqual("CLIENT-TIMEOUT", result["code"])
        self.assertIs(
            True,
            result["preconditionSatisfied"],
            "第二步失败必须标记前置已达成，页面才能提示「处置已记录，请重试封禁执行」",
        )
        self.assertEqual(2, len(result["calls"]))

    def test_first_success_second_failure_also_marks_precondition(self) -> None:
        """真实主路径：第一步成功落库、第二步失败，同样必须标记前置已达成。"""
        result = self.case("first_success_second_failure_marks_precondition").get("result")
        self.assertIsNotNone(result, self.case("first_success_second_failure_marks_precondition"))
        self.assertTrue(result["threw"])
        self.assertEqual("CLIENT-TIMEOUT", result["code"])
        self.assertIs(
            True,
            result["preconditionSatisfied"],
            "第一步成功、第二步失败时也必须标记，否则用户看不到「处置已记录」",
        )
        self.assertEqual(2, len(result["calls"]))
        self.assertTrue(result["calls"][0].endswith("/moderation/reports/r1/resolution"))
        self.assertTrue(result["calls"][1].endswith("/moderation/accounts/a1/ban"))

    def test_missing_reason_is_rejected_before_any_request(self) -> None:
        result = self.case("missing_reason_rejected").get("result")
        self.assertIsNotNone(result, self.case("missing_reason_rejected"))
        self.assertTrue(result["threw"])
        self.assertEqual("TypeError", result["name"])
        self.assertFalse(result["called"], "参数非法时不得发起任何请求")


if __name__ == "__main__":
    unittest.main()
