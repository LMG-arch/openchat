"""每个路径模板变量必须有对应的 `in: path` 参数声明（D-A-279）。

背景：OpenAPI 规范强制要求「路径模板里的 `{xxx}` 必须在该 operation（或其 path item）的
`parameters` 里有一个 `in: path` 且 `required: true` 的同名参数」。缺了它：

- 生成的客户端**根本拼不出调用**（不知道 `{account_id}` 该填什么、什么类型）；
- 契约文档站上该参数不出现，第三方只能靠猜；
- 服务端实现是照路径段取值的（Ktor `call.parameters["account_id"]`），契约与实现脱节。

**本轮实测抓到真实缺陷**：135 个 operation 里有 **7 个**缺路径参数声明——app / agent 双面的
`DELETE .../reports/{report_id}` 与 `DELETE .../interactions/blocks/{account_id}`、
admin 面 `POST + DELETE .../moderation/accounts/{account_id}/ban` 与
`POST .../moderation/reports/{report_id}/resolution`。已按同文件既有风格补齐（纯 additive）。

既有判据都不覆盖这一面：`test_openapi_ref_guard`（D-A-256）只查 `$ref` 可解析；
CK-03 只比对 allowlist ↔ OpenAPI 的 `(方法, 路径)` 字符串；`test_route_doc_*` 系列都在文档侧。

判据：

1. 每个 operation 的路径模板变量，必须在该 operation（或 path item 级共享）`parameters`
   里有同名 `in: path` + `required: true` 的声明；违约逐 op 点名；
2. 扫描面非平凡 + **活体**：operation ≥130、路径参数总数 ≥40、必须含两条已修复组合
   （`DELETE /api/app/v1/reports/{report_id}`、`POST /api/admin/v1/moderation/accounts/{account_id}/ban`）；
3. 纯函数负向自证：缺失 / `in: query` 顶替 / `required: false` 三类都必须判红。
"""

from __future__ import annotations

import json
import re
import unittest
from functools import lru_cache
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

TEMPLATE_VAR = re.compile(r"\{([a-zA-Z_][a-zA-Z0-9_]*)\}")
METHODS = ("get", "post", "patch", "put", "delete")

MIN_OPERATIONS = 130
MIN_PATH_PARAMS = 40

LIVE_CASES = [
    ("openchat.app.v1.yaml", "delete", "/api/app/v1/reports/{report_id}", "report_id"),
    (
        "openchat.admin.v1.yaml",
        "post",
        "/api/admin/v1/moderation/accounts/{account_id}/ban",
        "account_id",
    ),
]


@lru_cache(maxsize=None)
def load_document(path: Path) -> dict:
    """按文件缓存解析结果：135 operation 逐条解析 `$ref` 会重复读取同一份 YAML。"""
    text = path.read_text(encoding="utf-8")
    return json.loads(text) if path.suffix == ".json" else yaml.safe_load(text)


def resolve_ref(base_file: Path, node, depth: int = 0):
    """解析 `#/` 内部引用；外部文件引用原样返回（本判据只看同文件参数组件）。"""
    if not isinstance(node, dict) or depth > 10:
        return node
    ref = node.get("$ref")
    if not ref or not ref.startswith("#/"):
        return node
    parts = ref.lstrip("#/").split("/")
    cur = load_document(base_file)
    for part in parts:
        cur = cur.get(part, {})
    return resolve_ref(base_file, cur, depth + 1)


def path_param_problems(documents: dict[str, dict]) -> list[str]:
    """逐 operation 核对「路径模板变量 ↔ in: path 参数」。纯函数，供负向自证复用。

    `documents`: 文件名 → 解析后的 OpenAPI 文档。
    """
    problems: list[str] = []
    for name, doc in documents.items():
        for path, item in (doc.get("paths") or {}).items():
            if not isinstance(item, dict):
                continue
            templates = TEMPLATE_VAR.findall(path)
            if not templates:
                continue
            shared = item.get("parameters") or []
            for method, op in item.items():
                if method.lower() not in METHODS or not isinstance(op, dict):
                    continue
                declared: dict[str, dict] = {}
                for raw in list(shared) + list(op.get("parameters") or []):
                    entry = resolve_ref(OPENAPI_DIR / name, raw)
                    if isinstance(entry, dict) and entry.get("in") == "path" and "name" in entry:
                        declared[entry["name"]] = entry
                for var in templates:
                    entry = declared.get(var)
                    if entry is None:
                        problems.append(
                            f"{name}: {method.upper()} {path} 缺 in: path 参数 `{var}`"
                        )
                    elif entry.get("required") is not True:
                        problems.append(
                            f"{name}: {method.upper()} {path} 的路径参数 `{var}` 未标 required: true"
                        )
    return problems


