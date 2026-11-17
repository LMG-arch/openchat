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
