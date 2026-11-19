"""写接口 operation 必须精确 `$ref` 本文件的幂等键组件（D-A-316）。

手册 2.7 规定全部写接口必填 `X-Openchat-Idempotency-Key`。既有判据
`test_route_doc_idempotency_guard`（D-A-265）把「operation 是否引用幂等键」
压缩成一个布尔值，判定式是 `ref.rsplit("/", 1)[-1] == "idempotencyKey"`：

- 不校验引用是否指向**本文件**的 `#/components/parameters/idempotencyKey`——
  `other.yaml#/components/parameters/idempotencyKey` 或拼错前缀同样判真；
- 不校验组件定义本身：头名、`in: header`、`required: true`、
  `schema.$ref` 指向 `common.schema.json#/$defs/IdempotencyKey` 四要素都可漂移；
- 写 operation 内联一份同名请求头即可绕过组件，布尔面仍可能判真。

实测（先测后施工）：当前 88 个写 operation 全部精确引用组件，4 份含写接口的
OpenAPI 文档组件四要素齐全；`openchat.server.v1.yaml` 仅 GET，故无组件。
**零现存违约**，本轮把口径固化为判据，防的是后续回归。

判据：

1. 每份 `contracts/openapi/*.yaml` 中，POST / PUT / PATCH / DELETE operation 的
   `parameters` 必须**恰好一次**精确包含 `#/components/parameters/idempotencyKey`；
   违约点名「文件 / 方法 / 路径 / operationId / 实际引用」。
2. 含写 operation 的文档必须定义该组件，且四要素齐全：`name` 精确为
   `X-Openchat-Idempotency-Key`、`in: header`、`required: true`、
   `schema.$ref` 精确为 `../schemas/common.schema.json#/$defs/IdempotencyKey`。
3. 写 operation 不得内联声明同名请求头（大小写不敏感），避免双声明与绕过组件。
4. `common.schema.json#/$defs/IdempotencyKey` 必须存在且为有界字符串
   （`type: string`、`minLength >= 1`、有 `maxLength`）。
5. 扫描面非平凡 + 活体：≥5 份文档、≥88 个写 operation、≥4 份带组件文档，
   且必含 `sendMessage` / `issueAdminSession` / `registerRelayTunnel` 三个活体 operation。
6. 纯函数负向自证：缺参数、内联头、外部引用、组件缺失、四要素漂移都必须判红；
   仅 GET 的文档无组件必须放行（不逼 `server` 文档加无用组件）。

口径取舍（宁窄不宽，同 D-A-272 … 315）：只判「写方法必须带组件」，不判读方法
**不得**带——手册只说写接口必填，读接口是否需要幂等键属各接口业务口径，强行禁止
会制造伪缺口；内联头只在写 operation 上判红，因为它直接绕过组件定义。
"""

from __future__ import annotations

import json
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"
COMMON_SCHEMA = REPO_ROOT / "contracts" / "schemas" / "common.schema.json"

WRITE_METHODS = {"post", "put", "patch", "delete"}
METHODS = WRITE_METHODS | {"get", "head", "options", "trace"}
COMPONENT_REF = "#/components/parameters/idempotencyKey"
COMPONENT_KEY = "idempotencyKey"
HEADER_NAME = "X-Openchat-Idempotency-Key"
COMMON_REF = "../schemas/common.schema.json#/$defs/IdempotencyKey"

MIN_DOCS = 5
MIN_WRITE_OPS = 88
MIN_DOCS_WITH_COMPONENT = 4
LIVE_OPERATIONS = {"sendMessage", "issueAdminSession", "registerRelayTunnel"}


def iter_operations(doc: dict) -> list[tuple[str, str, dict]]:
    """返回 (小写方法, 路径, operation)；忽略非 HTTP 方法的兄弟键。"""
    found: list[tuple[str, str, dict]] = []
    for path, item in (doc.get("paths") or {}).items():
        if not isinstance(item, dict):
            continue
        for method, operation in item.items():
            if method.lower() not in METHODS or not isinstance(operation, dict):
                continue
            found.append((method.lower(), str(path), operation))
    return found


def component(doc: dict) -> dict | None:
    parameters = (doc.get("components") or {}).get("parameters") or {}
    value = parameters.get(COMPONENT_KEY)
    return value if isinstance(value, dict) else None


