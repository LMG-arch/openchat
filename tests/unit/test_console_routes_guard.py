"""Web 控制台请求路径 ↔ 路由白名单封闭守卫（D-A-235）。

CK-03 守「allowlist ↔ OpenAPI」、CK-10 守「接口 ↔ CLI」、D-A-224 守「配置字典 → 实现」，
但 **前端控制台发出的请求路径没有任何判据**：白名单硬门禁要求「未登记接口一律不实现」，
前端随手写一个未登记路径既不会红也不会被提醒——用户点进去才 404。本守卫补这个方向。

判据（双向）：
1. `web/console/src` 里出现的每个接口路径，必须命中 `contracts/routes.allowlist.yaml` 的登记行；
2. 扫描面必须非平凡（路径条数下界 + 必含 metadata 与 admin 登录），防止正则写坏后退化成恒真；
3. 虚构路径必须被判定为未登记（守卫自身判定逻辑的自证）。

路径归一：`{param}` 与模板里的 `${expr}` 都归一为 `{}`（同一条登记行在代码里写的是变量名）；
查询串（`?…`）与裸尾缀模板（`${suffix}` 拼查询参数）不算路径。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
CONSOLE_SRC = REPO_ROOT / "web" / "console" / "src"
SOURCE_SUFFIXES = {".js", ".vue"}

# 前端可用的路径前缀（附录 C 的 7 类，不含 `/ws/`：控制台不建长连接）
API_BASE = re.compile(r"/api/(server|app|agent|group|relay|admin)/v1")
# 绝对路径字面量：'…' / "…" / `…`
ABSOLUTE = re.compile(r"""["'`](/api/[^"'`\s]*)""")
# 相对路径参数：adminRequest('/moderation/...') / adminRequest(`/moderation/...`)
ADMIN_CALL = re.compile(r"""adminRequest\(\s*[`'"](/[^`'"]*)""")
TEMPLATE_EXPR = re.compile(r"\$\{[^}]*\}")
# 只有前缀、没有具体资源的字符串是 base 声明（`fetch(`/api/admin/v1${path}`)`），不是一次调用
BASE_ONLY = re.compile(r"/api/(server|app|agent|group|relay|admin)/v1(/\{\})?")

# 请求调用点：浏览器 `fetch(`、控制台本地辅助器 `adminRequest(`（D-A-238），
# 以及 D-A-394 起统一收敛的加固传输层 `request(`（`api/client.js`）。
CALL_SITE = re.compile(r"\b(fetch|adminRequest|request)\s*\(")
# `request()` 用 `idempotentKey:` 选项表达幂等键（实际头由 client.js 写入）
IDEMPOTENT_OPTION = re.compile(r"\bidempotentKey\s*:")
# 调用点选项里的方法字面量：`{ method: 'POST', … }`
METHOD_LITERAL = re.compile(r"""method\s*:\s*['"`](\w+)['"`]""")
# 调用点的第一个实参（字符串 / 模板字面量；变量实参不算调用点）
FIRST_ARG = re.compile(r"""^\s*[`'"]([^`'"\\]*)""")

# `fetch` 的缺省方法是 GET（浏览器语义），`adminRequest` 的缺省方法同样是 GET
DEFAULT_METHOD = "GET"
ADMIN_BASE = "/api/admin/v1"
# 写请求的幂等键（手册 2.7）：调用点直接写头，或经 `adminRequest` 的 `idempotent: true` 开关
IDEMPOTENCY_HEADER = "X-Openchat-Idempotency-Key"
IDEMPOTENT_FLAG = re.compile(r"\bidempotent\s*:\s*true\b")


def normalize(path: str) -> str:
    """把登记行与代码里的路径归一成同一形态：参数一律 `{}`，去掉查询串与尾斜杠。

    模板表达式要看前一个字符：`/…/${accountId}` 是路径参数（归一为 `{}`），
    而 `/…/reports${suffix}` 是拼在路径末尾的查询串（在 `$` 处截断）。
    """
    text = ""
    index = 0
    for match in TEMPLATE_EXPR.finditer(path):
        chunk = path[index:match.start()]
        text += chunk
        if chunk.endswith("/"):
            text += "{}"
        else:
            break
        index = match.end()
    else:
        text += path[index:]
    text = re.sub(r"\{[^}]*\}", "{}", text)
    text = re.sub(r"\{[^}]*\}", "{}", text)
    for marker in ("?", "#"):
        head, sep, _ = text.partition(marker)
        if sep:
            text = head
    text = re.sub(r"/+", "/", text)
    return text.rstrip("/") or "/"


def registered_paths() -> set[str]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {normalize(route["path"]) for route in data["routes"]}


def registered_pairs() -> set[tuple[str, str]]:
    """登记面：(方法, 归一路径) 二元组（D-A-238 新增维度）。"""
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {
        (str(route["method"]).upper(), normalize(route["path"]))
        for route in data["routes"]
    }


def _call_arguments(text: str, open_index: int) -> str:
    """按括号配对切出调用实参，避免跨调用点读到相邻请求的 `method:`。"""
    depth = 0
    index = open_index
    while index < len(text):
        char = text[index]
        if char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
            if depth == 0:
                return text[open_index : index + 1]
        index += 1
    return text[open_index:]


def console_paths() -> dict[str, set[str]]:
    """控制台里出现的完整接口路径 → 出处文件集合。"""
    found: dict[str, set[str]] = {}
    for path in sorted(CONSOLE_SRC.rglob("*")):
        if not path.is_file() or path.suffix not in SOURCE_SUFFIXES:
            continue
        text = path.read_text(encoding="utf-8")
        where = str(path.relative_to(REPO_ROOT))
        candidates: list[str] = []
        candidates.extend(m.group(1) for m in ABSOLUTE.finditer(text))
        bases = {"/api/" + m.group(1) + "/v1" for m in API_BASE.finditer(text)}
        if "adminRequest(" in text:
            bases.add("/api/admin/v1")
        for match in ADMIN_CALL.finditer(text):
            relative = match.group(1)
            base = "/api/admin/v1"
            candidates.append(base + relative)
        for raw in candidates:
            value = raw.strip()
            if not value.startswith("/api/"):
                continue
            normalized = normalize(value)
            if BASE_ONLY.fullmatch(normalized):
                continue
            found.setdefault(normalized, set()).add(where)
    return found


def console_calls() -> dict[tuple[str, str], set[str]]:
    """控制台的 (方法, 归一路径) 调用点 → 出处文件集合（D-A-238 新增维度）。

    只认第一实参是字符串 / 模板字面量的调用点：`fetch(path, …)` 这类转发辅助函数里的变量实参
    不是一次具体调用，按方法猜测会造假阳性；它们的字面量路径仍由 `console_paths` 覆盖。
    """
    found: dict[tuple[str, str], set[str]] = {}
    for path in sorted(CONSOLE_SRC.rglob("*")):
        if not path.is_file() or path.suffix not in SOURCE_SUFFIXES:
            continue
        text = path.read_text(encoding="utf-8")
        where = str(path.relative_to(REPO_ROOT))
        for site in CALL_SITE.finditer(text):
            arguments = _call_arguments(text, site.end() - 1)
            match = FIRST_ARG.match(arguments[1:])
            if match is None:
                continue
            raw = match.group(1)
            if not raw.startswith("/"):
                continue
            if raw.startswith("/api/"):
                full = raw
            elif site.group(1) == "adminRequest":
                full = ADMIN_BASE + raw
            else:
                continue
            normalized = normalize(full)
            if BASE_ONLY.fullmatch(normalized):
                continue
            method_match = METHOD_LITERAL.search(arguments)
            method = method_match.group(1).upper() if method_match else DEFAULT_METHOD
            found.setdefault((method, normalized), set()).add(where)
    return found


def missing_idempotency(arguments: str, helper: str) -> bool:
    """写请求是否漏了幂等键（手册 2.7：写请求必带 `X-Openchat-Idempotency-Key`）。

    `adminRequest` 把幂等键收在辅助器内部，调用点以 `idempotent: true` 开关表达；
    `request` 以 `idempotentKey:` 选项表达（实际头由 `client.js` 写入）；
    `fetch` 直接调用时必须在调用点写头。任一形态满足即视为已带。
    """
    if IDEMPOTENCY_HEADER in arguments:
        return False
    if helper == "adminRequest" and IDEMPOTENT_FLAG.search(arguments):
        return False
    if helper == "request" and IDEMPOTENT_OPTION.search(arguments):
        return False
    return True


def required_idempotent_pairs() -> set[tuple[str, str]]:
    """登记面声明为 `idempotent: true` 的 (方法, 归一路径)。"""
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {
        (str(route["method"]).upper(), normalize(route["path"]))
        for route in data["routes"]
        if route.get("idempotent") is True
    }


def console_idempotency_gaps() -> dict[tuple[str, str], set[str]]:
    """登记为 `idempotent: true`、但控制台调用点未带幂等键的调用。"""
    required = required_idempotent_pairs()
    gaps: dict[tuple[str, str], set[str]] = {}
    for path in sorted(CONSOLE_SRC.rglob("*")):
        if not path.is_file() or path.suffix not in SOURCE_SUFFIXES:
            continue
        text = path.read_text(encoding="utf-8")
        where = str(path.relative_to(REPO_ROOT))
        for site in CALL_SITE.finditer(text):
            arguments = _call_arguments(text, site.end() - 1)
            match = FIRST_ARG.match(arguments[1:])
            if match is None:
                continue
            raw = match.group(1)
            if not raw.startswith("/"):
                continue
            if raw.startswith("/api/"):
                full = raw
            elif site.group(1) == "adminRequest":
                full = ADMIN_BASE + raw
            else:
                continue
            normalized = normalize(full)
            if BASE_ONLY.fullmatch(normalized):
                continue
            method_match = METHOD_LITERAL.search(arguments)
            method = method_match.group(1).upper() if method_match else DEFAULT_METHOD
            if (method, normalized) not in required:
                continue
            if missing_idempotency(arguments, site.group(1)):
                gaps.setdefault((method, normalized), set()).add(where)
    return gaps


class ConsoleRoutesGuardTest(unittest.TestCase):
    def test_every_console_path_is_registered(self):
        registered = registered_paths()
        self.assertGreaterEqual(len(registered), 100, "路由白名单规模异常偏小，守卫口径可疑")
        used = console_paths()
        unknown = {path: sorted(where) for path, where in used.items() if path not in registered}
        self.assertEqual(
            unknown,
            {},
            "控制台调用了未登记接口（白名单硬门禁：未登记一律不实现）："
            + "; ".join(f"{path} @ {', '.join(where[:3])}" for path, where in sorted(unknown.items())),
        )

    def test_scan_is_not_trivial(self):
        used = console_paths()
        self.assertGreaterEqual(len(used), 3, "控制台扫描面过窄，正则可能写坏")
        for expected in (
            "/api/server/v1/metadata",
            "/api/admin/v1/sessions",
            "/api/admin/v1/moderation/reports/{}/resolution",
        ):
            self.assertIn(expected, used, f"扫描面漏掉了真实存在的 {expected}")

    def test_fabricated_path_is_reported_unregistered(self):
        """负向自证：虚构路径必须被判定为未登记，否则判据恒真。"""
        registered = registered_paths()
        self.assertNotIn(normalize("/api/admin/v1/fabricated-probe"), registered)

    def test_every_console_call_pair_is_registered(self):
        """方法维度：路径登记了但方法没登记，运行期是 405，前端同样无提示。"""
        registered = registered_pairs()
        self.assertGreaterEqual(len(registered), 100, "路由白名单规模异常偏小，守卫口径可疑")
        used = console_calls()
        unknown = {pair: sorted(where) for pair, where in used.items() if pair not in registered}
        self.assertEqual(
            unknown,
            {},
            "控制台以未登记的方法调用接口（路径未登记或方法未登记，运行期均为 404 / 405）："
            + "; ".join(
                f"{method} {path} @ {', '.join(where[:3])}"
                for (method, path), where in sorted(unknown.items())
            ),
        )

    def test_method_scan_is_not_trivial(self):
        used = console_calls()
        self.assertGreaterEqual(len(used), 5, "控制台方法维度扫描面过窄，正则可能写坏")
        for expected in (
            ("POST", "/api/admin/v1/sessions"),
            ("GET", "/api/admin/v1/moderation/reports"),
            ("POST", "/api/admin/v1/moderation/reports/{}/resolution"),
            ("POST", "/api/admin/v1/moderation/accounts/{}/ban"),
            ("DELETE", "/api/admin/v1/moderation/accounts/{}/ban"),
        ):
            self.assertIn(
                expected,
                used,
                f"方法维度扫描面漏掉了真实存在的 {expected[0]} {expected[1]}",
            )

    def test_write_calls_carry_idempotency_key(self):
        """手册 2.7：写请求必带幂等键；登记为 `idempotent: true` 的接口更不能例外。"""
        gaps = console_idempotency_gaps()
        self.assertEqual(
            gaps,
            {},
            "控制台对幂等写接口未带幂等键（重复点击会产生重复业务结果）："
            + "; ".join(
                f"{method} {path} @ {', '.join(sorted(where)[:3])}"
                for (method, path), where in sorted(gaps.items())
            ),
        )

    def test_idempotency_scan_is_not_trivial(self):
        overlap = required_idempotent_pairs() & set(console_calls())
        self.assertGreaterEqual(len(overlap), 3, "控制台幂等写调用过少，判据可能恒真")
        self.assertIn(
            ("POST", normalize("/api/admin/v1/moderation/reports/{report_id}/resolution")),
            overlap,
        )

    def test_missing_idempotency_detection_is_not_trivial(self):
        """负向自证：漏带幂等键的两种写法必须被判出，带上的两种写法必须放行。"""
        self.assertTrue(
            missing_idempotency("('/api/admin/v1/moderation/reports', { method: 'POST' })", "fetch")
        )
        self.assertTrue(
            missing_idempotency("('/moderation/reports', { method: 'POST' })", "adminRequest")
        )
        self.assertFalse(
            missing_idempotency(
                "('/api/admin/v1/moderation/reports', { method: 'POST',"
                " headers: { 'X-Openchat-Idempotency-Key': key } })",
                "fetch",
            )
        )
        self.assertFalse(
            missing_idempotency(
                "('/moderation/reports', { method: 'POST', idempotent: true })",
                "adminRequest",
            )
        )

    def test_path_scan_covers_method_scan(self):
        """两个维度必须看到同一批调用点，否则方法维度会静默漏检。"""
        method_paths = {path for _, path in console_calls()}
        self.assertTrue(method_paths, "方法维度零调用点，判据会恒真")
        self.assertLessEqual(method_paths, set(console_paths()))

    def test_unregistered_method_on_registered_path_is_reported(self):
        """负向自证：路径存在但方法未登记必须判红——这正是 D-A-238 补上的维度。"""
        registered = registered_pairs()
        sessions = normalize("/api/admin/v1/sessions")
        self.assertIn(sessions, registered_paths(), "前提失效：sessions 路径应已登记")
        self.assertIn(("POST", sessions), registered, "前提失效：POST sessions 应已登记")
        self.assertNotIn(("GET", sessions), registered, "GET sessions 未登记，方法维度应能判出")
        self.assertNotIn(
            ("PUT", normalize("/api/admin/v1/moderation/reports/{report_id}/resolution")),
            registered,
            "PUT 处置举报未登记，方法维度应能判出",
        )

    def test_normalization_collapses_params_and_queries(self):
        self.assertEqual(
            normalize("/api/admin/v1/moderation/reports${suffix}?status=open"),
            "/api/admin/v1/moderation/reports",
        )
        self.assertEqual(
            normalize("/api/admin/v1/moderation/accounts/${accountId}/ban"),
            "/api/admin/v1/moderation/accounts/{}/ban",
        )
        self.assertEqual(
            normalize("/api/admin/v1/moderation/reports/{report_id}/resolution"),
            "/api/admin/v1/moderation/reports/{}/resolution",
        )


if __name__ == "__main__":
    unittest.main()
