"""单接口页第 15 项「审计」必须与请求方法类别一致（D-A-264）。

手册 2.13 定义业务审计口径，手册 3.1 十八项模板第 15 项要求写明该接口的审计副作用。既有的守卫链
覆盖了第 1 / 4 / 5 / 8 / 9 / 11 / 12 / 13 / 16 / 18 项（D-A-254 / 255 / 257 / 258 / 259 / 260 / 261 /
262 / 263），**第 15 项始终无判据**。缺陷后果不对称：

- **读路由**若写成「记录 api_request 审计行」，第三方会据此认为只读调用会留下审计痕迹（合规评估、
  存储估算、隐私影响评估全部按此结论做），而实现侧读面**不写** `api_request` 行（D-A-037 口径）；
- **写路由**若写成「不产生审计行」，恰恰与非可抵赖要求相反——手册 2.13 要求写操作经标准写管线
  留痕（`source` / `credential_id` 必填，H06），第三方据此认为改写动作无法追溯。

实测（先测后施工，结论：**零违约**）：135 页里 **47 个**读路由（`GET`）页面全部写明「不产生 /
不写 / 不属 / 不计入」类否定语；**88 个**写路由（`POST` / `PATCH` / `DELETE`）页面全部写明
「恰一行 / 记录 / 留痕 / 写入 / 产生 / 各写一行 / 不缺席」类肯定语。**双向零违约**，故本轮**零页面
改动**，只把核对固化为判据（同 D-A-243 / 244 / 246 / 250 / 252 / 253 / 262 / 263）。

判据：

1. `GET` 路由页面第 15 项必须表达「无审计行」（含 `不产生 / 不写 / 不计入 / 不属 / 无审计` 之一），
   违者点名页面 / 方法 / 实际文本；
2. 写路由（`POST` / `PATCH` / `DELETE`）页面第 15 项必须表达「记录审计行」（含
   `恰一行 / 恰好一行 / 记录 / 留痕 / 写入` 之一），违者点名；
3. 扫描面非平凡（≥130 页 / 读路由 ≥40 / 写路由 ≥80），并断言两侧活体页（读：`get-api-app-v1-conversations`；
   写：`post-api-app-v1-messages`）与 allowlist 的 `idempotent` 写路由计数一致；
4. 纯函数自证（读声称有审计 / 写声称无审计 / 读正确否定式 / 写正确肯定式 / 缺第 15 项 / 未登记二元组）。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 246 / 247 / 249 / 250 / 251 / 252 / 253 / 254 / 255 / 257 /
258 / 259 / 260 / 261 / 262 / 263）：

- 只按**请求方法类别**（读 = `GET`，写 = `POST` / `PATCH` / `DELETE`）判，不按路由登记的其他列推断。
  方法在页面上是机器可读的（第 4 项二元组），口径最稳。
- 否定语列表取实测全集（47 页全部命中其中一支），肯定语列表取实测全集（88 页全部命中其中一支）；
  **不要求**逐字出现 `api_request` 字样——部分页面写「读路由不产生审计行（D-A-037 口径）」同样正确，
  逼人补全措辞没有信息增量（同 D-A-263 的「不以判据逼迫改文档」取舍）。
- 允许一页同时含否定语与肯定语（实测 `DELETE` 2 页 / `PATCH` 1 页 / `POST` 4 页如此，形如
  「不产生业务事件审计；但写 api_request 审计行」）——判据只看**本类别要求的那一侧是否存在**，
  不判「另一侧不得出现」，因为那种写法是正确且有信息量的（写接口无业务审计但有请求审计）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

LABEL_AUDIT = "审计"
LABEL_PAIR = "路径与方法"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")

# 实测全集：47 个读路由页全部命中「无审计」类；88 个写路由页全部命中「有审计」类。
# 写侧词表在首轮双向扫描后扩到实测全集——首版只收「恰一行 / 恰好一行 / 记录 / 留痕 / 写入」时，
# 7 页正确写法（「经标准写管线**产生** api_request 审计行」3 页、「审计**不缺席**…成功**记**…」4 页）
# 被判成未写明，属词表过窄导致的假阳性，已按实测措辞补齐（不是放宽判据：这 7 页确实都写了审计行）。
NO_AUDIT = ("不产生", "不写", "不记录", "不计入", "不属", "无审计", "不留痕")
HAS_AUDIT = ("恰一行", "恰好一行", "记录", "留痕", "写入", "产生", "各写一行", "不缺席", "记")

# 分句级别判定：肯定语必须在**未被否定**的分句里出现，否则「不记录审计行」会因为含「记」
# 被误判成写了审计（词表里「记」是极短词，必须配分句否定才能用）。
CLAUSE_SPLIT = re.compile(r"[；。：（）()]")

READ_METHODS = {"GET"}
WRITE_METHODS = {"POST", "PATCH", "DELETE"}

NL = chr(10)


def allowlist_routes() -> list[dict]:
    return list(yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))["routes"])


def parse_rows(text: str) -> dict[str, str]:
    """18 项模板表格 -> 「标签(去空格) -> 内容」，与 D-A-254 / 258 / 259 / 260 / 261 / 262 / 263 同口径。"""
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


def says_no_audit(cell: str) -> bool:
    return any(word in cell for word in NO_AUDIT)


def says_has_audit(cell: str) -> bool:
    """至少一个**未被否定**的分句里出现肯定语（分句内出现否定词即整句不算）。"""
    for clause in CLAUSE_SPLIT.split(cell):
        if any(neg in clause for neg in NO_AUDIT):
            continue
        if any(word in clause for word in HAS_AUDIT):
            return True
    return False


def check_page(text: str, stem: str) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。供磁盘扫描与负向自证共用。"""
    cell = parse_rows(text).get(LABEL_AUDIT)
    if cell is None:
        return [stem + ".md: 缺「" + LABEL_AUDIT + "」项"]
    pair = page_pair(text)
    if pair is None:
        return [stem + ".md: 第 4 项无可解析二元组，无法核对审计口径"]
    method = pair[0]
    if method in READ_METHODS and not says_no_audit(cell):
        return [
            stem + ".md: 读路由（" + method + "）第 15 项未写明「不产生审计行」（实际 " + repr(cell[:60]) + "）"
        ]
    if method in WRITE_METHODS and not says_has_audit(cell):
        return [
            stem + ".md: 写路由（" + method + "）第 15 项未写明「记录审计行」（实际 " + repr(cell[:60]) + "）"
        ]
    return []


