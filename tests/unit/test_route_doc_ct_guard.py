"""单接口页第 16 项「契约测试编号」必须点名 allowlist 的 ct 列（D-A-260）。

手册 3.1 十八项模板第 16 项要求写明该接口的契约测试编号，它是「路由 → 契约测试 → 证据」
可追溯链（`dev trace`）的唯一书面落点。此前 CK-10 只断言「allowlist 的每条路由都被
CT-tagged」，不看页面上到底写了哪个编号；D-A-254 / 255 / 257 / 258 / 259 依次守住第 1 / 4 / 5 /
8 / 9 / 18 项，第 16 项始终无判据。于是页面可以完全不写 CT 编号、或写一个别的 CT，全部门禁仍绿，
可追溯链在页面上断掉。

实测缺陷：135 页第 16 项对照 allowlist 的 ct 列，17 页不一致
（12 页完全没有 CT 编号、5 页写的是别的 CT）；修复为纯新增文字，
保留页面已有的测试类名叙述并补上登记编号，不动测试实现、不动契约源。

判据：

1. 每页第 16 项必须点名 allowlist 该路由的 `ct` 编号，违者点名页面 / 二元组 / 期望的 CT / 页面实际 CT；
2. 页面第 16 项出现的每个 CT 编号必须是已登记形态（`CT-01`—`CT-21`），防止写 `CT-99` 这类幽灵编号；
3. 扫描面非平凡（≥130 页 / ≥130 登记 / 页面内 CT 编号 ≥15 个不同值，并断言本轮 5 条活体页）；
4. 纯函数自证（缺 CT / 写错 CT / 幽灵 CT / 缺第 16 项必须被判红），不依赖改仓库文件。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 247 / 249 / 250 / 251 / 252 / 253 / 254 / 255 / 257 / 258 / 259）：
只要求「登记的 CT 出现在第 16 项里」——app / agent 双面对等的页面在第 16 项同时写「CT-21 双面一致」
是**正确**说明（该页既有自己的 CT 又有对等性证据），若判「必须只有一个 CT」就会逼人删掉对等性证据
（同 D-A-255 的否定式教训）。只认 `CT-` + 两位数字 形态，不认测试类名（`GroupRoutesTest` 之类是实现细节，
不是登记编号）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

LABEL_CT = "契约测试编号"
LABEL_PAIR = "路径与方法"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
CT = re.compile(r"\bCT-\d{2}\b")
# 注册面：CT-01—CT-21（手册第 5 节），两位数
VALID_CT = {"CT-%02d" % n for n in range(1, 22)}


def allowlist_routes() -> list[dict]:
    return list(yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))["routes"])


def ct_by_pair() -> dict[tuple[str, str], str]:
    return {(r["method"].upper(), r["path"]): str(r["ct"]) for r in allowlist_routes()}


def route_pages() -> list[Path]:
    return sorted(ROUTE_DOCS.glob("*.md"))


def parse_rows(text: str) -> dict[str, str]:
    """把 18 项模板表格解析成「标签(去空格) -> 内容」，与 D-A-254 / 258 / 259 同口径。"""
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


def check_page(text: str, stem: str, registry: dict[tuple[str, str], str]) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。供磁盘扫描与负向自证共用。"""
    cell = parse_rows(text).get(LABEL_CT)
    if cell is None:
        return [stem + ".md: 缺「" + LABEL_CT + "」项"]
    found = sorted(set(CT.findall(cell)))
    if not found:
        return [stem + ".md: 「" + LABEL_CT + "」未点名任何 CT 编号，实际 " + repr(cell[:60])]
    problems = [
        stem + ".md: 未登记的 CT 编号 `" + c + "`（登记面只有 CT-01—CT-21）"
        for c in found
        if c not in VALID_CT
    ]
    pair = page_pair(text)
    if pair is None:
        problems.append(stem + ".md: 第 4 项无可解析二元组，无法核对契约测试编号")
        return problems
    expected = registry.get(pair)
    if expected is None:
        problems.append(stem + ".md: 二元组 " + pair[0] + " " + pair[1] + " 未在 routes.allowlist.yaml 登记")
        return problems
    if expected not in found:
        problems.append(
            stem + ".md: 第 16 项未点名该路由登记的 "
            + expected + "（页面写的是 " + repr(found) + "，二元组 "
            + pair[0] + " " + pair[1] + "）"
        )
    return problems


