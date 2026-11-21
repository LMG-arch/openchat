"""单接口页第 7 项「响应字段」点名的 snake_case 字段名必须可从契约解析（D-A-346）。

背景：守卫链已覆盖第 7 项的类型名（D-A-280），但**字段名本身**仍无判据——
把 `account_id` 写成 `account_identifier`，`test_docs_api` / `test_route_doc_response_guard` /
`test_route_doc_response_type_guard` / `test_route_doc_pair_guard` 全部静默。

判据（先测后施工，实测 135 页 / 481 个 snake token 零假阳性）：

1. 页面第 7 项里的 snake_case token（含下划线）必须命中以下之一：
   - 该页 §4 声明的 operation 的 **2xx 响应**里、沿 `$ref` 递归可达的全部 `properties` 键；
   - 统一封装字段（`data` / `meta` / `request_id` / `api_version` / `server_seq` /
     `server_id` / `cursor` / `has_more` / `next_cursor` / `rate_limit`）；
   - 该页 §4 路径字符串里出现的字面 token（如 `{message_id}`、`/self_view`）。
   违约逐页逐字段点名。
2. 扫描面非平凡 + 活体：≥100 页、≥400 次判定、≥100 个 operation，且必须含已登记组合。
3. 纯函数负向自证：幽灵字段判红 / 契约属性与封装字段放行 / 路径字面 token 放行 /
   单字 token 必须跳过（口径宁窄不宽）。

口径取舍（实测否决的宽口径）：
- **只判含下划线的 token**。单字 token 在 §7 里绝大多数是枚举值 / MIME / 字面量
  （`status`、`none`、`null`、`jpeg`、`sha256`、`v7`、`true`），纳入会产生大量假阳性，
  属降级判据，不做；代价是单字字段名（如 `reason`）本轮不覆盖，已记入决策表。
- 不判字段的语义 / 类型 / 可空性——页面是给人读的摘要，只守「名字有登记」。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
SCHEMAS_DIR = REPO_ROOT / "contracts" / "schemas"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

# snake_case 字段名：必须至少含一个下划线；排除 `UUID` 等大写 token 与 `v7`
FIELD_TOKEN = re.compile(r"(?<![A-Za-z0-9_])([a-z][a-z0-9]*(?:_[a-z0-9]+)+)(?![A-Za-z0-9_])")
METHOD_PATH = re.compile(r"`(GET|POST|PUT|PATCH|DELETE)\s+(/api/[^`]+)`")

ENVELOPE_FIELDS = {
    "data",
    "meta",
    "request_id",
    "api_version",
    "server_seq",
    "server_id",
    "cursor",
    "has_more",
    "next_cursor",
    "rate_limit",
}

MIN_PAGES = 100
MIN_TOKENS = 400
MIN_OPERATIONS = 100


def cell(text: str, index: str) -> str | None:
    for line in text.splitlines():
        parts = line.split("|")
        if len(parts) > 3 and parts[1].strip() == index:
            return parts[3]
    return None


def schema_defs() -> dict[str, dict]:
    """跨全部 schema 文件收集 `$defs`。"""
    defs: dict[str, dict] = {}
    for path in sorted(SCHEMAS_DIR.glob("*.json")):
        doc = json.loads(path.read_text(encoding="utf-8"))
        defs.update(doc.get("$defs") or {})
    return defs


def ref_name(ref: str) -> str:
    return ref.rsplit("/", 1)[-1]


def reachable_properties(node: object, defs: dict[str, dict], seen: set[str] | None = None) -> set[str]:
    """递归收集响应 schema 里沿 `$ref` 可达的全部 properties 键。纯函数。"""
    if seen is None:
        seen = set()
    props: set[str] = set()
    if isinstance(node, dict):
        ref = node.get("$ref")
        if isinstance(ref, str):
            name = ref_name(ref)
            if name not in seen and name in defs:
                seen.add(name)
                props |= reachable_properties(defs[name], defs, seen)
        direct = node.get("properties")
        if isinstance(direct, dict):
            props |= set(direct)
            for value in direct.values():
                props |= reachable_properties(value, defs, seen)
        for key, value in node.items():
            if key in ("properties", "$ref"):
                continue
            props |= reachable_properties(value, defs, seen)
    elif isinstance(node, list):
        for value in node:
            props |= reachable_properties(value, defs, seen)
    return props


def operation_properties(defs: dict[str, dict]) -> dict[tuple[str, str], set[str]]:
    """(方法, 路径) -> 该 operation 全部 2xx 响应的可达属性集合。"""
    operations: dict[tuple[str, str], set[str]] = {}
    for path in sorted(OPENAPI_DIR.glob("*.yaml")):
        doc = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
        for route, item in (doc.get("paths") or {}).items():
            if not isinstance(item, dict):
                continue
            for method, operation in item.items():
                if method.lower() not in ("get", "post", "put", "patch", "delete"):
                    continue
                props: set[str] = set()
                for code, response in (operation.get("responses") or {}).items():
                    if str(code).startswith("2"):
                        props |= reachable_properties(response, defs)
                operations[(method.upper(), route.rstrip("/"))] = props
    return operations


def field_problems(
    pages: list[tuple[str, str]],
    operations: dict[tuple[str, str], set[str]],
) -> list[str]:
    """逐页核对第 7 项的 snake_case 字段名。纯函数，供负向自证复用。"""
    problems: list[str] = []
    for name, text in pages:
        content = cell(text, "7")
        declared = cell(text, "4")
        if content is None or declared is None:
            continue
        match = METHOD_PATH.search(declared)
        if not match:
            continue
        method, route = match.group(1), match.group(2).rstrip("/")
        props = operations.get((method, route))
        if props is None:
            problems.append(f"{name}: 第 4 项声明 {method} {route}，契约里没有该 operation")
            continue
        path_literals = set(FIELD_TOKEN.findall(route))
        allowed = props | ENVELOPE_FIELDS | path_literals
        for field_name in sorted(set(FIELD_TOKEN.findall(content))):
            if field_name not in allowed:
                problems.append(
                    f"{name}: 第 7 项点名 `{field_name}`，"
                    f"{method} {route} 的 2xx 响应与统一封装里都没有"
                )
    return problems


class RouteDocResponseFieldGuardTest(unittest.TestCase):
    def setUp(self):
        self.defs = schema_defs()
        self.operations = operation_properties(self.defs)
        self.pages = [
            (p.name, p.read_text(encoding="utf-8")) for p in sorted(ROUTE_DOCS.glob("*.md"))
        ]

    def test_every_response_field_is_registered(self):
        problems = field_problems(self.pages, self.operations)
        self.assertEqual(problems, [], "页面响应字段未登记：\n" + "\n".join(problems))

    def test_scan_surface_is_not_trivial_and_alive(self):
        pages_with_fields = 0
        tokens = 0
        for _name, text in self.pages:
            found = set(FIELD_TOKEN.findall(cell(text, "7") or ""))
            if found:
                pages_with_fields += 1
                tokens += len(found)
        self.assertGreaterEqual(pages_with_fields, MIN_PAGES, "有字段名的页面过少：" + str(pages_with_fields))
        self.assertGreaterEqual(tokens, MIN_TOKENS, "可判定字段名过少：" + str(tokens))
        self.assertGreaterEqual(len(self.operations), MIN_OPERATIONS, "operation 过少：" + str(len(self.operations)))
        # 活体：这些字段必须真实出现在可达属性里，证明收集器不是空转
        live = {"account_id", "conversation_id", "message_id"}
        collected: set[str] = set()
        for props in self.operations.values():
            collected |= props
        self.assertTrue(live <= collected, "活体字段缺失：" + str(sorted(live - collected)))

    def test_detection_is_self_proving(self):
        """纯函数自证：幽灵字段判红 / 契约属性、封装字段、路径字面量放行 / 单字跳过。"""
        defs = {
            "AccountBanView": {
                "type": "object",
                "properties": {"account_id": {"type": "string"}, "reason": {"type": "string"}},
            }
        }
        operations = {
            ("DELETE", "/api/admin/v1/moderation/accounts/{account_id}/ban"): {"account_id", "reason"}
        }

        good = [
            (
                "a.md",
                "| 4 | 路径与方法 | `DELETE /api/admin/v1/moderation/accounts/{account_id}/ban` |\n"
                "| 7 | 响应字段 | `data`：`AccountBanView`——account_id / reason；"
                "`meta`：request_id / has_more |",
            )
        ]
        self.assertEqual(field_problems(good, operations), [])

        ghost = [
            (
                "a.md",
                "| 4 | 路径与方法 | `DELETE /api/admin/v1/moderation/accounts/{account_id}/ban` |\n"
                "| 7 | 响应字段 | `data`：`AccountBanView`——account_identifier |",
            )
        ]
        problems = field_problems(ghost, operations)
        self.assertEqual(len(problems), 1)
        self.assertIn("account_identifier", problems[0])

        # 路径字面量 `/self_view` 与封装字段放行
        path_literal = [
            (
                "b.md",
                "| 4 | 路径与方法 | `DELETE /api/agent/v1/messages/{message_id}/self_view` |\n"
                "| 7 | 响应字段 | `data`：`self_view`；`meta`：next_cursor |",
            )
        ]
        ops = {("DELETE", "/api/agent/v1/messages/{message_id}/self_view"): set()}
        self.assertEqual(field_problems(path_literal, ops), [])

        # 单字 token（reason / status / none）按口径跳过，不得误报
        single_words = [
            (
                "c.md",
                "| 4 | 路径与方法 | `DELETE /api/admin/v1/moderation/accounts/{account_id}/ban` |\n"
                "| 7 | 响应字段 | `data`：`AccountBanView`——reason / status / none |",
            )
        ]
        self.assertEqual(field_problems(single_words, operations), [])

        # operation 不在契约里也要判红
        missing = [
            (
                "d.md",
                "| 4 | 路径与方法 | `GET /api/app/v1/ghost-probe-resource` |\n"
                "| 7 | 响应字段 | `data`：anything_here |",
            )
        ]
        problems = field_problems(missing, operations)
        self.assertEqual(len(problems), 1)
        self.assertIn("契约里没有该 operation", problems[0])


if __name__ == "__main__":
    unittest.main()
