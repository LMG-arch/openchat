"""`docs/api/index.md`「统一封装」行列出的 meta 字段名必须与契约 schema 逐字一致（D-A-351）。

`docs/api/index.md` §2「统一封装」行是第三方实现响应信封的直接依据，其中 `meta`（…）段
列出了 8 个字段：request_id、api_version、server_seq、server_id、cursor、has_more、
next_cursor、rate_limit。既有守卫只核路径 / 方法 / 头名 / CFG 名 / 错误码 / 规模数字等
（D-A-272…348），**没有**任何判据核这一行字段名与 `contracts/schemas/envelope.schema.json`
`$defs.Meta.properties` 是否一致；页面可写出契约中不存在的字段（第三方据此实现必然落空），
或漏掉契约字段（第三方实现缺字段），既有门禁仍绿。实测当前 8 项与 schema 逐字一致——
本轮只补判据，零文档 / 契约改动。

判据口径（宁窄不宽）：
1. 只认以 `统一封装` 开头的表格行，只取其 `` `meta`（…） `` 段，按 `、` 切分字段；
2. 字段集合必须与 `$defs.Meta.properties` **完全相等**（多写 = 幽灵字段判红，少写 = 漏登判红），
   且不得重复；
3. 行 / 段必须命中、两侧规模非平凡（≥8），防止句式被改名后守卫恒真；
4. 纯函数自证：幽灵字段、漏字段、重复字段均判红并点名。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
ENVELOPE_SCHEMA = REPO_ROOT / "contracts" / "schemas" / "envelope.schema.json"

META_ROW_PREFIX = "统一封装"
META_SEGMENT = re.compile(r"`meta`（([^）]*)）")
FIELD_TOKEN = re.compile(r"^[a-z][a-z0-9_]*$")
EXPECTED_MIN_FIELDS = 8


def load_meta_properties() -> list[str]:
    """读取契约中 Meta 的登记属性名（保持 schema 内顺序）。"""
    document = json.loads(ENVELOPE_SCHEMA.read_text(encoding="utf-8"))
    defs = document.get("$defs") or {}
    meta = defs.get("Meta")
    if not isinstance(meta, dict):
        raise AssertionError("contracts/schemas/envelope.schema.json 缺少 $defs.Meta")
    properties = meta.get("properties")
    if not isinstance(properties, dict) or not properties:
        raise AssertionError("$defs.Meta 缺少非空 properties")
    return list(properties.keys())


def parse_meta_fields(text: str) -> list[str]:
    """从 index.md「统一封装」行解析 `meta`（…）段字段名。"""
    rows = [line for line in text.splitlines() if line.startswith(f"| {META_ROW_PREFIX}")]
    if len(rows) != 1:
        raise AssertionError(f"应为 1 行「{META_ROW_PREFIX}」表格行，实际 {len(rows)} 行")
    segments = META_SEGMENT.findall(rows[0])
    if len(segments) != 1:
        raise AssertionError(f"「{META_ROW_PREFIX}」行应有 1 个 `meta`（…）段，实际 {len(segments)} 个")
    # 段内字段用「、」分隔，字段清单之后以「，」接说明文字（如「缺省省略不填假值」）
    field_text = segments[0].split("，", 1)[0]
    raw_fields = [token.strip() for token in field_text.split("、")]
    fields = [token for token in raw_fields if token]
    for token in fields:
        if not FIELD_TOKEN.match(token):
            raise AssertionError(f"meta 段出现非字段 token：{token!r}")
    return fields


def check_meta_fields(listed: list[str], schema_properties: list[str]) -> list[str]:
    """纯函数：返回逐条违约描述；完全一致时返回空列表。"""
    violations: list[str] = []
    listed_set = set(listed)
    schema_set = set(schema_properties)

    seen: set[str] = set()
    for token in listed:
        if token in seen:
            violations.append(f"重复字段：{token}")
        seen.add(token)

    for token in sorted(listed_set - schema_set):
        violations.append(f"幽灵字段：文档写了 {token}，契约 $defs.Meta 未登记")
    for token in sorted(schema_set - listed_set):
        violations.append(f"漏登字段：契约登记 {token}，文档 meta 段未列出")
    return violations


class ApiIndexMetaFieldsGuardTest(unittest.TestCase):
    def test_index_meta_fields_match_schema(self) -> None:
        text = INDEX.read_text(encoding="utf-8")
        listed = parse_meta_fields(text)
        expected = load_meta_properties()
        violations = check_meta_fields(listed, expected)
        self.assertEqual([], violations, "\n".join(violations))

    def test_scan_surface_is_live_and_non_trivial(self) -> None:
        text = INDEX.read_text(encoding="utf-8")
        listed = parse_meta_fields(text)
        expected = load_meta_properties()
        self.assertGreaterEqual(len(expected), EXPECTED_MIN_FIELDS, "契约 Meta 属性异常偏少")
        self.assertGreaterEqual(len(listed), EXPECTED_MIN_FIELDS, "文档 meta 字段异常偏少")
        self.assertEqual(len(listed), len(set(listed)), "文档 meta 字段存在重复")
        # 活体：关键字段必须真实出现在两侧，避免解析出空集合后恒真
        for anchor in ("request_id", "api_version", "rate_limit"):
            self.assertIn(anchor, listed)
            self.assertIn(anchor, expected)

    def test_pure_function_negative_self_check(self) -> None:
        schema = ["request_id", "api_version", "server_seq", "server_id", "cursor", "has_more", "next_cursor", "rate_limit"]
        self.assertEqual([], check_meta_fields(list(schema), schema))

        ghost = ["request_id", "api_ver", "server_seq", "server_id", "cursor", "has_more", "next_cursor", "rate_limit"]
        joined = "\n".join(check_meta_fields(ghost, schema))
        self.assertIn("幽灵字段：文档写了 api_ver", joined)
        self.assertIn("漏登字段：契约登记 api_version", joined)

        missing = [token for token in schema if token != "has_more"]
        joined = "\n".join(check_meta_fields(missing, schema))
        self.assertIn("漏登字段：契约登记 has_more", joined)

        duplicated = schema + ["cursor"]
        joined = "\n".join(check_meta_fields(duplicated, schema))
        self.assertIn("重复字段：cursor", joined)


if __name__ == "__main__":
    unittest.main()