def parameter_refs(operation: dict) -> list[str]:
    refs: list[str] = []
    for parameter in operation.get("parameters") or []:
        if isinstance(parameter, dict):
            ref = parameter.get("$ref")
            if isinstance(ref, str):
                refs.append(ref)
    return refs


def is_inline_idempotency_header(parameter: dict) -> bool:
    return (
        str(parameter.get("in", "")).lower() == "header"
        and str(parameter.get("name", "")).lower() == HEADER_NAME.lower()
    )


def check_component(spec: dict | None) -> list[str]:
    """组件四要素；返回问题清单（空表示合格）。"""
    if spec is None:
        return ["缺少 components.parameters.idempotencyKey"]
    problems: list[str] = []
    if spec.get("name") != HEADER_NAME:
        problems.append("组件 name 应为 " + HEADER_NAME + "（实际 " + repr(spec.get("name")) + "）")
    if str(spec.get("in", "")).lower() != "header":
        problems.append("组件 in 应为 header（实际 " + repr(spec.get("in")) + "）")
    if spec.get("required") is not True:
        problems.append("组件 required 应为 true（实际 " + repr(spec.get("required")) + "）")
    schema_ref = (spec.get("schema") or {}).get("$ref")
    if schema_ref != COMMON_REF:
        problems.append(
            "组件 schema.$ref 应指向 " + COMMON_REF + "（实际 " + repr(schema_ref) + "）"
        )
    return problems


def audit_document(name: str, doc: dict) -> list[str]:
    """单份 OpenAPI 文档的幂等键引用审计；纯函数，供负向自证复用。"""
    problems: list[str] = []
    writes = [(m, p, o) for m, p, o in iter_operations(doc) if m in WRITE_METHODS]

    if writes:
        for issue in check_component(component(doc)):
            problems.append(name + " / " + issue)

    for method, path, operation in writes:
        label = (
            name
            + " / "
            + method.upper()
            + " "
            + path
            + " / "
            + str(operation.get("operationId", "<无 operationId>"))
        )
        refs = parameter_refs(operation)
        exact = refs.count(COMPONENT_REF)
        if exact == 0:
            near = [r for r in refs if r.rsplit("/", 1)[-1] == COMPONENT_KEY]
            detail = (" 近似引用 " + repr(near)) if near else (" 实际引用 " + repr(refs))
            problems.append(label + " 未精确引用 " + COMPONENT_REF + "；" + detail)
        elif exact > 1:
            problems.append(label + " 重复引用 " + COMPONENT_REF + " 共 " + str(exact) + " 次")

        inline = [
            parameter
            for parameter in (operation.get("parameters") or [])
            if isinstance(parameter, dict) and is_inline_idempotency_header(parameter)
        ]
        if inline:
            problems.append(label + " 内联声明了 " + HEADER_NAME + "，必须改用组件引用")

    return problems


def load_documents() -> dict[str, dict]:
    docs: dict[str, dict] = {}
    for path in sorted(OPENAPI_DIR.glob("*.yaml")):
        data = yaml.safe_load(path.read_text(encoding="utf-8"))
        if isinstance(data, dict):
            docs[path.name] = data
    return docs


def idempotency_key_schema() -> dict:
    data = json.loads(COMMON_SCHEMA.read_text(encoding="utf-8"))
    return (data.get("$defs") or {}).get("IdempotencyKey") or {}


class OpenApiIdempotencyRefGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.docs = load_documents()

    def test_every_write_operation_refs_component(self) -> None:
        problems: list[str] = []
        for name, doc in self.docs.items():
            problems.extend(audit_document(name, doc))
        self.assertEqual(problems, [], "\n".join(problems))

    def test_scan_surface_nontrivial_and_live(self) -> None:
        writes: list[tuple[str, str, dict]] = []
        with_component = 0
        for doc in self.docs.values():
            writes.extend(
                (m, p, o) for m, p, o in iter_operations(doc) if m in WRITE_METHODS
            )
            if component(doc) is not None:
                with_component += 1
        operations = {str(o.get("operationId")) for _, _, o in writes}
        self.assertGreaterEqual(len(self.docs), MIN_DOCS, "OpenAPI 文档数异常，扫描面可能已空")
        self.assertGreaterEqual(len(writes), MIN_WRITE_OPS, "写 operation 数异常")
        self.assertGreaterEqual(with_component, MIN_DOCS_WITH_COMPONENT, "带组件的文档数异常")
        self.assertTrue(
            LIVE_OPERATIONS <= operations,
            "缺少活体写 operation: " + repr(sorted(LIVE_OPERATIONS - operations)),
        )

    def test_component_free_read_only_document_is_allowed(self) -> None:
        # 活体：server 文档只有 GET，必须放行（防止判据逼迫添加无用组件）
        name = "openchat.server.v1.yaml"
        self.assertIn(name, self.docs)
        writes = [op for m, _, op in iter_operations(self.docs[name]) if m in WRITE_METHODS]
        self.assertEqual(writes, [], "server 文档出现写 operation，本用例前提失效")
        self.assertIsNone(component(self.docs[name]), "server 文档不应凭空出现幂等键组件")
        self.assertEqual(audit_document(name, self.docs[name]), [])

    def test_common_idempotency_key_schema_is_bounded_string(self) -> None:
        spec = idempotency_key_schema()
        self.assertTrue(spec, "common.schema.json 缺 $defs/IdempotencyKey")
        self.assertEqual(spec.get("type"), "string")
        self.assertGreaterEqual(int(spec.get("minLength", 0)), 1)
        self.assertIsInstance(spec.get("maxLength"), int)
        self.assertGreater(int(spec["maxLength"]), 0)

    # ---- 纯函数负向自证（不依赖改仓库文件）----

    def test_missing_parameter_is_red(self) -> None:
        doc = {
            "paths": {
                "/api/app/v1/messages": {
                    "post": {"operationId": "sendMessage", "parameters": []}
                }
            },
            "components": {"parameters": {COMPONENT_KEY: self.good_component()}},
        }
        problems = audit_document("probe.yaml", doc)
        self.assertTrue(any("未精确引用" in p for p in problems), problems)

    def test_inline_header_is_red(self) -> None:
        doc = {
            "paths": {
                "/api/app/v1/messages": {
                    "post": {
                        "operationId": "sendMessage",
                        "parameters": [
                            {"$ref": COMPONENT_REF},
                            {"name": HEADER_NAME.lower(), "in": "header"},
                        ],
                    }
                }
            },
            "components": {"parameters": {COMPONENT_KEY: self.good_component()}},
        }
        problems = audit_document("probe.yaml", doc)
        self.assertTrue(any("内联声明" in p for p in problems), problems)

    def test_foreign_or_misspelled_ref_is_red(self) -> None:
        for ref in (
            "other.yaml#/components/parameters/idempotencyKey",
            "#/components/parameters/idempotency_key",
        ):
            doc = {
                "paths": {
                    "/api/app/v1/messages": {
                        "post": {
                            "operationId": "sendMessage",
                            "parameters": [{"$ref": ref}],
                        }
                    }
                },
                "components": {"parameters": {COMPONENT_KEY: self.good_component()}},
            }
            problems = audit_document("probe.yaml", doc)
            self.assertTrue(any("未精确引用" in p for p in problems), (ref, problems))

    def test_missing_or_drifted_component_is_red(self) -> None:
        doc = {
            "paths": {
                "/api/app/v1/messages": {
                    "post": {"operationId": "sendMessage", "parameters": [{"$ref": COMPONENT_REF}]}
                }
            },
            "components": {"parameters": {}},
        }
        self.assertTrue(any("缺少 components" in p for p in audit_document("probe.yaml", doc)))

        drifters = [
            {**self.good_component(), "name": "X-Idempotency-Key"},
            {**self.good_component(), "in": "query"},
            {**self.good_component(), "required": False},
            {**self.good_component(), "schema": {"$ref": "#/$defs/IdempotencyKey"}},
        ]
        for spec in drifters:
            doc["components"]["parameters"] = {COMPONENT_KEY: spec}
            problems = audit_document("probe.yaml", doc)
            self.assertTrue(any("组件" in p for p in problems), (spec, problems))

    @staticmethod
    def good_component() -> dict:
        return {
            "name": HEADER_NAME,
            "in": "header",
            "required": True,
            "schema": {"$ref": COMMON_REF},
        }


if __name__ == "__main__":
    unittest.main()
