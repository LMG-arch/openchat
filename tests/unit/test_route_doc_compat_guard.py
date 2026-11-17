"""单接口页第 17 项「兼容策略」不得承诺破坏性变更，且必须写明策略（D-A-268）。

手册 3.1 十八项模板第 17 项要求写明兼容策略；`contracts/compat.baseline.json` + CK-12（契约 diff）
守住**契约源**不出现未登记破坏性变更，但**页面**这一层始终无判据（既有守卫覆盖第 1 / 4 / 5 / 8 / 9 /
10 / 11 / 12 / 13 / 14 / 15 / 16 / 18 项）。缺陷后果不对称：

- 页面写「后续将移除该字段」而实际受 SK-01 兼容承诺约束 → 第三方按页面判断不必兼容，客户端不做兜底；
- 页面**完全不写**兼容策略（空白 / 无实质内容）→ 第三方无从判断该路由的演进承诺，等于该列失效。

判据口径（宁窄不宽，只守能机器判定的两侧）：

1. 第 17 项**不得以肯定语气**承诺破坏性变更（删除 / 移除 / 重命名字段、破坏性、不兼容）；
   判定与 D-A-267 同口径：只看措辞紧邻 4 字窗口内的否定（`不破坏性`、`避免破坏性` 均为否定）；
2. 第 17 项**必须有实质内容**（去空白后 ≥ 4 字），不得空白或只写占位符。

实测（先测后施工，结论：**零违约**）：135 页第 17 项全部有实质内容（无一空白）；肯定语气承诺破坏性
变更的页面 **0 页**——唯一含「破坏性」字样的 `post-api-admin-v1-moderation-accounts-account_id-ban`
写的是「避免**破坏性**迁移」，属否定侧（首轮因否定词表缺「避免」被判 1 处假阳性，已补齐）。故本轮
**零页面改动**、零契约源改动，只把口径固化为判据。

不校验的部分（无机器可读登记面，机械比对必造假阳性，同 D-A-264 … D-A-267 取舍）：具体的演进承诺
措辞（「字段只增不改不删」「封闭清单不扩」「data 恒 null」「additive 扩展」都是合法写法）、
版本号变更窗口、弃用周期。只守「不得承诺破坏性变更」这一条硬线。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"

LABEL_COMPAT = "兼容策略"

BREAKING = (
    "删除字段",
    "移除字段",
    "去掉字段",
    "改名字段",
    "重命名字段",
    "删除该字段",
    "移除该字段",
    "移除响应",
    "删除响应",
    "破坏性",
    "不兼容",
)
NEGATIONS = ("不", "非", "无", "未", "不可", "禁止", "不得", "避免", "杜绝")
CLAUSE_SPLIT = re.compile(r"[；。：（）()]")
WINDOW = 5


def parse_rows(text: str) -> dict[str, str]:
    """18 项模板表格 -> 「标签(去空格) -> 内容」，与 D-A-254 … D-A-267 同口径。"""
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


def affirms_breaking(cell: str) -> bool:
    """分句级 + 紧邻窗口否定：措辞前 WINDOW 字内出现否定词才算否定。"""
    for clause in CLAUSE_SPLIT.split(cell):
        for word in BREAKING:
            start = clause.find(word)
            while start != -1:
                if not any(neg in clause[max(0, start - WINDOW):start] for neg in NEGATIONS):
                    return True
                start = clause.find(word, start + 1)
    return False


def check_page(text: str, stem: str) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。磁盘扫描与负向自证共用。"""
    rows = parse_rows(text)
    if LABEL_COMPAT not in rows:
        return [stem + ".md: 缺「" + LABEL_COMPAT + "」项"]
    cell = rows[LABEL_COMPAT]
    problems: list[str] = []
    if affirms_breaking(cell):
        problems.append(
            stem + ".md: 第 17 项以肯定语气承诺破坏性变更（实际 " + repr(cell[:60]) + "）"
        )
    if len(cell.replace(" ", "")) < 4:
        problems.append(stem + ".md: 第 17 项无实质内容（实际 " + repr(cell[:20]) + "）")
    return problems


class RouteDocCompatGuardTest(unittest.TestCase):
    # 第 17 项必须有实质内容且不得承诺破坏性变更。

    def setUp(self):
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        # 活体：否定侧代表页必须含「破坏性」但判为否定（防判据恒真）
        by_stem = {p.stem: p for p in self.pages}
        cell = parse_rows(
            by_stem["post-api-admin-v1-moderation-accounts-account_id-ban"].read_text(encoding="utf-8")
        )[LABEL_COMPAT]
        self.assertIn("破坏性", cell, "活体页应含「破坏性」字样")
        self.assertFalse(affirms_breaking(cell), "「避免破坏性迁移」必须判为否定")
        # 活体：肯定侧代表页含「只增不改不删」
        cell2 = parse_rows(by_stem["post-api-app-v1-messages"].read_text(encoding="utf-8"))[LABEL_COMPAT]
        self.assertIn("只增", cell2, "写路由活体页应写明只增口径")

    def test_every_page_compat_is_sound(self):
        problems: list[str] = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem))
        self.assertEqual(problems, [], chr(10).join(problems))


class RouteDocCompatGuardSelfProofTest(unittest.TestCase):
    # 负向自证：承诺破坏性变更 / 空白策略必须判红；合法措辞必须放行。

    def _page(self, cell: str) -> str:
        nl = chr(10)
        return (
            "| # | 项目 | 内容 |"
            + nl
            + "|---|---|---|"
            + nl
            + "| 17 | "
            + LABEL_COMPAT
            + " | "
            + cell
            + " |"
            + nl
        )

    def test_additive_wording_passes(self):
        self.assertEqual(check_page(self._page("MessageView 字段只增不改不删"), "p"), [])

    def test_negated_breaking_passes(self):
        self.assertEqual(check_page(self._page("不向 account 表新增列（避免破坏性迁移）"), "p"), [])

    def test_affirmative_breaking_is_flagged(self):
        problems = check_page(self._page("后续版本将重命名字段以简化结构"), "p")
        self.assertEqual(len(problems), 1)
        self.assertIn("破坏性变更", problems[0])

    def test_incompatible_claim_is_flagged(self):
        problems = check_page(self._page("本接口不做兼容承诺，属不兼容变更"), "p")
        self.assertEqual(len(problems), 1)

    def test_empty_cell_is_flagged(self):
        problems = check_page(self._page("  "), "p")
        self.assertEqual(len(problems), 1)
        self.assertIn("无实质内容", problems[0])

    def test_missing_row_is_flagged(self):
        page = "| # | 项目 | 内容 |" + chr(10) + "|---|---|---|" + chr(10) + "| 1 | 接口名称 | x |" + chr(10)
        problems = check_page(page, "p")
        self.assertEqual(len(problems), 1)
        self.assertIn("缺「" + LABEL_COMPAT + "」项", problems[0])

    def test_closed_list_wording_passes(self):
        self.assertEqual(check_page(self._page("ReportStatus 四态封闭清单不扩；撤回语义不放宽"), "p"), [])


if __name__ == "__main__":
    unittest.main()
