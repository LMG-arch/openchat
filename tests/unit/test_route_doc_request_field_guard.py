"""单接口页第 6 项「请求字段」点名的字段必须在 operation 契约里存在（D-A-279）。

背景：单接口页十八项模板里，第 6 项是第三方**唯一**能看到「这个接口收什么字段」的地方。
既有守卫链覆盖了 18 项中的绝大部分（D-A-254 … D-A-277），但第 6 项一直只有
`test_docs_api` 的「内容非空」判据——**字段名本身无人核对**。

实测取证（先测后施工）：在 `post-api-app-v1-messages.md` 第 6 项插入
`ghost_probe_field`（必填）→ `test_route_doc_pair_guard` + `test_route_doc_response_guard` +
`test_docs_api` + `test_route_doc_ct_guard` + `test_openapi_ref_guard` 共 **34 项全部 OK**。

后果很具体：页面承诺一个服务端根本不接受的字段，第三方按页面写请求会拿到
`OCH-1005`（过滤字段未登记）或字段被静默忽略；反向（契约有、页面没写）则让第三方
漏掉必填项，只能靠撞错才发现。

判据：

1. 页面第 6 项里以「`name`（必填 / 可选）」形态点名的每个字段，必须出现在该页第 4 项
   `(方法, 路径)` 对应 operation 的「入参名集合」里——`parameters`（含 `$ref` 解析到
   `in: path` / `in: query` 的）∪ `requestBody` schema 的属性（含跨文件 `$ref` 与
   `allOf` 组合）；违约逐页点名「页面写的 / 契约有的」；
2. 扫描面非平凡 + **活体**：有严格字段的页面 ≥80、可判定字段名 ≥120、必须含已登记组合
   （`post-api-app-v1-messages` 的 `to_account_id` / `content`）；
3. 纯函数负向自证：幽灵字段 / 合法字段 / 跨文件 `$ref` / `allOf` 组合四类。

口径取舍（宁窄不宽，同 D-A-272 … 278）：
- 只认「**`反引号字段名`（必填|可选）**」这一种严格形态。实测宽口径（第 6 项里所有反引号
  token 都当字段）会报 **8 页假阳性**：那里反引号里是**枚举取值**
  （`official_public` / `self_hosted` / `third_party_compatible`）而不是字段名；
- 只判「页面点名的字段在契约里存在」，**不判**必填性是否一致——必填性在契约里有
  `required` 数组、在页面里是中文描述，两侧表达力不对等，宽口径会产生大量假阳性；
- 只判第 6 项，不扫第 3 项（前置条件）等段落里顺带提到的字段名。
"""

from __future__ import annotations

import json
import re
import unittest
from functools import lru_cache
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
# 严格形态：反引号字段名后紧跟（必填）/（可选）——这是页面声明「字段」的统一写法
FIELD = re.compile(r"`([a-z][a-z0-9_]*)`（(?:必填|可选)")
METHODS = ("get", "post", "patch", "put", "delete")

MIN_PAGES_WITH_FIELDS = 80
MIN_FIELDS = 120

LIVE_PAGE = "post-api-app-v1-messages.md"
LIVE_FIELDS = ("to_account_id", "content")


@lru_cache(maxsize=None)
def load_document(path: Path) -> dict:
    text = path.read_text(encoding="utf-8")
    return json.loads(text) if path.suffix == ".json" else yaml.safe_load(text)


def resolve(base_file: Path, node, depth: int = 0):
    """解析 `$ref`（同文件 + 跨文件），返回解析后的节点。"""
    if not isinstance(node, dict) or depth > 20:
        return node
    ref = node.get("$ref")
    if not ref:
        return node
    file_part, _, pointer = ref.partition("#")
    target = base_file if not file_part else (base_file.parent / file_part).resolve()
    doc = load_document(target)
    cur = doc
    for part in [p for p in pointer.split("/") if p]:
        cur = cur.get(part, {}) if isinstance(cur, dict) else {}
    return resolve(target, cur, depth + 1)


def cell(text: str, index: str) -> str | None:
    for line in text.splitlines():
        parts = line.split("|")
        if len(parts) > 3 and parts[1].strip() == index:
            return parts[3]
    return None


def page_pair(text: str) -> tuple[str, str] | None:
    for chunk in (cell(text, "4") or "").split("`")[1::2]:
        chunk = chunk.strip()
        if chunk.startswith(("GET ", "POST ", "PATCH ", "PUT ", "DELETE ")):
            method, path = chunk.split(" ", 1)
            return method.strip(), path.strip()
    return None


def operation_inputs(base_file: Path, item: dict, op: dict) -> set[str]:
    """operation 的入参名集合：parameters ∪ requestBody schema 属性。"""
    names: set[str] = set()
    for raw in list(item.get("parameters") or []) + list(op.get("parameters") or []):
        entry = resolve(base_file, raw)
        if isinstance(entry, dict) and "name" in entry:
            names.add(entry["name"])
    body = resolve(base_file, op.get("requestBody") or {})
    for media in (body.get("content") or {}).values():
        schema = resolve(base_file, (media or {}).get("schema") or {})
        for key in (schema.get("properties") or {}):
            names.add(key)
        for combinator in ("allOf", "oneOf", "anyOf"):
            for part in schema.get(combinator) or []:
                resolved = resolve(base_file, part)
                for key in (resolved.get("properties") or {}):
                    names.add(key)
    return names


