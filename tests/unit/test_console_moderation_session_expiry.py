"""审核页写操作的管理员令牌过期处理守卫（D-A-399，D-A-398 后续）。

管理员令牌 900 秒过期后，服务端对任何管理面写操作都返回 OCH-2001。
`loadReports()` 已按该码 `setToken('')` 退回登录，但 `resolveReport()` / `banTarget()` /
`unbanTarget()` 的 catch 此前只写 `resolveError`——页面保持「已登录」，三个动作反复失败，
用户只能手动退出；封禁编排第二步遇 2001 时「处置已记录」信息也会丢失。

本判据用 node 真实执行 `web/console/src/api/moderation.js` 的纯函数
`classifyMutationFailure()`，覆盖：普通 2001 退回登录、2001 且前置处置已落库时保留
「处置已记录」、其它前置已达成错误按 retryable 追加后缀、普通错误原样返回；
并以真实 `banWithResolution` 链路（第一步成功、第二步 2001）验证标记不会丢失（D-A-400）。

另含源码守卫：页面必须定义并调用 `applyMutationFailure`，三个写操作 catch 全部走该入口，
退回登录时必须 `setToken('')` 并展示一次性提示，登录卡片必须渲染 `loginNotice`。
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
const { classifyMutationFailure } = mod

const mk = (message, extra = {}) => Object.assign(new Error(message), extra)
const out = []

out.push({
  name: 'plain_2001',
  result: classifyMutationFailure(mk('管理员凭据已过期', { code: 'OCH-2001' })),
})

out.push({
  name: '2001_precondition',
  result: classifyMutationFailure(
    mk('管理员凭据已过期', { code: 'OCH-2001', preconditionSatisfied: true }),
  ),
})

{
  const exc = mk('请求超时（30000 ms）', { code: 'CLIENT-TIMEOUT', retryable: true, preconditionSatisfied: true })
  const outcome = classifyMutationFailure(exc)
  out.push({
    name: 'retryable_precondition',
    result: {
      logout: outcome.logout,
      sameError: outcome.error === exc,
      code: outcome.error?.code ?? null,
      message: outcome.error?.message ?? null,
    },
  })
}

{
  const exc = mk('举报状态不符', { code: 'OCH-4002', retryable: false, preconditionSatisfied: true })
  const outcome = classifyMutationFailure(exc)
  out.push({
    name: 'non_retryable_precondition',
    result: {
      logout: outcome.logout,
      sameError: outcome.error === exc,
      code: outcome.error?.code ?? null,
      message: outcome.error?.message ?? null,
    },
  })
}

{
  const exc = mk('该账号从未被封禁', { code: 'OCH-3001' })
  const outcome = classifyMutationFailure(exc)
  out.push({
    name: 'ordinary_error',
    result: {
      logout: outcome.logout,
      sameError: outcome.error === exc,
      code: outcome.error?.code ?? null,
      message: outcome.error?.message ?? null,
    },
  })
}

{
  // 真实链路（D-A-400）：第一步成功落库、第二步遇 2001，而不是手工塞 preconditionSatisfied。
  const { banWithResolution } = mod
  let captured = null
  const request = async (path) => {
    if (path.includes('/resolution')) return { data: { action: 'ban' } }
    throw mk('管理员凭据已过期', { code: 'OCH-2001' })
  }
  try {
    await banWithResolution({ request, reportId: 'r1', accountId: 'a1', reason: 'serious-violation' })
  } catch (exc) {
    captured = exc
  }
  const outcome = classifyMutationFailure(captured)
  out.push({
    name: 'first_success_second_2001_real_chain',
    result: {
      logout: outcome.logout,
      message: outcome.message,
      preconditionSatisfied: captured?.preconditionSatisfied ?? null,
    },
  })
}

console.log(JSON.stringify(out))
"""


