"""中继控制面注册的 /api/relay/v1 路径必须已登记（D-A-242 第二面）。

relay/server 用 Ktor DSL 直接注册路由（get / post / delete），路径写在调用实参里。
CK-03 只做 allowlist 与 OpenAPI 的机械比对，实现侧注册的 relay 路由没有运行时枚举判据
（D-A-233 已判为 0.2.0 增强），因此中继端写一个未登记路径，门禁不会报红。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
RELAY_SRC = REPO_ROOT / "relay" / "server" / "src" / "main"
SUFFIXES = {".kt"}
# Ktor DSL：get("...") / post("...") / delete("...") / patch("...") / put("...")
ROUTE = re.compile(r"""\b(get|post|patch|delete|put)\s*\(\s*["`](/api/[^"`]*)["`]""")
REQUIRED = {
    ("POST", "/api/relay/v1/registrations"),
    ("DELETE", "/api/relay/v1/registrations/current"),
}


def normalize(path: str) -> str:
    path = re.sub(r"/\$\{[^}]*\}", "/{}", path)
    path = re.sub(r"\{[^}]*\}", "{}", path)
    path = path.split("?")[0]
    return re.sub(r"/+", "/", path).rstrip("/") or "/"


def registered_pairs() -> set[tuple[str, str]]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {
        (str(route["method"]).upper(), normalize(str(route["path"]))) for route in data["routes"]
    }


def relay_routes() -> dict[tuple[str, str], set[str]]:
    found: dict[tuple[str, str], set[str]] = {}
    for path in sorted(RELAY_SRC.rglob("*")):
        if not path.is_file() or path.suffix not in SUFFIXES:
            continue
        where = str(path.relative_to(REPO_ROOT))
        text = path.read_text(encoding="utf-8")
        for match in ROUTE.finditer(text):
            key = (match.group(1).upper(), normalize(match.group(2)))
            found.setdefault(key, set()).add(where)
    return found


class RelayRoutesGuardTest(unittest.TestCase):
    def test_every_relay_route_is_registered(self):
        registered = registered_pairs()
        unregistered = {
            key: where for key, where in relay_routes().items() if key not in registered
        }
        rendered = "; ".join(
            f"{method} {path} @ {', '.join(sorted(where)[:3])}"
            for (method, path), where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"中继服务注册了未登记路由：{rendered}")

    def test_scan_is_not_trivial(self):
        routes = relay_routes()
        self.assertGreaterEqual(
            len(routes),
            4,
            "中继路由扫描面过少，判据可能恒真："
            + ", ".join(f"{m} {p}" for m, p in sorted(routes)),
        )
        missing = REQUIRED - set(routes)
        self.assertEqual(missing, set(), "扫描未覆盖注册与注销两条活体路由")

    def test_fabricated_relay_route_is_reported(self):
        synthetic = 'post("/api/relay/v1/fabricated-probe") { call.respondText("x") }'
        match = ROUTE.search(synthetic)
        self.assertIsNotNone(match)
        assert match is not None
        self.assertEqual(
            (match.group(1).upper(), normalize(match.group(2))),
            ("POST", "/api/relay/v1/fabricated-probe"),
        )

    def test_method_is_part_of_the_judgement(self):
        registered = registered_pairs()
        self.assertIn(("DELETE", "/api/relay/v1/registrations/current"), registered)
        self.assertNotIn(("POST", "/api/relay/v1/registrations/current"), registered)


if __name__ == "__main__":
    unittest.main()
