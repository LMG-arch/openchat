"""`docs/api/index.md` 速览「统一封装」行点名的 meta 字段必须在契约里登记（D-A-283）。

背景：`docs/api/index.md` 第 2 节「统一约定速览」的「统一封装」行是**全局承诺**：
成功失败同一三段结构 `data` / `meta` / `error`，其中 `meta` 明确列举 8 个字段
（`request_id`、`api_version`、`server_seq`、`server_id`、`cursor`、`has_more`、
`next_cursor`、`rate_limit`），并声明「缺省省略不填假值」。

既有判据对这一行的覆盖是空的：
- `test_api_index_header_name_guard`（D-A-282）：只扫 `X-Openchat-*` **头名**；
- `test_api_index_link_guard`（D-A-273）/ `test_api_index_route_pair_guard`（D-A-275）：
  链接完整性与「方法 + 路径」二元组；
- `test_docs_cfg_reference_guard`（D-A-274）/ `test_docs_config_name_guard`（D-A-245）：
  `CFG-n` 与 `OCH_*` 变量名；
- `test_route_doc_*`（D-A-254 … 281）：单接口页 18 项模板，不覆盖 index.md 速览。

**唯独速览里点名的 meta 字段名无人核**。实测取证（先测后施工）：在「统一封装」行的
meta 清单末尾插入 `ghost_probe_meta` → `test_api_index_header_name_guard` +
`test_route_doc_header_name_guard` + `test_route_doc_header_guard` + `test_docs_api` +
`test_api_index_link_guard` + `test_api_index_route_pair_guard` +
`test_docs_cfg_reference_guard` + `test_docs_config_name_guard` 共 **38 项全部 OK**。

后果：速览承诺一个契约里不存在的 meta 字段，按速览实现的第三方会去解它（永远缺失，
只能填假值或抛异常）；反向（契约有、速览写错名，如把 `server_seq` 写成 `server_sequence`）
同样静默——第三方拿不到单调序号，顺序 / 冲突 / 游标判断全部失去依据。
契约 `contracts/schemas/envelope.schema.json` 的 `$defs.Meta` 是唯一真相源
（8 个属性，`request_id` / `api_version` 必填）。

判据：

1. 速览「统一封装」行解析出的每个 meta 字段名，必须命中 `$defs.Meta.properties`；
   幽灵字段实名点名并附已登记清单；
2. 扫描面非平凡 + **活体**：解析出的字段 ≥8、契约属性 ≥8、两侧同时在场
   （`request_id` / `api_version` / `server_seq` / `rate_limit`）；
3. 纯函数负向自证：幽灵判红 / 合法放行 / 短横线写法必须跳过（防把描述文字当字段）。

口径取舍（宁窄不宽，同 D-A-272 … 282）：
- 只解析「统一封装」行 `meta`（…）括号内的顿号清单，且只收 `^[a-z][a-z0-9_]*$` 形态的
  token。实测该括号内除 8 个字段外只有「缺省省略不填假值」一句中文说明，收窄后不会漏判；
- 不判必填性 / 可空性 / 省略语义是否一致：速览是中文摘要（「缺省省略不填假值」），
  契约是 `required` 数组与类型约束，两侧表达力不对等，宽口径必然大量假阳性
  （同 D-A-279 / 280 / 281 / 282）；
- 不判 `data` / `error` 段（它们不是可枚举字段清单，且 `data` 形态由各 operation
  schema 决定），本判据只守可枚举的 `meta`。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
ENVELOPE = REPO_ROOT / "contracts" / "schemas" / "envelope.schema.json"

OVERVIEW_ROW = re.compile(r"^\|\s*统一封装\s*\|(?P<row>.*)$", re.MULTILINE)
META_BLOCK = re.compile(r"`meta`（(?P<body>[^）]*)）")
FIELD_TOKEN = re.compile(r"^[a-z][a-z0-9_]*$")
FIELD_SPLIT = re.compile(r"[、，,]")

MIN_FIELDS = 8
MIN_REGISTERED = 8

LIVE_FIELDS = ("request_id", "api_version", "server_seq", "rate_limit")


def registered_meta_fields(envelope_path: Path = ENVELOPE) -> set[str]:
    """契约 `$defs.Meta.properties` 的字段名集合（唯一真相源）。"""
    data = json.loads(envelope_path.read_text(encoding="utf-8"))
    meta = data["$defs"]["Meta"]
    return set(meta.get("properties", {}))


def overview_meta_fields(index_path: Path = INDEX) -> list[str]:
    """速览「统一封装」行里 meta 括号清单中的字段名（保序去重）。"""
    text = index_path.read_text(encoding="utf-8")
    rows = OVERVIEW_ROW.findall(text)
    if not rows:
        return []
    body = META_BLOCK.search(rows[0])
    if not body:
        return []
    # 清单分隔符实测有两种：顿号「、」与全角逗号「，」（最后一个字段之后紧跟
    # 「，缺省省略不填假值」的说明），两种都按分隔符切开，再只收纯字段名形态。
    fields: list[str] = []
    for raw in FIELD_SPLIT.split(body.group("body")):
        token = raw.strip().strip("`").strip()
        if FIELD_TOKEN.match(token) and token not in fields:
            fields.append(token)
    return fields


def meta_field_problems(fields: list[str], registered: set[str]) -> list[str]:
    """幽灵字段判红；纯函数便于自证。"""
    return [f"速览承诺 meta 字段 `{name}`，契约 $defs.Meta 里没有" for name in fields
            if name not in registered]


THREE_SECTION_ANCHOR = "三段结构"
SECTION_LABELS = ("`data`", "`meta`", "`error`")


def three_section_problems(index_text: str) -> list[str]:
    """「统一封装」行必须声明 data / meta / error 三段结构，缺一即点名（D-A-503）。

    旧判据只断言全文任意位置出现 `meta`，路由链接 `/api/server/v1/metadata`
    即可满足；本函数把观察面收窄到首个「统一封装」行，结构承诺缺失时响亮失败。
    """
    rows = OVERVIEW_ROW.findall(index_text)
    if not rows:
        return ["速览缺少「统一封装」行"]
    row = rows[0]
    problems: list[str] = []
    if THREE_SECTION_ANCHOR not in row:
        problems.append("「统一封装」行缺少「三段结构」声明")
    problems.extend(
        f"「统一封装」行缺少 {label} 段" for label in SECTION_LABELS if label not in row
    )
    return problems


class ApiIndexMetaFieldGuardTest(unittest.TestCase):
    def test_overview_meta_fields_registered_in_contract(self):
        fields = overview_meta_fields()
        registered = registered_meta_fields()
        problems = meta_field_problems(fields, registered)
        self.assertEqual(
            problems, [],
            "docs/api/index.md 速览「统一封装」行的 meta 字段必须在契约 "
            "`$defs.Meta.properties` 里登记；已登记：" + ", ".join(sorted(registered)),
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        fields = overview_meta_fields()
        registered = registered_meta_fields()
        self.assertGreaterEqual(len(fields), MIN_FIELDS, f"速览 meta 字段解析到 {len(fields)} 个，疑似解析失效")
        self.assertGreaterEqual(len(registered), MIN_REGISTERED, f"契约 meta 属性只读到 {len(registered)} 个，疑似读空")
        for name in LIVE_FIELDS:
            self.assertIn(name, fields, f"活体字段 {name} 未从速览解析到，判据可能空转")
            self.assertIn(name, registered, f"活体字段 {name} 不在契约 $defs.Meta 里，守卫基准已漂移")
        self.assertEqual(
            three_section_problems(INDEX.read_text(encoding="utf-8")), [],
            "index.md「统一封装」行必须声明 data / meta / error 三段结构",
        )

    def test_three_section_negative_selfcheck(self):
        row = "| 统一封装 | 成功失败同一三段结构：`data`（…）/ `meta`（…）/ `error`（…） |"
        self.assertEqual(three_section_problems(row), [])
        missing_error = row.replace("`error`", "ERROR")
        self.assertEqual(len(three_section_problems(missing_error)), 1)
        self.assertIn("`error`", three_section_problems(missing_error)[0])
        no_anchor = row.replace("三段结构", "封装")
        self.assertEqual(len(three_section_problems(no_anchor)), 1)
        self.assertIn("三段结构", three_section_problems(no_anchor)[0])
        self.assertEqual(three_section_problems("| 别的 | 内容 |"), ["速览缺少「统一封装」行"])

    def test_pure_function_negative_selfcheck(self):
        registered = {"request_id", "api_version", "server_seq"}
        self.assertEqual(meta_field_problems(["request_id", "server_seq"], registered), [])
        ghosts = meta_field_problems(["request_id", "ghost_probe_meta"], registered)
        self.assertEqual(len(ghosts), 1)
        self.assertIn("ghost_probe_meta", ghosts[0])
        # 短横线 / 中文描述形态不是字段名，解析时必须跳过
        self.assertEqual(meta_field_problems([], registered), [])
        self.assertEqual(
            [t for t in ("server-seq", "缺省省略不填假值", "data.items") if FIELD_TOKEN.match(t)],
            [],
            "短横线 / 中文说明 / 带点路径都不是 meta 字段名，必须跳过",
        )
        # 空登记表时任何字段都判红（防「登记表读空 → 恒真」）
        self.assertEqual(len(meta_field_problems(["request_id"], set())), 1)


if __name__ == "__main__":
    unittest.main()
