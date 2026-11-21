"""`docs/api/index.md` §3 OpenAPI 表的文件名与入口前缀必须与契约源一致（D-A-352）。

`docs/api/index.md` §3 表格逐行写出五份 OpenAPI 文件名与各自入口前缀，是第三方定位契约源
的直接依据。既有守卫覆盖：规模计数（D-A-348 只核「五份」）、`routes/*.md` 链接完整性
（D-A-273）、裸路径 / 前缀 / 方法路径（D-A-275 / 344 / 286），**没有任何判据**核 §3 表里的
文件名是否真实存在（链接守卫只认 `routes/*.md`），也没有核「文件 ↔ 入口前缀」是否与各
yaml 的 `servers[].url` 一致。实测当前五份文件全部存在、五行前缀与各自 `servers[0].url`
逐字一致——本轮只补判据，零文档 / 契约改动。

判据口径（宁窄不宽）：
1. 只解析 §3 表格行：`` `contracts/openapi/<file>.yaml` `` + 第二列 `` `<prefix>` ``；
2. 文件名集合必须与实际 `contracts/openapi/*.yaml` **完全相等**（幽灵文件 / 漏列均判红）；
3. 每行前缀必须等于该文件 `servers[0].url`，且属于附录 C 七类前缀；
4. 文件与前缀均不得重复；表格行、实际文件、servers 解析均须非平凡（活体断言）；
5. 纯函数负向自证：幽灵文件、前缀写错、漏行、重复行均点名判红。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

# 规格附录 C 七类入口前缀（index.md §2「入口前缀」行同源）
APPENDIX_C_PREFIXES = {
    "/api/server/v1",
    "/api/app/v1",
    "/api/agent/v1",
    "/ws/agent/v1",
    "/api/group/v1",
    "/api/relay/v1",
    "/api/admin/v1",
}

SECTION_START = re.compile(r"^## 3\.")
SECTION_END = re.compile(r"^## 4\.")
TABLE_ROW = re.compile(r"^\|\s*`contracts/openapi/([^`]+\.yaml)`\s*\|\s*`([^`]+)`\s*\|")
EXPECTED_FILES = 5


def section3_lines(text: str) -> list[str]:
    """截取 index.md 第 3 节（含标题，不含第 4 节标题）的行。"""
    lines = text.splitlines()
    start = None
    for index, line in enumerate(lines):
        if SECTION_START.match(line):
            start = index
            break
    if start is None:
        raise AssertionError("docs/api/index.md 缺少 §3 标题（`## 3.`）")
    for index in range(start + 1, len(lines)):
        if SECTION_END.match(lines[index]):
            return lines[start:index]
    raise AssertionError("docs/api/index.md 缺少 §4 标题（`## 4.`），无法界定 §3")


def parse_openapi_table(text: str) -> list[tuple[str, str]]:
    """解析 §3 表格行，返回 (文件名, 入口前缀) 列表。"""
    rows: list[tuple[str, str]] = []
    for line in section3_lines(text):
        match = TABLE_ROW.match(line)
        if match:
            rows.append((match.group(1), match.group(2)))
    if not rows:
        raise AssertionError("§3 未解析到任何 `contracts/openapi/<file>.yaml` 表格行")
    return rows


def load_contract_servers() -> dict[str, str]:
    """读取实际 openapi 文件名 → servers[0].url。"""
    server_urls: dict[str, str] = {}
    for path in sorted(OPENAPI_DIR.glob("*.yaml")):
        document = yaml.safe_load(path.read_text(encoding="utf-8"))
        servers = document.get("servers") if isinstance(document, dict) else None
        if not isinstance(servers, list) or not servers:
            raise AssertionError(f"{path.name} 缺少非空 servers")
        first = servers[0]
        url = first.get("url") if isinstance(first, dict) else None
        if not isinstance(url, str) or not url:
            raise AssertionError(f"{path.name} 的 servers[0].url 缺失或非字符串")
        server_urls[path.name] = url
    if not server_urls:
        raise AssertionError("contracts/openapi/ 下没有任何 *.yaml")
    return server_urls


def check_openapi_table(
    rows: list[tuple[str, str]], server_urls: dict[str, str]
) -> list[str]:
    """纯函数：返回逐条违约描述；完全一致时返回空列表。"""
    violations: list[str] = []

    seen_files: set[str] = set()
    seen_prefixes: set[str] = set()
    for filename, prefix in rows:
        if filename in seen_files:
            violations.append(f"重复文件行：{filename}")
        seen_files.add(filename)
        if prefix in seen_prefixes:
            violations.append(f"重复入口前缀：{prefix}")
        seen_prefixes.add(prefix)

    listed_files = {filename for filename, _ in rows}
    actual_files = set(server_urls)

    for filename in sorted(listed_files - actual_files):
        violations.append(f"幽灵文件：index.md 写了 {filename}，contracts/openapi/ 下不存在")
    for filename in sorted(actual_files - listed_files):
        violations.append(f"漏列文件：contracts/openapi/{filename} 未出现在 §3 表格")

    for filename, prefix in rows:
        expected = server_urls.get(filename)
        if expected is None:
            continue
        if prefix != expected:
            violations.append(
                f"入口前缀不符：{filename} 写 {prefix}，契约 servers[0].url 为 {expected}"
            )
        if prefix not in APPENDIX_C_PREFIXES:
            violations.append(f"非附录 C 前缀：{filename} 写 {prefix}")

    return violations


class ApiIndexOpenApiTableGuardTest(unittest.TestCase):
    def test_index_openapi_table_matches_contracts(self) -> None:
        rows = parse_openapi_table(INDEX.read_text(encoding="utf-8"))
        server_urls = load_contract_servers()
        violations = check_openapi_table(rows, server_urls)
        self.assertEqual([], violations, "\n".join(violations))

    def test_scan_surface_is_live_and_non_trivial(self) -> None:
        rows = parse_openapi_table(INDEX.read_text(encoding="utf-8"))
        server_urls = load_contract_servers()
        self.assertEqual(EXPECTED_FILES, len(rows), "§3 表格行数异常")
        self.assertEqual(EXPECTED_FILES, len(server_urls), "contracts/openapi/ 文件数异常")
        self.assertEqual(
            len(rows), len({filename for filename, _ in rows}), "§3 表格存在重复文件行"
        )
        # 活体：五份文件与五种前缀必须真实出现在两侧，避免解析出空集合后恒真
        for anchor in (
            "openchat.server.v1.yaml",
            "openchat.app.v1.yaml",
            "openchat.agent.v1.yaml",
            "openchat.admin.v1.yaml",
            "openchat.relay.v1.yaml",
        ):
            self.assertIn(anchor, server_urls)
            self.assertIn(anchor, {filename for filename, _ in rows})
        for anchor in ("/api/server/v1", "/api/app/v1", "/api/agent/v1", "/api/admin/v1", "/api/relay/v1"):
            self.assertIn(anchor, {prefix for _, prefix in rows})
            self.assertIn(anchor, APPENDIX_C_PREFIXES)

    def test_pure_function_negative_self_check(self) -> None:
        servers = {
            "openchat.server.v1.yaml": "/api/server/v1",
            "openchat.app.v1.yaml": "/api/app/v1",
            "openchat.agent.v1.yaml": "/api/agent/v1",
            "openchat.admin.v1.yaml": "/api/admin/v1",
            "openchat.relay.v1.yaml": "/api/relay/v1",
        }
        good = list(servers.items())
        self.assertEqual([], check_openapi_table(good, servers))

        phantom = good + [("openchat.ghost.v1.yaml", "/api/ghost/v1")]
        joined = "\n".join(check_openapi_table(phantom, servers))
        self.assertIn("幽灵文件：index.md 写了 openchat.ghost.v1.yaml", joined)

        wrong_prefix = [(name, "/api/wrong/v1" if name == "openchat.app.v1.yaml" else url) for name, url in good]
        joined = "\n".join(check_openapi_table(wrong_prefix, servers))
        self.assertIn("入口前缀不符：openchat.app.v1.yaml 写 /api/wrong/v1", joined)
        self.assertIn("非附录 C 前缀：openchat.app.v1.yaml 写 /api/wrong/v1", joined)

        missing = [row for row in good if row[0] != "openchat.relay.v1.yaml"]
        joined = "\n".join(check_openapi_table(missing, servers))
        self.assertIn("漏列文件：contracts/openapi/openchat.relay.v1.yaml", joined)

        duplicated = good + [("openchat.app.v1.yaml", "/api/app/v1")]
        joined = "\n".join(check_openapi_table(duplicated, servers))
        self.assertIn("重复文件行：openchat.app.v1.yaml", joined)
        self.assertIn("重复入口前缀：/api/app/v1", joined)


if __name__ == "__main__":
    unittest.main()
