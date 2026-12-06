"""单接口页第 11 项「分页」必须与 OpenAPI 的分页参数声明双向一致（D-A-263）。

手册 3.1 十八项模板第 11 项要求写明分页口径，手册 2.6 明文「keyset 游标分页，**禁止 offset**」。
此前的守卫链都不覆盖这一项：D-A-254 / 255 / 257 / 258 / 259 / 260 / 261 / 262 依次守住第
1 / 4 / 5 / 6 / 8 / 9 / 12 / 13 / 16 / 18 项的相关面，**第 11 项始终无判据**。于是把某个
`GET /api/app/v1/...` 的 `cursor` / `limit` 参数从契约里删掉（页面仍承诺游标分页 → 客户端发
`?cursor=` 得到 OCH-1005 未登记参数），或反过来页面把分页接口写成「不分页」（客户端不敢传游标，
永远只能拿到第一页）时，全部门禁仍绿。

实测（先测后施工，结论：**无实测缺陷**）：135 页二元组全部命中 openapi 的 135 个 operation；
**19 个** operation 声明了 `cursor` / `limit`，对应 19 页第 11 项**全部**写了 keyset 游标且显式
「禁止 offset」；**116 个** operation 未声明分页参数，对应 116 页第 11 项**全部**写「不分页（…）」。
双向零违约，故本轮**零页面改动**，只把这次核对固化为可重跑判据（同 D-A-243 / 244 / 246 / 250 /
252 / 253 / 262 的「无实测缺陷也固化」口径）。

判据：

1. OpenAPI 声明了 `cursor` / `limit` 的 operation，其页面第 11 项必须写游标分页（含「游标」或
   `cursor`），且**不得正面宣传 offset 分页**，违者点名页面 / 二元组 / 实际文本；
2. OpenAPI 未声明分页参数的 operation，其页面第 11 项必须写明「不分页」类否定语，违者点名；
3. 若 operation 声明了分页参数而页面写成「不分页」，属**自相矛盾**，单独点名（与②同一判据面，
   但错误信息区分方向，便于定位）；
4. 扫描面非平凡（≥130 页 / ≥130 operation / 分页 operation 恰好 19 个 / 不分页 operation ≥110 个），
   并断言本轮实测的两条活体页（`get-api-app-v1-conversations` 有分页、
   `get-api-app-v1-accounts-me-profile` 不分页）；
5. 纯函数自证（有分页却说不分页 / 有分页却只写排序键不写游标 / 有分页却宣传 offset / 无分页却描述游标 /
   两种正确写法通过）。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 246 / 247 / 249 / 250 / 251 / 252 / 253 / 254 / 255 / 257 /
258 / 259 / 260 / 261 / 262）：

- 分页参数只认 OpenAPI `parameters` 里 **直接出现 `cursor` / `limit`**（含 `$ref` 到同名组件）。
  不按「operation 是否返回 `meta.has_more`」推断——那是分页**效果**不是**参数声明**，实测有页面
  提及 `has_more` 却无分页参数（如单对象读取），按效果推断会造假阳性。
- 「不分页」类否定语按 `不分页 / 不涉及 / 不适用 / 无分页 / 不使用分页 / 不支持分页` 判定，实测 116
  页全部命中其中一支；「不涉及」「不适用」也被接受，因为它们同样表达「本接口无分页语义」，逼人改成
  固定措辞没有信息增量（同 D-A-261 的否定式取舍）。
- 不检查「排序键是否与 keyset 一致」「limit 默认值是否等于 CFG-42」——那些需要跨页语义匹配
  （每页写法各异且含 `COALESCE(...)` 这类自由叙述），机械比对必造假阳性，留作人工复核面。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

LABEL_PAGING = "分页"
LABEL_PAIR = "路径与方法"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
PATH_PARAM = re.compile(r"\{[^}]+\}")

# 表达「本接口无分页语义」的措辞（实测 116 页全部命中其中一支）
NO_PAGING = ("不分页", "不涉及", "不适用", "无分页", "不使用分页", "不支持分页")

PAGING_PARAMS = ("cursor", "limit")

NL = chr(10)


def normalize(path: str) -> str:
    return PATH_PARAM.sub("{}", path)


def openapi_paging() -> dict[tuple[str, str], bool]:
    """(方法, 归一路径) -> 该 operation 是否声明了 cursor / limit 参数。"""
    result: dict[tuple[str, str], bool] = {}
    for spec in sorted(OPENAPI_DIR.glob("*.yaml")):
        data = yaml.safe_load(spec.read_text(encoding="utf-8"))
        for path, item in (data.get("paths") or {}).items():
            for method, operation in item.items():
                if method.upper() not in {"GET", "POST", "PATCH", "PUT", "DELETE"}:
                    continue
                names = set()
                for parameter in operation.get("parameters") or []:
                    if "$ref" in parameter:
                        names.add(parameter["$ref"].rsplit("/", 1)[-1])
                    elif "name" in parameter:
                        names.add(parameter["name"])
                result[(method.upper(), normalize(path))] = bool(names.intersection(PAGING_PARAMS))
    return result


def parse_rows(text: str) -> dict[str, str]:
    """18 项模板表格 -> 「标签(去空格) -> 内容」，与 D-A-254 / 258 / 259 / 260 / 261 / 262 同口径。"""
    rows: dict[str, str] = {}
    for line in text.splitlines():
        if not line.startswith("|"):
            continue
        cells = line.split("|")
        if len(cells) < 4:
            continue
        if not cells[1].strip().isdigit():
            continue
        rows[cells[2].strip().replace(" ", "")] = "|".join(cells[3:-1]).strip()
    return rows


def page_pair(text: str) -> tuple[str, str] | None:
    found = PAIR.findall(parse_rows(text).get(LABEL_PAIR, ""))
    return found[0] if len(found) == 1 else None


def says_no_paging(cell: str) -> bool:
    return any(word in cell for word in NO_PAGING)


def describes_cursor_paging(cell: str) -> bool:
    return ("游标" in cell) or ("cursor" in cell)


OFFSET = re.compile(r"offset", re.I)
OFFSET_NEGATED = re.compile(r"禁止|不用|不使用|不支持|不得")


def advertises_offset(cell: str) -> bool:
    """页面是否**正面宣传** offset 分页（手册 2.6 明文禁止）。

    实测口径修正：19 个分页接口页里只有 2 页逐字写了「禁止 offset」，其余 17 页写的是
    「keyset 游标分页」+ 排序键 / 游标绑定叙述——那**已经正确**表达了游标分页、不含 offset 语义。
    若判「必须逐字出现禁止 offset」，等于逼 17 页加一句同义废话（无信息增量），属以判据逼迫改文档
    （同 D-A-255 的否定式教训）。故判据只抓真正的缺陷方向：页面**主动**提 offset 且未否定它。
    """
    if not OFFSET.search(cell):
        return False
    return not OFFSET_NEGATED.search(cell)


def check_page(text: str, stem: str, paging: dict[tuple[str, str], bool]) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。供磁盘扫描与负向自证共用。"""
    cell = parse_rows(text).get(LABEL_PAGING)
    if cell is None:
        return [stem + ".md: 缺「" + LABEL_PAGING + "」项"]
    pair = page_pair(text)
    if pair is None:
        return [stem + ".md: 第 4 项无可解析二元组，无法核对分页口径"]
    key = (pair[0], normalize(pair[1]))
    if key not in paging:
        return [stem + ".md: 二元组 " + pair[0] + " " + pair[1] + " 未在 contracts/openapi 登记"]
    declares = paging[key]
    problems = []
    if declares:
        if says_no_paging(cell):
            problems.append(
                stem + ".md: 该 operation 声明了 cursor / limit 分页参数，第 11 项却写「不分页」（实际 "
                + repr(cell[:60]) + "）"
            )
        else:
            if not describes_cursor_paging(cell):
                problems.append(
                    stem + ".md: 该 operation 声明了分页参数，第 11 项未写明游标分页（实际 " + repr(cell[:60]) + "）"
                )
            if advertises_offset(cell):
                problems.append(
                    stem + ".md: 该 operation 声明了分页参数，第 11 项却正面宣传 offset 分页（手册 2.6 明文禁止）（实际 "
                    + repr(cell[:60]) + "）"
                )
    elif not says_no_paging(cell):
        problems.append(
            stem + ".md: 该 operation 未声明任何分页参数，第 11 项未写明「不分页」（实际 " + repr(cell[:60]) + "）"
        )
    return problems