def count_path_params(documents: dict[str, dict]) -> int:
    total = 0
    for name, doc in documents.items():
        for path, item in (doc.get("paths") or {}).items():
            if not isinstance(item, dict) or not TEMPLATE_VAR.findall(path):
                continue
            for method, op in item.items():
                if method.lower() not in METHODS or not isinstance(op, dict):
                    continue
                for raw in list(item.get("parameters") or []) + list(op.get("parameters") or []):
                    entry = resolve_ref(OPENAPI_DIR / name, raw)
                    if isinstance(entry, dict) and entry.get("in") == "path":
                        total += 1
    return total


def all_documents() -> dict[str, dict]:
    return {p.name: load_document(p) for p in sorted(OPENAPI_DIR.glob("*.yaml"))}


class OpenapiPathParamGuardTest(unittest.TestCase):
    def setUp(self):
        self.documents = all_documents()

    def test_every_path_template_variable_is_declared(self):
        self.assertGreaterEqual(len(self.documents), 5, "OpenAPI 文件数异常：" + str(len(self.documents)))
        problems = path_param_problems(self.documents)
        self.assertEqual(
            problems, [], "路径模板变量缺参数声明：\n" + "\n".join(problems)
        )

    def test_scan_surface_is_not_trivial_and_alive(self):
        operations = sum(
            1
            for doc in self.documents.values()
            for item in (doc.get("paths") or {}).values()
            if isinstance(item, dict)
            for method in item
            if method.lower() in METHODS
        )
        self.assertGreaterEqual(operations, MIN_OPERATIONS, "operation 数异常：" + str(operations))
        params = count_path_params(self.documents)
        self.assertGreaterEqual(params, MIN_PATH_PARAMS, "路径参数数异常：" + str(params))
        # 活体：两处已修复组合必须解析到 in: path 声明
        problems = path_param_problems(
            {name: self.documents[name] for name in {c[0] for c in LIVE_CASES}}
        )
        self.assertEqual(problems, [], "活体组合仍缺参数：" + "\n".join(problems))
        for fname, method, path, var in LIVE_CASES:
            item = self.documents[fname]["paths"][path]
            op = item[method]
            declared = {
                (resolve_ref(OPENAPI_DIR / fname, raw) or {}).get("name")
                for raw in list(item.get("parameters") or []) + list(op.get("parameters") or [])
                if isinstance(resolve_ref(OPENAPI_DIR / fname, raw), dict)
            }
            self.assertIn(var, declared, f"活体参数已消失：{fname} {method} {var}")

    def test_detection_is_self_proving(self):
        """纯函数自证：缺失 / query 顶替 / required:false 三类都必须判红。"""
        good = {
            "a.yaml": {
                "paths": {
                    "/api/app/v1/x/{x_id}": {
                        "get": {
                            "parameters": [
                                {"name": "x_id", "in": "path", "required": True},
                            ]
                        }
                    }
                }
            }
        }
        self.assertEqual(path_param_problems(good), [])

        missing = {
            "a.yaml": {
                "paths": {"/api/app/v1/x/{x_id}": {"get": {"parameters": []}}}
            }
        }
        self.assertIn("缺 in: path 参数 `x_id`", path_param_problems(missing)[0])

        wrong_in = {
            "a.yaml": {
                "paths": {
                    "/api/app/v1/x/{x_id}": {
                        "get": {
                            "parameters": [
                                {"name": "x_id", "in": "query", "required": True},
                            ]
                        }
                    }
                }
            }
        }
        self.assertIn("缺 in: path 参数 `x_id`", path_param_problems(wrong_in)[0])

        not_required = {
            "a.yaml": {
                "paths": {
                    "/api/app/v1/x/{x_id}": {
                        "get": {
                            "parameters": [
                                {"name": "x_id", "in": "path", "required": False},
                            ]
                        }
                    }
                }
            }
        }
        self.assertIn("未标 required: true", path_param_problems(not_required)[0])

        # path item 级共享参数必须被承认（不误报）
        shared = {
            "a.yaml": {
                "paths": {
                    "/api/app/v1/x/{x_id}": {
                        "parameters": [{"name": "x_id", "in": "path", "required": True}],
                        "get": {},
                    }
                }
            }
        }
        self.assertEqual(path_param_problems(shared), [])


if __name__ == "__main__":
    unittest.main()
