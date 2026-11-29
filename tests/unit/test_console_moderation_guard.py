"""管理控制台审核页的「会话代次 / 请求代次」回写守卫（D-A-385 回归面）。

`web/console/src/pages/ModerationPage.vue` 的全部数据都来自异步请求，写入的是模块级
`ref`：`reports` / `nextCursor` / `lastResult` / `listError` / `resolveError`。修复前
存在三类与 D-A-361 / D-A-370 / D-A-383 同族的「旧响应污染当前界面」缺陷：

1. `loadReports()` 以 `if (listLoading.value) return` 丢弃并发请求：切换 `statusFilter`
   时若上一请求仍在途，本次加载直接返回，界面继续显示旧过滤条件的数据；旧请求随后
   到达还会覆盖新状态。
2. `logout()` 只清 `reports` 与 `lastResult`，不清 `nextCursor` / `listError` /
   `resolveError`，也不使在途请求失效；旧管理员「封禁成功」提示会显示给下一位登录者。
3. `resolveReport()` / `banTarget()` / `unbanTarget()` 的成功回写没有会话代次校验：
   登出或令牌失效后晚到的响应仍会写入 `lastResult`，并在 `await loadReports()` 里
   用失效令牌再发一次请求。
4. `login()` 的成功回写没有会话代次校验（D-A-386）：登录请求在途时若有 `setToken()`
   改变了会话（登出 / 401 / 另一次登录），晚到的成功响应仍会写回旧令牌并重新打开
   已失效的会话；迟到错误也会污染新会话的 `loginError` / `busy`。

修复采用两级代次：

- `sessionEpoch`：任何一次 `setToken()`（登录成功 / 登出 / 401 清令牌）递增，并使
  `resetSessionState()` 清空五项瞬时状态；
- `reportRequestSeq`：每次 `loadReports()` 递增，响应只有在「请求代次最新 + 会话代次
  未变 + 过滤条件未变」时才允许写入；`finally` 只允许最新请求复位 `listLoading`。

本判据只读源码，零路由 / 字段 / 错误码 / 事件 / 迁移 / 契约改动。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PAGE = REPO_ROOT / "web" / "console" / "src" / "pages" / "ModerationPage.vue"

SIGNATURES: dict[str, re.Pattern[str]] = {
    "setToken": re.compile(r"function\s+setToken\s*\([^)]*\)\s*\{"),
    "resetSessionState": re.compile(r"function\s+resetSessionState\s*\(\s*\)\s*\{"),
    "loadReports": re.compile(r"async\s+function\s+loadReports\s*\([^)]*\)\s*\{"),
    "ownsReportResponse": re.compile(
        r"function\s+ownsReportResponse\s*\([^)]*\)\s*\{"
    ),
    "resolveReport": re.compile(r"async\s+function\s+resolveReport\s*\([^)]*\)\s*\{"),
    "banTarget": re.compile(r"async\s+function\s+banTarget\s*\([^)]*\)\s*\{"),
    "unbanTarget": re.compile(r"async\s+function\s+unbanTarget\s*\([^)]*\)\s*\{"),
    "login": re.compile(r"async\s+function\s+login\s*\(\s*\)\s*\{"),
    "logout": re.compile(r"function\s+logout\s*\(\s*\)\s*\{"),
}

REQUIRED: dict[str, tuple[str, ...]] = {
    "setToken": (
        "sessionEpoch += 1",
        "reportRequestSeq += 1",
        "resetSessionState()",
    ),
    "resetSessionState": (
        "reports.value = []",
        "nextCursor.value = null",
        "lastResult.value = null",
        "listError.value = null",
        "resolveError.value = null",
        "listLoading.value = false",
    ),
    "loadReports": (
        "const requestId = ++reportRequestSeq",
        "const epoch = sessionEpoch",
        "const requestedFilter = statusFilter.value",
    ),
    "ownsReportResponse": (
        "requestId === reportRequestSeq",
        "epoch === sessionEpoch",
        "requestedFilter === statusFilter.value",
    ),
    "login": (
        "const epoch = sessionEpoch",
        "if (epoch !== sessionEpoch) return",
        "if (epoch === sessionEpoch) loginError.value = exc",
        "if (epoch === sessionEpoch) busy.value = false",
    ),
    # D-A-395：封禁两步必须走可重入编排，不得再内联第一步处置。
    # D-A-399：失败分类（含「处置已记录」后缀与令牌过期）收敛到 moderation.js
    # 的 classifyMutationFailure，页面写操作统一走 applyMutationFailure。
    "banTarget": (
        "banWithResolution({",
        "preconditionSatisfied: outcome.preconditionSatisfied",
        "applyMutationFailure(exc, epoch)",
    ),
}

MUTATIONS = ("resolveReport", "banTarget", "unbanTarget")
OWN_CHECK = "if (!ownsReportResponse(requestId, epoch, requestedFilter)) return"
OWN_CHECK_COUNT = 2

# 旧实现的并发丢弃：切换过滤条件时静默返回，必须禁止。
FORBIDDEN = {
    "loadReports": ("if (listLoading.value) return",),
    # 第一步处置只能出现在 banWithResolution 编排里（D-A-395）。
    "banTarget": ("/moderation/reports/${report.report_id}/resolution",),
}


def strip_comments(source: str) -> str:
    """移除 `//` 行注释与 `/* */` 块注释；`//` 在字符串（如 URL）里也会被误删，"""
    without_block = re.sub(r"/\*.*?\*/", "", source, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", without_block)


def normalize(text: str) -> str:
    return re.sub(r"\s+", "", text)


def function_body(source: str, name: str) -> str | None:
    stripped = strip_comments(source)
    pattern = SIGNATURES[name]
    match = pattern.search(stripped)
    if match is None:
        return None
    depth = 1
    start = match.end()
    for index in range(start, len(stripped)):
        char = stripped[index]
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return stripped[start:index]
    return None


def missing_console_guard(source: str) -> list[str]:
    """纯函数：返回「函数名:缺失片段」清单；函数缺失本身也判红。"""
    missing: list[str] = []
    for name, fragments in REQUIRED.items():
        body = function_body(source, name)
        if body is None:
            missing.append(f"{name}:<函数未找到>")
            continue
        normalized_body = normalize(body)
        for fragment in fragments:
            if normalize(fragment) not in normalized_body:
                missing.append(f"{name}:{fragment}")

    load_body = function_body(source, "loadReports")
    if load_body is not None:
        normalized_load = normalize(load_body)
        if normalized_load.count(normalize(OWN_CHECK)) < OWN_CHECK_COUNT:
            missing.append(f"loadReports:{OWN_CHECK} x{OWN_CHECK_COUNT}")
        for fragment in FORBIDDEN["loadReports"]:
            if normalize(fragment) in normalized_load:
                missing.append(f"loadReports:禁止出现 {fragment}")

    ban_body = function_body(source, "banTarget")
    if ban_body is not None:
        normalized_ban = normalize(ban_body)
        for fragment in FORBIDDEN["banTarget"]:
            if normalize(fragment) in normalized_ban:
                missing.append(f"banTarget:禁止出现 {fragment}")

    for name in MUTATIONS:
        body = function_body(source, name)
        if body is None:
            missing.append(f"{name}:<函数未找到>")
            continue
        normalized_body = normalize(body)
        epoch_capture = normalize("const epoch = sessionEpoch")
        epoch_guard = normalize("if (epoch !== sessionEpoch) return")
        if epoch_capture not in normalized_body:
            missing.append(f"{name}:const epoch = sessionEpoch")
        if epoch_guard not in normalized_body:
            missing.append(f"{name}:if (epoch !== sessionEpoch) return")
        else:
            guard_at = normalized_body.find(epoch_guard)
            write_at = normalized_body.find(normalize("lastResult.value = {"))
            if write_at < 0 or write_at < guard_at:
                missing.append(f"{name}:lastResult 回写必须先过会话代次守卫")

    login_body = function_body(source, "login")
    if login_body is not None:
        normalized_login = normalize(login_body)
        guard_at = normalized_login.find(normalize("if (epoch !== sessionEpoch) return"))
        write_at = normalized_login.find(
            normalize("setToken(payload.data.admin_token)")
        )
        if guard_at < 0 or write_at < 0 or write_at < guard_at:
            missing.append("login:令牌回写必须先过会话代次守卫")

    logout_body = function_body(source, "logout")
    if logout_body is None:
        missing.append("logout:<函数未找到>")
    elif normalize("setToken('')") not in normalize(logout_body):
        missing.append("logout:setToken('')")

    return missing


class ConsoleModerationGuardTest(unittest.TestCase):
    def test_live_moderation_page_has_session_and_request_generations(self) -> None:
        source = PAGE.read_text(encoding="utf-8")
        missing = missing_console_guard(source)
        self.assertEqual([], missing, "审核页回写守卫缺失：" + "; ".join(missing))

    def test_guard_is_live_and_non_trivial(self) -> None:
        source = PAGE.read_text(encoding="utf-8")
        for name in SIGNATURES:
            body = function_body(source, name)
            self.assertIsNotNone(body, f"{name} 未找到，判据会恒真")
            assert body is not None
            self.assertGreater(len(body), 10, f"{name} 函数体异常短，疑似解析失败")

    def test_pure_function_negative_self_check(self) -> None:
        legacy = """
        const token = ref('')
        function setToken(value) {
          token.value = value
          if (value) sessionStorage.setItem(TOKEN_KEY, value)
          else sessionStorage.removeItem(TOKEN_KEY)
        }
        async function loadReports(cursor = null) {
          if (listLoading.value) return
          listLoading.value = true
          try {
            const payload = await adminRequest('/moderation/reports')
            reports.value = payload.data.items || []
          } finally {
            listLoading.value = false
          }
        }
        async function resolveReport(report) {
          const payload = await adminRequest('/resolution')
          lastResult.value = { kind: 'resolve' }
        }
        async function banTarget(report) {
          const payload = await adminRequest('/ban')
          lastResult.value = { kind: 'ban' }
        }
        async function unbanTarget(accountId) {
          const payload = await adminRequest('/unban')
          lastResult.value = { kind: 'unban' }
        }
        async function login() {
          const payload = await fetch('/api/admin/v1/sessions')
          setToken(payload.data.admin_token)
        }
        function logout() {
          setToken('')
        }
        """
        missing = missing_console_guard(legacy)
        self.assertIn("setToken:sessionEpoch += 1", missing)
        self.assertIn("setToken:resetSessionState()", missing)
        self.assertIn("loadReports:const requestId = ++reportRequestSeq", missing)
        self.assertIn(
            "loadReports:禁止出现 if (listLoading.value) return", missing
        )
        self.assertIn("resolveReport:if (epoch !== sessionEpoch) return", missing)
        self.assertIn("banTarget:const epoch = sessionEpoch", missing)
        self.assertIn("banTarget:banWithResolution({", missing)
        self.assertIn("unbanTarget:if (epoch !== sessionEpoch) return", missing)
        self.assertIn("login:const epoch = sessionEpoch", missing)
        self.assertIn("login:if (epoch === sessionEpoch) loginError.value = exc", missing)
        self.assertIn("login:令牌回写必须先过会话代次守卫", missing)
        # 旧 logout 已调用 setToken('')，不应点名。
        self.assertFalse([item for item in missing if item.startswith("logout:")])

        unordered = """
        async function resolveReport(report) {
          const epoch = sessionEpoch
          lastResult.value = { kind: 'resolve' }
          if (epoch !== sessionEpoch) return
        }
        """
        self.assertIn(
            "resolveReport:lastResult 回写必须先过会话代次守卫",
            missing_console_guard(unordered),
        )

        late_login = """
        async function login() {
          const epoch = sessionEpoch
          const payload = await fetch('/api/admin/v1/sessions')
          setToken(payload.data.admin_token)
          if (epoch !== sessionEpoch) return
          if (epoch === sessionEpoch) loginError.value = exc
          if (epoch === sessionEpoch) busy.value = false
        }
        """
        self.assertIn(
            "login:令牌回写必须先过会话代次守卫",
            missing_console_guard(late_login),
        )

        absent = "const token = ref('')"
        # 每个函数都必须被点名（banTarget 同时受 REQUIRED 与 MUTATIONS 两处检查，
        # 因此按「函数名集合」断言，而不是按条目计数）。
        self.assertEqual(
            set(SIGNATURES),
            {item.split(":", 1)[0] for item in missing_console_guard(absent)},
        )

        complete = """
        let sessionEpoch = 0
        let reportRequestSeq = 0
        function setToken(value) {
          sessionEpoch += 1
          reportRequestSeq += 1
          token.value = value
          resetSessionState()
        }
        function resetSessionState() {
          reports.value = []
          nextCursor.value = null
          lastResult.value = null
          listError.value = null
          resolveError.value = null
          listLoading.value = false
        }
        function ownsReportResponse(requestId, epoch, requestedFilter) {
          return requestId === reportRequestSeq && epoch === sessionEpoch && requestedFilter === statusFilter.value
        }
        async function loadReports(cursor = null) {
          const requestId = ++reportRequestSeq
          const epoch = sessionEpoch
          const requestedFilter = statusFilter.value
          listLoading.value = true
          try {
            const payload = await adminRequest('/moderation/reports')
            if (!ownsReportResponse(requestId, epoch, requestedFilter)) return
            reports.value = payload.data.items || []
          } catch (exc) {
            if (!ownsReportResponse(requestId, epoch, requestedFilter)) return
            listError.value = exc
          } finally {
            if (requestId === reportRequestSeq) listLoading.value = false
          }
        }
        async function resolveReport(report) {
          const epoch = sessionEpoch
          const payload = await adminRequest('/resolution')
          if (epoch !== sessionEpoch) return
          lastResult.value = { kind: 'resolve' }
        }
        async function banTarget(report) {
          const epoch = sessionEpoch
          const outcome = await banWithResolution({
            request: (path, options) => request(path, options),
            reportId: report.report_id,
            accountId: report.target_account_id,
            reason: 'x',
          })
          if (epoch !== sessionEpoch) return
          lastResult.value = { kind: 'ban', preconditionSatisfied: outcome.preconditionSatisfied }
          applyMutationFailure(exc, epoch)
        }
        async function unbanTarget(accountId) {
          const epoch = sessionEpoch
          const payload = await adminRequest('/unban')
          if (epoch !== sessionEpoch) return
          lastResult.value = { kind: 'unban' }
        }
        async function login() {
          const epoch = sessionEpoch
          try {
            const payload = await fetch('/api/admin/v1/sessions')
            if (epoch !== sessionEpoch) return
            setToken(payload.data.admin_token)
          } catch (exc) {
            if (epoch === sessionEpoch) loginError.value = exc
          } finally {
            if (epoch === sessionEpoch) busy.value = false
          }
        }
        function logout() {
          setToken('')
        }
        """
        self.assertEqual([], missing_console_guard(complete))


if __name__ == "__main__":
    unittest.main()