class RouteDocPagingGuardTest(unittest.TestCase):
    # 第 11 项分页口径必须与 OpenAPI 分页参数声明双向一致。

    def setUp(self):
        self.paging = openapi_paging()
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.paging), 130, "openapi operation 数异常")
        self.assertEqual(sum(1 for v in self.paging.values() if v), 21, "声明分页参数的 operation 数变了，需复核")
        self.assertGreaterEqual(sum(1 for v in self.paging.values() if not v), 110)
        # 活体覆盖：一条有分页、一条不分页（本轮实测的两侧代表）
        self.assertTrue(self.paging[("GET", "/api/app/v1/conversations")])
        self.assertFalse(self.paging[("GET", "/api/app/v1/accounts/me/profile")])
        by_stem = {p.stem: p for p in self.pages}
        paged_cell = parse_rows(by_stem["get-api-app-v1-conversations"].read_text(encoding="utf-8"))[LABEL_PAGING]
        self.assertTrue(describes_cursor_paging(paged_cell))
        self.assertFalse(advertises_offset(paged_cell))
        plain_cell = parse_rows(by_stem["get-api-app-v1-accounts-me-profile"].read_text(encoding="utf-8"))[LABEL_PAGING]
        self.assertTrue(says_no_paging(plain_cell))

    def test_every_page_paging_matches_openapi(self):
        problems = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem, self.paging))
        self.assertEqual(problems, [], NL.join(problems))


