"""单接口页第 14 项「删除 / 撤回语义」不得对业务事实宣称物理删除（D-A-267）。

手册 3.1 十八项模板第 14 项要求写明删除 / 撤回语义。既有守卫链覆盖第 1 / 4 / 5 / 8 / 9 / 10 / 11 /
12 / 13 / 15 / 16 / 18 项（D-A-254 … D-A-266），**第 14 项始终无判据**。缺陷后果：规格 M030 口径
（处置流水与业务事实「只追加、不物理删除」、审计与统计不可回退）是本工程的删除基线；页面若写「本接口
物理删除消息行」而实现是软删除，第三方会按物理删除做备份 / 归档 / 合规评估，且「删除即不可恢复」的
承诺无法兑现。

判据口径（宁窄不宽，只守能机器判定的那一侧）：

1. 第 14 项**不得以肯定语气**宣称对业务事实做物理删除 / 永久删除；
2. 判定按**分句级**：分句内出现否定词（不 / 非 / 无 / 未 / 不可 / 而非 / 不是）即整句跳过——
   实测 `delete-api-*-v1-reports-report_id` 写「**撤回而非删除**：report 行保留并置为 withdrawn…
   （M030 行不可物理删除）」，首轮整句匹配会把它误判成「宣称物理删除」，分句级否定是必要条件；
3. **唯一豁免**：allowlist `notes` 含「草稿」的路由（`moment_draft`）。依据是数据面事实——迁移
   M027 的 `moment_draft` 表**没有** `status` / `deleted_at` / 审计列，草稿是可覆盖的单行暂存，
   不是业务事实，物理删除不破坏 M030「只追加」口径。豁免依据取自登记面 `notes` 而非路径字符串，
   避免路径改名让豁免静默失效。

实测（先测后施工，结论：**零违约**）：135 页中 **4 页**提及物理删除——`moment_drafts` 2 页（草稿，命中
豁免）与 `reports` 2 页（「撤回而非删除」，分句否定）。剔除这两类后**零页**对业务事实宣称物理删除，
故本轮**零页面改动**、零契约源改动，只把口径固化为判据。

不校验的部分（无机器可读登记面，机械比对必造假阳性，同 D-A-264 / 265 / 266 取舍）：软删除的具体
状态值（`status=deleted` / `removed` / `withdrawn` 等由各业务表自定）、撤回后字段取值、审计行措辞。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

LABEL_DELETION = "删除/撤回语义"
LABEL_PAIR = "路径与方法"

PAIR = re.compile(r"`(GET|POST|PUT|PATCH|DELETE)\s+(/api/[^`\s]+)`")
PATH_PARAM = re.compile(r"\{[^}]+\}")

PHYSICAL = ("物理删除", "永久删除")
NEGATIONS = ("不", "非", "无", "未", "不可", "而非", "不是")
CLAUSE_SPLIT = re.compile(r"[；。：（）()]")
DRAFT_MARK = "草稿"


def normalize(path: str) -> str:
    return PATH_PARAM.sub("{}", path)


def allowlist_notes() -> dict[tuple[str, str], str]:
    routes = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))["routes"]
    return {(r["method"].upper(), normalize(r["path"])): (r.get("notes") or "") for r in routes}


def parse_rows(text: str) -> dict[str, str]:
    """18 项模板表格 -> 「标签(去空格) -> 内容」，与 D-A-254 / 260 / 263 / 264 / 265 / 266 同口径。"""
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
    if len(found) != 1:
        return None
    return found[0][0].upper(), normalize(found[0][1])


def affirms_physical_delete(cell: str) -> bool:
    """分句级：分句内「物理删除 / 永久删除」前后紧邻否定词才算否定，否则视为肯定宣称。

    否定只看**措辞本身的否定**（如「不可物理删除」「不做物理删除」「而非物理删除」），
    不看分句内的任意否定词——否则「物理删除后不可恢复」会因「不可恢复」被误放过
    （首版即栽在这里：2 项自证判红失败）。
    """
    for clause in CLAUSE_SPLIT.split(cell):
        for word in PHYSICAL:
            start = clause.find(word)
            while start != -1:
                window = clause[max(0, start - 4):start]
                if not any(neg in window for neg in NEGATIONS):
                    return True
                start = clause.find(word, start + 1)
    return False


def check_page(text: str, stem: str, notes: str) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。磁盘扫描与负向自证共用。"""
    rows = parse_rows(text)
    if LABEL_DELETION not in rows:
        return [stem + ".md: 缺「" + LABEL_DELETION + "」项"]
    if not affirms_physical_delete(rows[LABEL_DELETION]):
        return []
    if DRAFT_MARK in notes:
        return []
    return [
        stem
        + ".md: 第 14 项以肯定语气宣称对业务事实物理删除（实际 "
        + repr(rows[LABEL_DELETION][:60])
        + "）；M030 口径要求只追加 / 软删除"
    ]