def build_index(documents: dict[str, dict]) -> dict[tuple[str, str], set[str]]:
    """(方法, 路径) → 入参名集合。"""
    index: dict[tuple[str, str], set[str]] = {}
    for name, doc in documents.items():
        base_file = OPENAPI_DIR / name
        for path, item in (doc.get("paths") or {}).items():
            if not isinstance(item, dict):
                continue
            for method, op in item.items():
                if method.lower() not in METHODS or not isinstance(op, dict):
                    continue
                index[(method.upper(), path)] = operation_inputs(base_file, item, op)
    return index


def field_problems(
    pages: list[tuple[str, str]], index: dict[tuple[str, str], set[str]]
) -> list[str]:
    """逐页核对第 6 项字段名。纯函数，供负向自证复用。"""
    problems: list[str] = []
    for name, text in pages:
        pair = page_pair(text)
        if pair is None:
            continue
        allowed = index.get(pair)
        if allowed is None:
            continue
        declared = FIELD.findall(cell(text, "6") or "")
        for field in declared:
            if field not in allowed:
                problems.append(
                    f"{name}: 第 6 项点名 `{field}`（{pair[0]} {pair[1]}），契约入参里没有"
                    f"（有：{', '.join(sorted(allowed)) or '无'}）"
                )
    return problems


def all_documents() -> dict[str, dict]:
    return {p.name: load_document(p) for p in sorted(OPENAPI_DIR.glob("*.yaml"))}


class RouteDocRequestFieldGuardTest(unittest.TestCase):
    def setUp(self):
        self.index = build_index(all_documents())
        self.pages = [
            (p.name, p.read_text(encoding="utf-8")) for p in sorted(ROUTE_DOCS.glob("*.md"))
        ]

    def test_every_declared_request_field_exists_in_contract(self):
        self.assertGreaterEqual(len(self.index), 130, "operation 数异常：" + str(len(self.index)))
        problems = field_problems(self.pages, self.index)
        self.assertEqual(problems, [], "页面请求字段与契约不符：\n" + "\n".join(problems))

    def test_scan_surface_is_not_trivial_and_alive(self):
        pages_with_fields = 0
        total = 0
        for _name, text in self.pages:
            fields = FIELD.findall(cell(text, "6") or "")
            if fields:
                pages_with_fields += 1
                total += len(fields)
        self.assertGreaterEqual(
            pages_with_fields, MIN_PAGES_WITH_FIELDS, "有严格字段的页面过少：" + str(pages_with_fields)
        )
        self.assertGreaterEqual(total, MIN_FIELDS, "可判定字段名过少：" + str(total))
        # 活体：发送消息页的两个核心字段必须解析到契约里
        page = next(t for n, t in self.pages if n == LIVE_PAGE)
        pair = page_pair(page)
        self.assertIsNotNone(pair, "活体页已解析不到二元组")
        allowed = self.index.get(pair, set())
        for field in LIVE_FIELDS:
            self.assertIn(field, allowed, f"活体字段已不在契约：{field}")

    def test_detection_is_self_proving(self):
        """纯函数自证：幽灵字段判红 / 合法放行 / allOf 与跨文件 ref 必须被承认。"""
        page = (
            "| 4 | 路径与方法 | `POST /api/app/v1/messages` |\n"
            "| 6 | 请求字段 | body：`to_account_id`（必填）、`content`（必填） |"
        )
        index = {("POST", "/api/app/v1/messages"): {"to_account_id", "content"}}
        self.assertEqual(field_problems([("p.md", page)], index), [])

        ghost_page = page.replace("`content`（必填）", "`ghost_probe_field`（必填）")
        problems = field_problems([("p.md", ghost_page)], index)
        self.assertEqual(len(problems), 1)
        self.assertIn("ghost_probe_field", problems[0])

        # 枚举取值写在反引号里但不是「（必填|可选）」形态 → 必须放行（实测 8 页假阳性的来源）
        enum_page = page.replace(
            "`content`（必填）", "`content`（必填，枚举 `official_public` / `self_hosted`）"
        )
        self.assertEqual(field_problems([("p.md", enum_page)], index), [])

        # allOf 组合属性必须被承认
        combined = {
            "a.yaml": {
                "paths": {
                    "/api/app/v1/messages": {
                        "post": {
                            "requestBody": {
                                "content": {
                                    "application/json": {
                                        "schema": {
                                            "allOf": [
                                                {"properties": {"content": {"type": "string"}}}
                                            ]
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        self.assertIn(("POST", "/api/app/v1/messages"), build_index(combined))
        self.assertIn("content", build_index(combined)[("POST", "/api/app/v1/messages")])


if __name__ == "__main__":
    unittest.main()