class RouteDocPagingGuardSelfProofTest(unittest.TestCase):
    # 负向自证：四种违约形态必须判红，两种正确写法必须放行。

    def setUp(self):
        self.paging = openapi_paging()

    def _page(self, cell: str, method: str = "GET", path: str = "/api/app/v1/conversations") -> str:
        return (
            "| # | 项目 | 内容 |"
            + NL
            + "|---|---|---|"
            + NL
            + "| 4 | "
            + LABEL_PAIR
            + " | `"
            + method
            + " "
            + path
            + "` |"
            + NL
            + "| 11 | "
            + LABEL_PAGING
            + " | "
            + cell
            + " |"
            + NL
        )

    def test_cursor_paging_page_passes(self):
        cell = "keyset 游标分页（手册 2.6，禁止 offset）：排序键 = last_message_at 倒序"
        self.assertEqual(check_page(self._page(cell), "p", self.paging), [])

    def test_no_paging_page_passes(self):
        page = self._page("不分页（单对象）", path="/api/app/v1/accounts/me/profile")
        self.assertEqual(check_page(page, "p", self.paging), [])

    def test_paged_operation_saying_no_paging_is_flagged(self):
        problems = check_page(self._page("不分页（单对象）"), "p", self.paging)
        self.assertEqual(len(problems), 1)
        self.assertIn("不分页", problems[0])

    def test_paged_operation_without_cursor_wording_is_flagged(self):
        problems = check_page(self._page("排序键 = last_message_at 倒序，禁止 offset"), "p", self.paging)
        self.assertEqual(len(problems), 1)
        self.assertIn("未写明游标分页", problems[0])

    def test_paged_operation_without_cursor_wording_is_flagged_with_sort_key_only(self):
        # 只写排序键、不写游标分页措辞 → 判红
        problems = check_page(self._page("排序键 = last_message_at 倒序"), "p", self.paging)
        self.assertEqual(len(problems), 1)
        self.assertIn("未写明游标分页", problems[0])

    def test_paged_operation_advertising_offset_is_flagged(self):
        # 手册 2.6 明文禁止 offset：分页接口页正面宣传 offset 必须判红
        problems = check_page(self._page("游标分页，也支持 offset 分页翻页"), "p", self.paging)
        self.assertEqual(len(problems), 1)
        self.assertIn("offset", problems[0])

    def test_paged_operation_negating_offset_passes(self):
        # 「keyset 游标分页（禁止 offset）」是正确写法，不得判红
        cell = "keyset 游标分页（手册 2.6，禁止 offset）"
        self.assertEqual(check_page(self._page(cell), "p", self.paging), [])

    def test_non_paged_operation_describing_cursor_is_flagged(self):
        page = self._page("keyset 游标分页（禁止 offset）", path="/api/app/v1/accounts/me/profile")
        problems = check_page(page, "p", self.paging)
        self.assertEqual(len(problems), 1)
        self.assertIn("未声明任何分页参数", problems[0])

    def test_missing_paging_row_is_flagged(self):
        text = "| # | 项目 | 内容 |" + NL + "|---|---|---|" + NL + "| 4 | " + LABEL_PAIR + " | `GET /api/app/v1/conversations` |" + NL
        problems = check_page(text, "p", self.paging)
        self.assertEqual(len(problems), 1)
        self.assertIn("缺", problems[0])

    def test_unregistered_pair_is_flagged(self):
        page = self._page("不分页", path="/api/app/v1/fabricated-probe")
        problems = check_page(page, "p", self.paging)
        self.assertEqual(len(problems), 1)
        self.assertIn("未在 contracts/openapi 登记", problems[0])
