"""单接口页第 7 项「响应字段」点名的类型必须在契约 `$defs` 里存在（D-A-280）。

背景：第 7 项是第三方**唯一**能看到「这接口返回什么」的地方。守卫链已覆盖 18 项中的绝大部分
（D-A-254 … D-A-279），其中 D-A-279 给第 6 项「请求字段」补了「字段名必须在契约入参里」，
但第 7 项的**类型名本身**一直无人核。

实测取证（先测后施工）：把 `get-api-app-v1-conversations.md` 第 7 项的
`` `ConversationSummary` `` 改成根本不存在的 `` `GhostProbeView` `` →
`test_docs_api` + `test_route_doc_response_guard` + `test_route_doc_pair_guard` +
`test_route_doc_ct_guard` + `test_openapi_ref_guard` 共 **34 项全部 OK**。

后果：页面承诺一个契约里不存在的响应结构，第三方照它写的解析器**没有任何依据**——字段集、
类型、可空性全靠猜；反向（契约有、页面写错名）同样是静默的。

判据：

1. 页面第 7 项里以反引号大写驼峰形态出现的**类型名**，必须命中 `contracts/schemas/*.json`
   的 `$defs` 键集合（跨全部 schema 文件）；幽灵类型逐页点名；
2. 扫描面非平凡 + **活体**：`$defs` ≥120、页面点名的类型名 ≥100、必须含已登记组合
   （`ConversationSummary` 与 `MessageView` 两侧在场）；
3. 纯函数负向自证：幽灵类型判红 / 合法类型放行 / 小写字段名与非类型 token 必须跳过。

口径取舍（实测否决的宽口径，本轮最有信息量的取舍）：
- **不要求**「页面点名的类型 == operation 200 响应 data 的直接类型」。实测该宽口径报 **11 页
  假阳性**：列表页的 data 是 `ConversationListPage` / `MessageHistoryPage` / `SearchPage` /
  `SyncPage` / `UsagePage` / `WebhookDeliveryListPage` / `WebhookSubscriptionListPage`，
  而页面第 7 项正确地描述的是**页内 items 的元素类型**（`ConversationSummary` / `MessageView` /
  `SyncChange` / `UsageRequestView` / `WebhookDeliveryView` / `WebhookSubscriptionView`）。
  逼页面改写成包装类型是**降级**——那会让读者以为整个响应就是一个 item。宽口径会逼改 11 页
  合法文档而零信息增量（同 D-A-262 / 265 / 274 / 277 / 279 教训）；
- 只判「类型名存在」，不判字段集是否逐一列出——页面是给人读的摘要，不必穷举契约字段；
- 只扫第 7 项，不扫正文叙述里顺带提到的类型名。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
SCHEMAS_DIR = REPO_ROOT / "contracts" / "schemas"

# 类型名形态：反引号包裹的大写驼峰（`ConversationSummary`），排除 `data` / `meta` 这类小写字段
TYPE_NAME = re.compile(r"`([A-Z][A-Za-z0-9]*)`")

MIN_DEFS = 120
MIN_TYPE_NAMES = 100

LIVE_TYPES = ("ConversationSummary", "MessageView")


def cell(text: str, index: str) -> str | None:
    for line in text.splitlines():
        parts = line.split("|")
        if len(parts) > 3 and parts[1].strip() == index:
            return parts[3]
    return None


def schema_defs() -> set[str]:
    names: set[str] = set()
    for path in sorted(SCHEMAS_DIR.glob("*.json")):
        doc = json.loads(path.read_text(encoding="utf-8"))
        names.update((doc.get("$defs") or {}).keys())
    return names


def type_problems(pages: list[tuple[str, str]], defs: set[str]) -> list[str]:
    """逐页核对第 7 项点名的类型名。纯函数，供负向自证复用。"""
    problems: list[str] = []
    for name, text in pages:
        content = cell(text, "7")
        if content is None:
            continue
        for type_name in sorted(set(TYPE_NAME.findall(content))):
            if type_name not in defs:
                problems.append(f"{name}: 第 7 项点名 `{type_name}`，契约 $defs 里没有")
    return problems


class RouteDocResponseTypeGuardTest(unittest.TestCase):
    def setUp(self):
        self.defs = schema_defs()
        self.pages = [
            (p.name, p.read_text(encoding="utf-8")) for p in sorted(ROUTE_DOCS.glob("*.md"))
        ]

    def test_every_response_type_is_registered(self):
        self.assertGreaterEqual(len(self.defs), MIN_DEFS, "$defs 规模异常：" + str(len(self.defs)))
        problems = type_problems(self.pages, self.defs)
        self.assertEqual(problems, [], "页面响应类型未登记：\n" + "\n".join(problems))

    def test_scan_surface_is_not_trivial_and_alive(self):
        total = 0
        pages_with_types = 0
        for _name, text in self.pages:
            names = set(TYPE_NAME.findall(cell(text, "7") or ""))
            if names:
                pages_with_types += 1
                total += len(names)
        self.assertGreaterEqual(
            pages_with_types, 100, "有类型名的页面过少：" + str(pages_with_types)
        )
        self.assertGreaterEqual(total, MIN_TYPE_NAMES, "可判定类型名过少：" + str(total))
        for live in LIVE_TYPES:
            self.assertIn(live, self.defs, "活体类型已不在契约 $defs：" + live)

    def test_detection_is_self_proving(self):
        """纯函数自证：幽灵类型判红 / 合法放行 / 小写与非类型 token 必须跳过。"""
        defs = {"ConversationSummary", "MessageView"}
        good = [("a.md", "| 7 | 响应字段 | `data`：`MessageView`——id / content |")]
        self.assertEqual(type_problems(good, defs), [])

        ghost = [("a.md", "| 7 | 响应字段 | `data`：`GhostProbeView`——id |")]
        problems = type_problems(ghost, defs)
        self.assertEqual(len(problems), 1)
        self.assertIn("GhostProbeView", problems[0])

        # 小写字段名（`data` / `content`）不是类型名，必须跳过
        fields_only = [("a.md", "| 7 | 响应字段 | `data`：`MessageView`——`content` / `id` |")]
        self.assertEqual(type_problems(fields_only, defs), [])

        # 多个类型名同时出现时逐一核对
        multi = [("a.md", "| 7 | 响应字段 | `data`：`MessageView`；`meta`：`PageMeta` |")]
        problems = type_problems(multi, defs)
        self.assertEqual(len(problems), 1)
        self.assertIn("PageMeta", problems[0])


if __name__ == "__main__":
    unittest.main()