def run_harness() -> dict[str, dict]:
    node = shutil.which("node")
    if node is None:
        raise unittest.SkipTest(
            "node 不在 PATH 中：控制台构建依赖 node，令牌过期分类判据必须真实执行模块"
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


class ConsoleModerationSessionExpiryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.cases = run_harness()

    def result(self, name: str) -> dict:
        self.assertIn(name, self.cases, f"缺少判据场景: {name}")
        value = self.cases[name]
        self.assertIsNotNone(value, self.cases.get(name))
        return value

    def test_plain_2001_logs_out_with_notice(self) -> None:
        result = self.result("plain_2001")
        self.assertTrue(result["logout"], "OCH-2001 必须退回登录态")
        self.assertIn("管理员登录已过期", result["message"])
        self.assertNotIn("处置已记录", result["message"])

    def test_2001_keeps_precondition_notice(self) -> None:
        result = self.result("2001_precondition")
        self.assertTrue(result["logout"], "令牌过期必须退回登录态")
        message = result["message"]
        self.assertIn("管理员凭据已过期", message, "必须保留服务端原始原因")
        self.assertIn("处置已记录", message, "第一步已落库的信息不得因过期丢失")
        self.assertIn("重新登录", message)

    def test_real_chain_first_success_second_2001_keeps_precondition_notice(self) -> None:
        """真实主路径：第一步成功、第二步遇 2001，不得丢失「处置已记录」。"""
        result = self.result("first_success_second_2001_real_chain")
        self.assertTrue(result["logout"], "令牌过期必须退回登录态")
        self.assertIs(True, result["preconditionSatisfied"], "第二步失败必须标记前置已达成")
        self.assertIn("管理员凭据已过期", result["message"], "必须保留服务端原始原因")
        self.assertIn("处置已记录", result["message"])
        self.assertIn("重新登录", result["message"])

    def test_retryable_precondition_keeps_error_with_retry_hint(self) -> None:
        result = self.result("retryable_precondition")
        self.assertFalse(result["logout"], "非 2001 不得误退登录")
        self.assertTrue(result["sameError"], "应返回原错误对象以保留 code / retryable")
        self.assertEqual("CLIENT-TIMEOUT", result["code"])
        self.assertTrue(result["message"].endswith("（处置已记录，请重试封禁执行）"))

    def test_non_retryable_precondition_does_not_promise_retry(self) -> None:
        result = self.result("non_retryable_precondition")
        self.assertFalse(result["logout"])
        self.assertEqual("OCH-4002", result["code"])
        self.assertTrue(result["message"].endswith("（处置已记录；封禁执行未完成）"))
        self.assertNotIn("请重试", result["message"])

    def test_ordinary_error_is_returned_unchanged(self) -> None:
        result = self.result("ordinary_error")
        self.assertFalse(result["logout"])
        self.assertTrue(result["sameError"])
        self.assertEqual("OCH-3001", result["code"])
        self.assertEqual("该账号从未被封禁", result["message"])


class ConsoleModerationSessionExpirySourceGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.page = PAGE.read_text(encoding="utf-8")
        self.module = MODULE.read_text(encoding="utf-8")

    def test_page_defines_shared_mutation_failure_handler(self) -> None:
        self.assertIn("classifyMutationFailure", self.page)
        start = self.page.index("function applyMutationFailure")
        end = self.page.index("\n}", start)
        body = self.page[start:end]
        self.assertIn("classifyMutationFailure(exc)", body)
        self.assertIn("setToken('')", body, "令牌过期必须退回登录态")
        self.assertIn("loginNotice.value = outcome.message", body)

    def test_all_three_mutations_use_shared_handler(self) -> None:
        self.assertEqual(
            3, self.page.count("\n    applyMutationFailure(exc, epoch)"),
            "resolveReport / banTarget / unbanTarget 的 catch 必须全部走统一入口",
        )
        self.assertNotIn("resolveError.value = exc", self.page)

    def test_handler_respects_session_epoch(self) -> None:
        start = self.page.index("function applyMutationFailure")
        end = self.page.index("\n}", start)
        body = self.page[start:end]
        self.assertIn("if (epoch !== sessionEpoch) return", body)

    def test_login_card_renders_notice(self) -> None:
        self.assertIn('v-if="loginNotice"', self.page)
        self.assertIn("{{ loginNotice }}", self.page)

    def test_module_handles_2001_before_precondition(self) -> None:
        start = self.module.index("export function classifyMutationFailure")
        end = self.module.index("\n}", start)
        body = self.module[start:end]
        self.assertLess(
            body.index("OCH-2001"), body.index("preconditionSatisfied"),
            "令牌过期判定必须先于前置处置提示处理",
        )


if __name__ == "__main__":
    unittest.main()