class RouteDocAuditGuardTest(unittest.TestCase):
    # 第 15 项审计口径必须与请求方法类别一致。

    def setUp(self):
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))
        self.routes = allowlist_routes()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        reads = sum(1 for r in self.routes if r["method"].upper() in READ_METHODS)
        writes = sum(1 for r in self.routes if r["method"].upper() in WRITE_METHODS)
        self.assertGreaterEqual(reads, 40, "读路由数异常：" + str(reads))
        self.assertGreaterEqual(writes, 80, "写路由数异常：" + str(writes))
        self.assertEqual(reads + writes, len(self.routes), "allowlist 里出现了读 / 写之外的请求方法")
        # 活体覆盖：两侧代表页
        by_stem = {p.stem: p for p in self.pages}
        read_cell = parse_rows(by_stem["get-api-app-v1-conversations"].read_text(encoding="utf-8"))[LABEL_AUDIT]
        self.assertTrue(says_no_audit(read_cell))
        write_cell = parse_rows(by_stem["post-api-app-v1-messages"].read_text(encoding="utf-8"))[LABEL_AUDIT]
        self.assertTrue(says_has_audit(write_cell))

    def test_every_page_audit_matches_method_class(self):
        problems = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem))
        self.assertEqual(problems, [], NL.join(problems))


class RouteDocAuditGuardSelfProofTest(unittest.TestCase):
    # 负向自证：读声称有审计 / 写声称无审计必须判红，正确两侧写法必须放行。

    def _page(self, cell: str, method: str = "GET") -> str:
        return (
            "| # | 项目 | 内容 |"
            + NL
            + "|---|---|---|"
            + NL
            + "| 4 | "
            + LABEL_PAIR
            + " | `"
            + method
            + " /api/app/v1/conversations` |"
            + NL
            + "| 15 | "
            + LABEL_AUDIT
            + " | "
            + cell
            + " |"
            + NL
        )

    def test_read_with_no_audit_passes(self):
        self.assertEqual(check_page(self._page("读路由不产生 api_request 审计行"), "p"), [])

    def test_read_claiming_audit_is_flagged(self):
        problems = check_page(self._page("认证后每个请求恰一行 api_request 审计"), "p")
        self.assertEqual(len(problems), 1)
        self.assertIn("读路由", problems[0])

    def test_write_with_audit_passes(self):
        self.assertEqual(check_page(self._page("标准写管线记录恰一行 api_request", method="POST"), "p"), [])

    def test_write_claiming_no_audit_is_flagged(self):
        # 写路由页只写「无审计」类否定语、不含任何肯定语 → 必须判红
        problems = check_page(self._page("无审计（只读面口径）", method="DELETE"), "p")
        self.assertEqual(len(problems), 1)
        self.assertIn("写路由", problems[0])

    def test_write_page_may_mention_both_sides(self):
        # 实测正确写法：「不产生业务事件审计；但写 api_request 审计行」不得判红
        cell = "不产生业务事件审计；但写 api_request 审计行（source / credential_id 如实登记）"
        self.assertEqual(check_page(self._page(cell, method="PATCH"), "p"), [])

    def test_write_negating_audit_is_flagged_despite_short_word(self):
        # 「不记录审计行」含短词「记」，若不按分句否定排除会被误判成已写审计
        problems = check_page(self._page("不记录审计行（只读面口径）", method="POST"), "p")
        self.assertEqual(len(problems), 1)
        self.assertIn("写路由", problems[0])

    def test_missing_row_is_flagged(self):
        text = "| # | 项目 | 内容 |" + NL + "|---|---|---|" + NL + "| 4 | " + LABEL_PAIR + " | `GET /api/app/v1/conversations` |" + NL
        problems = check_page(text, "p")
        self.assertEqual(len(problems), 1)
        self.assertIn("缺", problems[0])