class RouteDocDeletionGuardTest(unittest.TestCase):
    # 第 14 项不得对业务事实宣称物理删除（草稿豁免，否定句放行）。

    def setUp(self):
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))
        self.notes = allowlist_notes()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.notes), 130, "allowlist 路由数异常")
        # 豁免面非空且已登记：草稿路由必须仍存在，否则豁免会变成空判据
        drafts = [k for k, v in self.notes.items() if DRAFT_MARK in v]
        self.assertGreaterEqual(len(drafts), 2, "草稿豁免面为空，判据可能已失效：" + repr(drafts))
        # 活体：两侧代表页各自命中
        by_stem = {p.stem: p for p in self.pages}
        draft_cell = parse_rows(by_stem["delete-api-app-v1-moment_drafts"].read_text(encoding="utf-8"))
        self.assertTrue(affirms_physical_delete(draft_cell[LABEL_DELETION]), "草稿页应命中物理删除措辞")
        report_cell = parse_rows(by_stem["delete-api-app-v1-reports-report_id"].read_text(encoding="utf-8"))
        self.assertIn("物理删除", report_cell[LABEL_DELETION], "reports 页应提及物理删除")
        self.assertFalse(
            affirms_physical_delete(report_cell[LABEL_DELETION]), "reports 页是「撤回而非删除」，必须判为否定"
        )

    def test_every_page_avoids_physical_delete_claims(self):
        problems: list[str] = []
        for page in self.pages:
            text = page.read_text(encoding="utf-8")
            pair = page_pair(text)
            if pair is None:
                problems.append(page.stem + ".md: 第 4 项无可解析二元组")
                continue
            if pair not in self.notes:
                problems.append(page.stem + ".md: 二元组 " + repr(pair) + " 未在 allowlist 登记")
                continue
            problems.extend(check_page(text, page.stem, self.notes[pair]))
        self.assertEqual(problems, [], chr(10).join(problems))


class RouteDocDeletionGuardSelfProofTest(unittest.TestCase):
    # 负向自证：宣称物理删除必须判红；否定句 / 草稿豁免 / 无措辞必须放行。

    def _page(self, cell: str, method: str = "DELETE") -> str:
        nl = chr(10)
        return (
            "| # | 项目 | 内容 |"
            + nl
            + "|---|---|---|"
            + nl
            + "| 4 | "
            + LABEL_PAIR
            + " | `"
            + method
            + " /api/app/v1/messages/{message_id}` |"
            + nl
            + "| 14 | "
            + LABEL_DELETION
            + " | "
            + cell
            + " |"
            + nl
        )

    def test_claiming_physical_delete_is_flagged(self):
        problems = check_page(self._page("直接物理删除消息行，不可恢复"), "p", "消息撤回")
        self.assertEqual(len(problems), 1)
        self.assertIn("物理删除", problems[0])

    def test_negated_physical_delete_passes(self):
        self.assertEqual(check_page(self._page("撤回而非删除：行保留（M030 行不可物理删除）"), "p", ""), [])

    def test_soft_delete_wording_passes(self):
        self.assertEqual(check_page(self._page("软删除：行保留 status=deleted，不覆盖原记录"), "p", "消息撤回"), [])

    def test_draft_exemption_passes(self):
        self.assertEqual(check_page(self._page("草稿行物理删除（草稿非业务事实）"), "p", "草稿清除：仅本人草稿"), [])

    def test_draft_exemption_requires_notes_mark(self):
        problems = check_page(self._page("草稿行物理删除（草稿非业务事实）"), "p", "无关备注")
        self.assertEqual(len(problems), 1)

    def test_no_deletion_wording_passes(self):
        self.assertEqual(check_page(self._page("无删除语义（纯读接口）"), "p", ""), [])

    def test_missing_row_is_flagged(self):
        page = (
            "| # | 项目 | 内容 |"
            + chr(10)
            + "|---|---|---|"
            + chr(10)
            + "| 4 | "
            + LABEL_PAIR
            + " | `DELETE /api/app/v1/messages/{message_id}` |"
            + chr(10)
        )
        problems = check_page(page, "p", "")
        self.assertEqual(len(problems), 1)
        self.assertIn("缺「" + LABEL_DELETION + "」项", problems[0])

    def test_permanent_delete_wording_is_flagged(self):
        problems = check_page(self._page("数据永久删除，不留痕"), "p", "")
        self.assertEqual(len(problems), 1)


if __name__ == "__main__":
    unittest.main()
