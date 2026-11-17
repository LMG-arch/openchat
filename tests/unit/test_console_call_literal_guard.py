"""控制台任意调用点里的 `/api/...` 字面量路径都必须已登记（D-A-241）。

D-A-235 / 238 / 239 / 240 的守卫只看 `fetch(` 与 `adminRequest(` 两种调用名，
且要求第一个实参是字面量。因此 `api/client.js` 里
`request('/api/server/v1/metadata')` 这种**经本地辅助器转发**的调用点完全没有判据：
把路径改成未登记值，四条既有守卫全绿，用户点开页面才会 404。

本守卫不看调用名，只要求「任何函数调用，其第一个实参是以 `/api/` 开头的字面量」
所指向的路径已登记。方法维度由既有守卫负责（任意辅助器的方法无法从调用点推断，
猜方法只会造假阳性）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
CONSOLE_SRC = REPO_ROOT / "web" / "console" / "src"
SUFFIXES = {".js", ".vue"}
CALL = re.compile(r"\b([A-Za-z_$][\w$]*)\s*\(")
FIRST = re.compile(r"""^\s*[`'"](/api/[^`'"\\]*)""")
BASE_ONLY = re.compile(r"/api/(server|app|agent|group|relay|admin)/v1(/\{\})?")
REQUIRED = {"/api/server/v1/metadata", "/api/admin/v1/sessions"}


def normalize(path: str) -> str:
    path = re.sub(r"/\$\{[^}]*\}", "/{}", path)
    path = path.split("${")[0]
    path = re.sub(r"\{[^}]*\}", "{}", path)
    path = path.split("?")[0]
    return re.sub(r"/+", "/", path).rstrip("/") or "/"


def registered_paths() -> set[str]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {normalize(str(route["path"])) for route in data["routes"]}


def _args(text: str, open_index: int) -> str:
    depth = 0
    for index in range(open_index, len(text)):
        if text[index] == "(":
            depth += 1
        elif text[index] == ")":
            depth -= 1
            if depth == 0:
                return text[open_index : index + 1]
    return text[open_index:]


def call_paths(text: str) -> list[str]:
    """返回文本中所有「首个实参是 `/api/...` 字面量」的归一路径。"""
    found: list[str] = []
    for site in CALL.finditer(text):
        arguments = _args(text, site.end() - 1)
        first = FIRST.match(arguments[1:])
        if first is None:
            continue
        normalized = normalize(first.group(1))
        if BASE_ONLY.fullmatch(normalized):
            continue
        found.append(normalized)
    return found


def console_call_paths() -> dict[str, set[str]]:
    by_path: dict[str, set[str]] = {}
    for path in sorted(CONSOLE_SRC.rglob("*")):
        if not path.is_file() or path.suffix not in SUFFIXES:
            continue
        where = str(path.relative_to(REPO_ROOT))
        for normalized in call_paths(path.read_text(encoding="utf-8")):
            by_path.setdefault(normalized, set()).add(where)
    return by_path


class ConsoleCallLiteralGuardTest(unittest.TestCase):
    def test_every_literal_call_path_is_registered(self):
        registered = registered_paths()
        unregistered = {
            path: where for path, where in console_call_paths().items() if path not in registered
        }
        rendered = "; ".join(
            f"{path} @ {', '.join(sorted(where)[:3])}" for path, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"控制台调用点指向未登记路径：{rendered}")

    def test_literal_call_scan_is_not_trivial(self):
        called = console_call_paths()
        self.assertGreaterEqual(
            len(called), 2, "字面量调用点过少，判据可能恒真：" + ", ".join(sorted(called))
        )
        # 这两个调用点经本地辅助器转发，正是既有四条守卫的盲区，必须由本守卫覆盖
        self.assertEqual(REQUIRED - set(called), set(), "字面量扫描未覆盖辅助器转发的调用点")

    def test_fabricated_literal_in_helper_call_is_reported(self):
        synthetic = "export function probe(api) {\n  return api.call('/api/admin/v1/fabricated-probe')\n}\n"
        self.assertEqual(call_paths(synthetic), ["/api/admin/v1/fabricated-probe"])

    def test_normalization_handles_templates_params_and_queries(self):
        self.assertEqual(
            call_paths("fetch(`/api/admin/v1/moderation/reports/${id}/resolution`)"),
            ["/api/admin/v1/moderation/reports/{}/resolution"],
        )
        self.assertEqual(call_paths("client.get('/api/server/v1/metadata?x=1')"), ["/api/server/v1/metadata"])
        # 裸前缀（模板拼接基址）不是一次完整调用，不计入
        self.assertEqual(call_paths("fetch(`/api/admin/v1${path}`, {})"), [])


if __name__ == "__main__":
    unittest.main()
