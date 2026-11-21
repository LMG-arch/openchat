"""`docs/api/index.md`「统一封装」行列出的 error 字段名必须与契约 schema 一致（D-A-354）。

`docs/api/index.md` §2「统一封装」行是第三方实现响应信封的直接依据，其中 `error`（…）段
列出了失败信封字段：code、message、details、retryable、doc_url。D-A-351 只对同一行的
`` `meta`（…） `` 段加了判据，**`error`（…）段此前无任何判据**：页面可把 `retryable` 写成
`retry_able`（第三方据此判断重试必然落空），既有门禁仍绿。

判据口径（宁窄不宽）：
1. 只认以 `统一封装` 开头的表格行，只取其 `` `error`（…） `` 段，按 `、` 切分字段；
2. 文档列出的每个字段必须是 `contracts/schemas/error.schema.json`
   `$defs.ErrorBody.properties` 的键（幽灵字段判红）；
3. schema `$defs.ErrorBody.required` 的每个字段必须出现在文档（漏必填判红）；
4. 文档字段不得重复；
5. 不强制列出可选字段（`details` / `retry_after_seconds`）——该行是速览，可选字段由契约与
   逐接口页承载；
6. 活体：schema 属性 ≥5、文档字段 ≥5、四个必填字段两侧均命中，防止句式改名后守卫恒真；
7. 纯函数自证：幽灵字段、漏必填字段、重复字段均判红并点名。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
ERROR_SCHEMA = REPO_ROOT / "contracts" / "schemas" / "error.schema.json"

ENVELOPE_ROW_PREFIX = "统一封装"
ERROR_SEGMENT = re.compile(r"`error`（([^）]*)）")
FIELD_TOKEN = re.compile(r"^[a-z][a-z0-9_]*$")
EXPECTED_MIN_FIELDS = 5
REQUIRED_ANCHORS = ("code", "message", "retryable", "doc_url")


def load_error_body() -> tuple[list[str], list[str]]:
    """读取契约中 ErrorBody 的属性名与必填名（保持 schema 内顺序）。"""
    document = json.loads(ERROR_SCHEMA.read_text(encoding="utf-8"))
    defs = document.get("$defs") or {}
    body = defs.get("ErrorBody")
    if not isinstance(body, dict):
        raise AssertionError("contracts/schemas/error.schema.json 缺少 $defs.ErrorBody")
    properties = body.get("properties")
    if not isinstance(properties, dict) or not properties:
        raise AssertionError("$defs.ErrorBody 缺少非空 properties")
    required = body.get("required")
    if not isinstance(required, list) or not required:
        raise AssertionError("$defs.ErrorBody 缺少非空 required")
    for name in required:
        if name not in properties:
            raise AssertionError(f"$defs.ErrorBody.required 含未登记属性：{name}")
    return list(properties.keys()), list(required)


def parse_error_fields(text: str) -> list[str]:
    """从 index.md「统一封装」行解析 `error`（…）段字段名。"""
    rows = [line for line in text.splitlines() if line.startswith(f"| {ENVELOPE_ROW_PREFIX}")]
    if len(rows) != 1:
        raise AssertionError(f"应为 1 行「{ENVELOPE_ROW_PREFIX}」表格行，实际 {len(rows)} 行")
    segments = ERROR_SEGMENT.findall(rows[0])
    if len(segments) != 1:
        raise AssertionError(
            f"「{ENVELOPE_ROW_PREFIX}」行应有 1 个 `error`（…）段，实际 {len(segments)} 个"
        )
    # 段内字段用「、」分隔，字段清单之后以「，」接说明文字（如「成功恒 null」）
    field_text = segments[0].split("，", 1)[0]
    raw_fields = [token.strip() for token in field_text.split("、")]
    fields = [token for token in raw_fields if token]
    for token in fields:
        if not FIELD_TOKEN.match(token):
            raise AssertionError(f"error 段出现非字段 token：{token!r}")
    return fields


def check_error_fields(
    listed: list[str],
    schema_properties: list[str],
    schema_required: list[str],
) -> list[str]:
    """纯函数：返回逐条违约描述；全部满足时返回空列表。"""
    violations: list[str] = []
    listed_set = set(listed)
    properties_set = set(schema_properties)

    seen: set[str] = set()
    for token in listed:
        if token in seen:
            violations.append(f"重复字段：{token}")
        seen.add(token)

    for token in sorted(listed_set - properties_set):
        violations.append(f"幽灵字段：文档写了 {token}，契约 $defs.ErrorBody 未登记")
    for token in schema_required:
        if token not in listed_set:
            violations.append(f"漏必填字段：契约 required 登记 {token}，文档 error 段未列出")
    return violations


class ApiIndexErrorFieldsGuardTest(unittest.TestCase):
    def test_index_error_fields_match_schema(self) -> None:
        text = INDEX.read_text(encoding="utf-8")
        listed = parse_error_fields(text)
        properties, required = load_error_body()
        violations = check_error_fields(listed, properties, required)
        self.assertEqual([], violations, "\n".join(violations))

    def test_scan_surface_is_live_and_non_trivial(self) -> None:
        text = INDEX.read_text(encoding="utf-8")
        listed = parse_error_fields(text)
        properties, required = load_error_body()
        self.assertGreaterEqual(len(properties), EXPECTED_MIN_FIELDS, "契约 ErrorBody 属性异常偏少")
        self.assertGreaterEqual(len(listed), EXPECTED_MIN_FIELDS, "文档 error 字段异常偏少")
        self.assertEqual(len(listed), len(set(listed)), "文档 error 字段存在重复")
        # 活体：必填字段必须真实出现在两侧，避免解析出空集合后恒真
        for anchor in REQUIRED_ANCHORS:
            self.assertIn(anchor, listed)
            self.assertIn(anchor, properties)
            self.assertIn(anchor, required)

    def test_pure_function_negative_self_check(self) -> None:
        properties = [
            "code",
            "message",
            "details",
            "retryable",
            "retry_after_seconds",
            "doc_url",
        ]
        required = ["code", "message", "retryable", "doc_url"]
        listed = ["code", "message", "details", "retryable", "doc_url"]
        self.assertEqual([], check_error_fields(listed, properties, required))

        ghost = ["code", "message", "details", "retry_able", "doc_url"]
        joined = "\n".join(check_error_fields(ghost, properties, required))
        self.assertIn("幽灵字段：文档写了 retry_able", joined)
        self.assertIn("漏必填字段：契约 required 登记 retryable", joined)

        missing = ["code", "message", "details", "retryable"]
        joined = "\n".join(check_error_fields(missing, properties, required))
        self.assertIn("漏必填字段：契约 required 登记 doc_url", joined)

        duplicated = listed + ["code"]
        joined = "\n".join(check_error_fields(duplicated, properties, required))
        self.assertIn("重复字段：code", joined)


if __name__ == "__main__":
    unittest.main()
