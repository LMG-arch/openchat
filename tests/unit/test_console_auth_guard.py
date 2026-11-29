"""控制台调用点的认证类别必须与 allowlist 的 `auth` 列一致（D-A-240）。

D-A-235 / 238 / 239 已把控制台调用点在路径、方法、幂等键三个维度封闭；`auth` 列（none /
session / agent_credential / admin / relay_credential）没有判据：对 `auth: none` 的接口误带
`Authorization` 是凭证外溢，对要求凭证的接口漏带则运行期 401，两者门禁都不会报红。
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
CALL = re.compile(r"\b(fetch|adminRequest|request)\s*\(")
FIRST = re.compile(r"""^\s*[`'"]([^`'"\\]*)""")
METHOD = re.compile(r"""method\s*:\s*['"`](\w+)['"`]""")
ADMIN_BASE = "/api/admin/v1"
BASE_ONLY = re.compile(r"/api/(server|app|agent|group|relay|admin)/v1(/\{\})?")
AUTH_NONE = "none"
# 凭证在请求体、不进 Authorization 头的登记行（白名单，新增须写明理由）
CREDENTIAL_IN_BODY = {("POST", "/api/admin/v1/sessions")}
AUTHORIZATION = "Authorization"
INJECTING_HELPER = "adminRequest"


def normalize(path: str) -> str:
    path = re.sub(r"/\$\{[^}]*\}", "/{}", path)
    path = path.split("${")[0]
    path = re.sub(r"\{[^}]*\}", "{}", path)
    path = path.split("?")[0]
    return re.sub(r"/+", "/", path).rstrip("/") or "/"


def registered_auth() -> dict[tuple[str, str], str]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {
        (str(r["method"]).upper(), normalize(r["path"])): str(r.get("auth", "")).lower()
        for r in data["routes"]
    }


def carries_credentials(arguments: str, helper: str) -> bool:
    if AUTHORIZATION in arguments:
        return True
    if helper == INJECTING_HELPER:
        return True
    # D-A-395：加固传输层 `request()` 以 `authToken:` 选项携带管理员令牌
    # （实际 Bearer 头由 `api/client.js` 写入）。
    if helper == "request":
        return re.search(r"\bauthToken\b", arguments) is not None
    return False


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


def call_details() -> list[dict[str, str]]:
    details: list[dict[str, str]] = []
    for path in sorted(CONSOLE_SRC.rglob("*")):
        if not path.is_file() or path.suffix not in SUFFIXES:
            continue
        text = path.read_text(encoding="utf-8")
        where = str(path.relative_to(REPO_ROOT))
        for site in CALL.finditer(text):
            arguments = _args(text, site.end() - 1)
            first = FIRST.match(arguments[1:])
            if first is None:
                continue
            raw = first.group(1)
            if not raw.startswith("/"):
                continue
            helper = site.group(1)
            if raw.startswith("/api/"):
                full = raw
            elif helper == INJECTING_HELPER:
                full = ADMIN_BASE + raw
            else:
                continue
            normalized = normalize(full)
            if BASE_ONLY.fullmatch(normalized):
                continue
            found = METHOD.search(arguments)
            details.append(
                {
                    "method": found.group(1).upper() if found else "GET",
                    "path": normalized,
                    "file": where,
                    "helper": helper,
                    "arguments": arguments,
                }
            )
    return details


def auth_mismatches() -> dict[str, dict[tuple[str, str], set[str]]]:
    """认证类别双向判据：`auth: none` 不得带凭证；要求凭证的不得漏带。

    例外：登录交换 `POST /api/admin/v1/sessions` 登记为 `auth: admin`，但凭证在**请求体**
    而不是 Bearer 头（登录时本就没有令牌），故列入 `CREDENTIAL_IN_BODY` 显式豁免；
    豁免是白名单，新增条目必须在本文件写明理由。
    """
    registered = registered_auth()
    gaps: dict[str, dict[tuple[str, str], set[str]]] = {
        "credential_leak": {},
        "missing_credential": {},
    }
    for call in call_details():
        key = (call["method"], call["path"])
        expected = registered.get(key)
        if expected is None or key in CREDENTIAL_IN_BODY:
            continue
        carries = carries_credentials(call["arguments"], call["helper"])
        if expected == AUTH_NONE and carries:
            gaps["credential_leak"].setdefault(key, set()).add(call["file"])
        elif expected != AUTH_NONE and not carries:
            gaps["missing_credential"].setdefault(key, set()).add(call["file"])
    return gaps


class ConsoleAuthGuardTest(unittest.TestCase):
    def test_console_auth_class_matches_allowlist(self):
        gaps = auth_mismatches()
        rendered = "; ".join(
            f"{kind}: {method} {path} @ {', '.join(sorted(where)[:3])}"
            for kind, items in sorted(gaps.items())
            for (method, path), where in sorted(items.items())
        )
        self.assertEqual(
            gaps,
            {"credential_leak": {}, "missing_credential": {}},
            "控制台调用点的认证类别与 allowlist 不一致：" + rendered,
        )

    def test_auth_scan_is_not_trivial(self):
        registered = registered_auth()
        called = {(c["method"], c["path"]) for c in call_details()}
        other_pairs = {k for k in called if registered.get(k) not in (None, AUTH_NONE)}
        self.assertGreaterEqual(len(called), 4, "字面量调用点过少，判据可能恒真")
        self.assertGreaterEqual(
            len(other_pairs), 3, "要求凭证的字面量调用点过少，漏带方向可能恒真"
        )
        self.assertIn(("POST", "/api/admin/v1/sessions"), CREDENTIAL_IN_BODY)

    def test_credential_detection_is_not_trivial(self):
        self.assertTrue(carries_credentials("('/x', {})", "adminRequest"))
        self.assertTrue(carries_credentials("('/x', { headers: { Authorization: t } })", "fetch"))
        self.assertFalse(carries_credentials("('/x', { method: 'POST' })", "fetch"))
        self.assertTrue(carries_credentials("('/x', { method: 'POST', authToken })", "request"))
        self.assertFalse(carries_credentials("('/x', { method: 'POST' })", "request"))


if __name__ == "__main__":
    unittest.main()
