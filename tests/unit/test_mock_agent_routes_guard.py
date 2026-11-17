"""mock-agent（真实外部进程）发出的 `/api/...` 路径必须已登记（D-A-242）。

AC-03 的验收依赖 `tools/mock-agent` 作为**独立于 App 的真实外部进程**跑通全链路 E2E；
它自己拼接服务端路径，若写了未登记路径，验收只会在运行期 404，而门禁全绿
（D-A-235 / 238 / 239 / 240 / 241 都只扫 `web/console/src`，从未覆盖该进程）。

判据口径：只看路径不看方法——mock-agent 用 `HttpRequest(path = ..., method = ...)` 的
构建器写法，方法在另一个实参上，按位置猜会造假阳性；方法维度由服务端 allowlist 与本
守卫之外的 `dev check` 运行期覆盖（未登记方法返回 405，E2E 会红）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
MOCK_AGENT_SRC = REPO_ROOT / "tools" / "mock-agent" / "src" / "main"
SUFFIXES = {".kt"}
LITERAL = re.compile(r"""(/api/[A-Za-z0-9_\-./{}$]*)""")
REQUIRED = {"/api/agent/v1/messages", "/api/agent/v1/webhooks/subscriptions"}


def normalize(path: str) -> str:
    path = re.sub(r"/\$\{[^}]*\}", "/{}", path)
    path = re.sub(r"\{[^}]*\}", "{}", path)
    path = path.split("?")[0]
    return re.sub(r"/+", "/", path).rstrip("/") or "/"


def registered_paths() -> set[str]:
    data = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return {normalize(str(route["path"])) for route in data["routes"]}


def literal_paths(text: str) -> list[str]:
    """抽出文本里出现的 `/api/...` 字面量并归一（不含注释外的推断）。"""
    found = []
    for match in LITERAL.finditer(text):
        normalized = normalize(match.group(1))
        if normalized.count("/") < 4:  # 裸前缀 /api/agent/v1 不是一次完整调用
            continue
        found.append(normalized)
    return found


def mock_agent_paths() -> dict[str, set[str]]:
    by_path: dict[str, set[str]] = {}
    for path in sorted(MOCK_AGENT_SRC.rglob("*")):
        if not path.is_file() or path.suffix not in SUFFIXES:
            continue
        where = str(path.relative_to(REPO_ROOT))
        for normalized in literal_paths(path.read_text(encoding="utf-8")):
            by_path.setdefault(normalized, set()).add(where)
    return by_path


class MockAgentRoutesGuardTest(unittest.TestCase):
    def test_every_mock_agent_path_is_registered(self):
        registered = registered_paths()
        unregistered = {
            path: where for path, where in mock_agent_paths().items() if path not in registered
        }
        rendered = "; ".join(
            f"{path} @ {', '.join(sorted(where)[:3])}"
            for path, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"mock-agent 调用了未登记路径：{rendered}")

    def test_scan_is_not_trivial(self):
        called = mock_agent_paths()
        self.assertGreaterEqual(
            len(called), 3, "mock-agent 路径扫描面过少，判据可能恒真：" + ", ".join(sorted(called))
        )
        missing = REQUIRED - set(called)
        self.assertEqual(
            missing, set(), "扫描未覆盖真实外部进程的回复 / 订阅路径：" + ", ".join(sorted(missing))
        )

    def test_fabricated_path_is_reported_unregistered(self):
        synthetic = (
            "private fun probe(): HttpRequest =\n"
            '    HttpRequest(path = "/api/agent/v1/fabricated-probe", method = "POST")\n'
        )
        self.assertEqual(literal_paths(synthetic), ["/api/agent/v1/fabricated-probe"])

    def test_normalization_handles_templates_and_params(self):
        self.assertEqual(
            literal_paths('rest.getBytes("/api/agent/v1/media/${ref.mediaId}/content", token)'),
            ["/api/agent/v1/media/{}/content"],
        )
        self.assertEqual(
            literal_paths('"GET /api/agent/v1/messages?cursor=x"'), ["/api/agent/v1/messages"]
        )


if __name__ == "__main__":
    unittest.main()