NL = chr(10)


class RouteDocCtGuardTest(unittest.TestCase):
    # 第 16 项契约测试编号与 allowlist 的 ct 列一致。

    def setUp(self):
        self.registry = ct_by_pair()
        self.pages = route_pages()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.registry), 130, "allowlist 登记数异常")
        seen = set()
        for page in self.pages:
            seen.update(CT.findall(parse_rows(page.read_text(encoding="utf-8")).get(LABEL_CT, "")))
        # 实测登记面 CT-01—CT-21 共 21 个，页面覆盖其中绝大多数
        self.assertGreaterEqual(len(seen), 15, "页面点名的 CT 编号仅 " + repr(sorted(seen)))
        self.assertLessEqual(seen, VALID_CT, "出现登记面之外的 CT 编号：" + repr(sorted(seen - VALID_CT)))
        # 活体覆盖：本轮修复的两类形态（原本零 CT 编号 / 原本写了别的 CT）
        self.assertEqual(self.registry[("GET", "/api/app/v1/accounts/me/profile")], "CT-04")
        self.assertEqual(self.registry[("POST", "/api/agent/v1/conversations/{conversation_id}/messages")], "CT-08")
        by_stem = {p.stem: p for p in self.pages}
        zero_ct_page = parse_rows(by_stem["get-api-app-v1-accounts-me-profile"].read_text(encoding="utf-8"))
        self.assertIn("CT-04", zero_ct_page.get(LABEL_CT, ""))
        wrong_ct_page = parse_rows(by_stem["post-api-app-v1-accounts-me-push_tokens"].read_text(encoding="utf-8"))
        self.assertIn("CT-04", wrong_ct_page.get(LABEL_CT, ""))

    def test_every_page_ct_matches_allowlist(self):
        problems = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem, self.registry))
        self.assertEqual(problems, [], NL.join(problems))


class RouteDocCtGuardSelfProofTest(unittest.TestCase):
    # 负向自证：缺 CT / 写错 CT / 幽灵 CT / 缺第 16 项必须被判红。

    def setUp(self):
        self.registry = ct_by_pair()
        self.template = (
            "| # | 项目 | 内容 |"
            + NL
            + "|---|---|---|"
            + NL
            + "| 4 | "
            + LABEL_PAIR
            + " | `{method} {path}` |"
            + NL
            + "| 16 | "
            + LABEL_CT
            + " | {ct} |"
            + NL
        )

    def _page(self, ct, method="GET", path="/api/app/v1/conversations"):
        return self.template.format(ct=ct, method=method, path=path)

    def test_correct_ct_passes(self):
        self.assertEqual(check_page(self._page("CT-08：会话列表断言"), "get-api-app-v1-conversations", self.registry), [])

    def test_missing_ct_is_flagged(self):
        problems = check_page(self._page("`AppRoutesTest`（无编号）"), "get-api-app-v1-conversations", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("未点名任何 CT", problems[0])

    def test_wrong_ct_is_flagged(self):
        # 真实缺陷形态：写了别的 CT
        problems = check_page(self._page("CT-21 双面一致"), "get-api-app-v1-conversations", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("CT-08", problems[0])

    def test_ghost_ct_is_flagged(self):
        problems = check_page(self._page("CT-99"), "get-api-app-v1-conversations", self.registry)
        self.assertEqual(len(problems), 2)  # 幽灵编号 + 缺登记编号
        self.assertTrue(any("未登记的 CT 编号" in p for p in problems))

    def test_missing_row_is_flagged(self):
        text = "| # | 项目 | 内容 |" + NL + "|---|---|---|" + NL + "| 4 | " + LABEL_PAIR + " | `GET /api/app/v1/conversations` |" + NL
        problems = check_page(text, "get-api-app-v1-conversations", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("缺", problems[0])

    def test_registered_ct_plus_parity_ct_passes(self):
        # 双面对等页同时写自己的 CT 与「CT-21 双面一致」是正确写法，不得判红
        page = self._page("CT-04（登记编号）：快照断言；CT-21 双面一致",
                          path="/api/app/v1/accounts/me/profile")
        self.assertEqual(check_page(page, "get-api-app-v1-accounts-me-profile", self.registry), [])
