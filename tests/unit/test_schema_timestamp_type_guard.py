"""契约 schema 的时间戳字段必须使用共享 `Timestamp` 类型（D-A-315）。

手册 2.9 规定全平台时间统一为 RFC 3339 UTC、毫秒精度：
`contracts/schemas/common.schema.json#/$defs/Timestamp` 同时声明 `format: date-time`
与 `^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$` 形态；实现侧
`UtcClock.now()`（`SqliteDatabase.kt:386`）恰好按该形态产出。

缺陷面：若某个 `*_at` 字段退化成裸 `{"type": "string"}`，OpenAPI / JSON Schema 的
下游消费端（SDK 生成器、请求校验、Mock 服务）就只看到「任意字符串」——毫秒精度、
UTC 时区、可解析性全部丢失；而契约校验（CK-01）只查结构与 `$ref` 可解析，
不查**字段类型是否指向共享时间类型**，因此整条守卫链全绿。

实测（先测后施工，真实缺陷）：18 份 schema 的 53 个时间戳字段中，**4 个**是裸字符串——
`governance.schema.json` 的 `resolved_at` / `banned_at` / `lifted_at` / `blocked_at`；
其余 49 个已指向 `Timestamp`，或（`relay.lease_expires_at`）内联声明 `format: date-time`。
已按最保守方案把 4 个字段改为与 `Timestamp` 逐字等价的内联 `format` + 毫秒 `pattern`
（CHG-027，纯语义约束补齐、无字段增删）。不写 `$ref`：CK-12 会把引用记为类型表达式
变更并判破坏性（手册 7.1 需升主版本），内联等价约束指纹仍为 `string`。

判据：

1. 所有 `*_at` / `timestamp` / `created` / `updated` 属性必须直接或经
   `anyOf` / `oneOf` / `allOf` 指向 `$defs/Timestamp`，或内联声明 `format: date-time`；
   违约逐条点名「schema 文件 / 字段名 / 实际类型片段」。
2. 扫描面非平凡 + 活体：≥18 份 schema、≥50 个时间戳属性，且必含
   `banned_at` / `lease_expires_at` / `created_at` / `expires_at` 四个活体字段。
3. 纯函数负向自证：裸字符串判红、可空 `Timestamp` 引用放行、内联 `date-time` 放行、
   缺类型空 schema 判红（不依赖改仓库文件）。

口径取舍（宁窄不宽，同 D-A-272 … 314）：

- 只判命名形如时间戳的字段（`*_at` / `timestamp` / `created` / `updated`）——按名字判定是
  可机器执行的最小口径；不按 description 语义猜（自由文本推断必造假阳性）。
- 不要求 `_id` 字段全部指向 `UuidV7`：`device_id` / `credential_id` / `request_id` /
  `trace_id` / `account_id`（`uuid@serverId` 复合形态）是**非全局 UUID** 的透明标识，
  强行要求会逼人改错契约。
- 接受内联 `format: date-time`（relay 面的既有写法，收窄到 `Timestamp` 的毫秒 pattern
  属另一处独立取舍，本轮不扩大改动面）。
"""

from __future__ import annotations

import json
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SCHEMA_DIR = REPO_ROOT / "contracts" / "schemas"

TIMESTAMP_KEYS = {"timestamp", "created", "updated"}
LIVE_PROPS = {"banned_at", "lease_expires_at", "created_at", "expires_at"}
MIN_FILES = 18
MIN_PROPS = 50


def walk_properties(node: object, out: list[tuple[str, dict]]) -> None:
    """收集 schema 中的全部 (属性名, 属性 schema)，不区分嵌套层级。"""
    if isinstance(node, dict):
        props = node.get("properties")
        if isinstance(props, dict):
            for name, sub in props.items():
                if isinstance(sub, dict):
                    out.append((name, sub))
        for value in node.values():
            walk_properties(value, out)
    elif isinstance(node, list):
        for value in node:
            walk_properties(value, out)


def is_timestamp_type(spec: dict) -> bool:
    """属性 schema 是否声明了共享 Timestamp 引用或内联 date-time 格式。"""
    if "Timestamp" in str(spec.get("$ref", "")):
        return True
    if spec.get("format") == "date-time":
        return True
    for key in ("anyOf", "oneOf", "allOf"):
        subs = spec.get(key) or []
        if any(is_timestamp_type(sub) for sub in subs if isinstance(sub, dict)):
            return True
    return False


def is_timestamp_name(name: str) -> bool:
    return name.endswith("_at") or name in TIMESTAMP_KEYS


def timestamp_fields() -> list[tuple[str, str, dict]]:
    """返回真实仓里全部时间戳属性的 (文件名, 字段名, 属性 schema)。"""
    found: list[tuple[str, str, dict]] = []
    for path in sorted(SCHEMA_DIR.glob("*.json")):
        data = json.loads(path.read_text(encoding="utf-8"))
        props: list[tuple[str, dict]] = []
        walk_properties(data, props)
        for name, spec in props:
            if is_timestamp_name(name):
                found.append((path.name, name, spec))
    return found


class SchemaTimestampTypeGuardTest(unittest.TestCase):
    def test_timestamp_fields_use_shared_type(self) -> None:
        fields = timestamp_fields()
        bad = [
            f"{file} / {name} / {json.dumps(spec, ensure_ascii=False)[:120]}"
            for file, name, spec in fields
            if not is_timestamp_type(spec)
        ]
        self.assertEqual(bad, [], "时间为裸字符串的字段必须改为 Timestamp 引用")

    def test_scan_surface_nontrivial_and_live(self) -> None:
        files = sorted(SCHEMA_DIR.glob("*.json"))
        fields = timestamp_fields()
        self.assertGreaterEqual(len(files), MIN_FILES)
        self.assertGreaterEqual(len(fields), MIN_PROPS)
        names = {name for _, name, _ in fields}
        self.assertTrue(
            LIVE_PROPS <= names,
            f"缺少活体时间戳字段: {sorted(LIVE_PROPS - names)}",
        )

    def test_live_fields_resolve_to_timestamp_type(self) -> None:
        by_name = {name: spec for _, name, spec in timestamp_fields()}
        for name in LIVE_PROPS:
            with self.subTest(field=name):
                self.assertTrue(is_timestamp_type(by_name[name]))

    def test_bare_string_is_rejected(self) -> None:
        self.assertFalse(is_timestamp_type({"type": "string"}))
        self.assertFalse(
            is_timestamp_type({"anyOf": [{"type": "string"}, {"type": "null"}]})
        )

    def test_nullable_timestamp_reference_is_accepted(self) -> None:
        self.assertTrue(
            is_timestamp_type(
                {
                    "anyOf": [
                        {"$ref": "common.schema.json#/$defs/Timestamp"},
                        {"type": "null"},
                    ]
                }
            )
        )

    def test_inline_datetime_format_is_accepted(self) -> None:
        self.assertTrue(
            is_timestamp_type({"type": "string", "format": "date-time"})
        )
        self.assertTrue(
            is_timestamp_type(
                {
                    "anyOf": [
                        {"type": "string", "format": "date-time"},
                        {"type": "null"},
                    ]
                }
            )
        )

    def test_missing_schema_shape_is_rejected(self) -> None:
        self.assertFalse(is_timestamp_type({}))
        self.assertFalse(
            is_timestamp_type({"anyOf": [{"type": "null"}]})
        )


if __name__ == "__main__":
    unittest.main()
