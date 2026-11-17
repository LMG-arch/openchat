"""`docs/api/routes/*.md` 单接口文档的「路径与方法」必须与 allowlist 逐条一致（D-A-254）。

已有判据覆盖的接口文档面（都不碰页面**内容**）：
- `test_docs_api_route_doc_completeness`（T-P5-05）只断言 18 项标签齐全、逐项非空；
- CK-07 只比对「allowlist ↔ `docs/api/routes/` 文件名集合」（`route_doc_rel` 的 slug）；
- `test_docs_api_paths_guard`（D-A-244）/ `test_docs_api_methods_guard`（D-A-249）只扫
  **`docs/*.md` 顶层**（`DOCS.glob("*.md")`），**135 个单接口页一个都没进扫描面**。

于是 `docs/api/routes/` 里「路径与方法」这一行**无任何判据**：把
`get-api-app-v1-conversations.md` 的第 4 项改成 `POST /api/app/v1/fabricated`，
或把已登记接口的方法写成同前缀的另一方法时，**全部门禁仍是绿的**——而这 135 个页面
是「12.4 每个资源补齐契约信息」的唯一书面载体，第三方照它写请求只会收到 404 / 405。
第 8 项里就地叙述的 `OCH-xxxx` 同理（D-A-225 的文档守卫也只扫 `docs/*.md` 顶层）。

判据（先测后施工：实测 135 个页面 135 个二元组**全部已登记**、页面文件名与内容二元组
**逐页相等**、页面里的 CLI 名 **135/135 命中** allowlist `cli` 列、页面里的错误码
34 个不同码**全部已登记** → 当前无实测缺陷，本轮只补判据，零文档改动）：

1. 每页第 4 项必须恰好含 **一个** `(方法, 路径)` 二元组，且与**文件名 slug** 相等、
   且命中 allowlist 登记对 —— 违者点名文件名与二元组；
2. 每页第 18 项必须点名 allowlist 的 `cli` 命令名（该列非空）—— 违者点名命令名；
3. 页面内出现的每个 `OCH-xxxx` 必须在 `contracts/errors.yaml` 登记；
4. 扫描面非平凡（页数 / 二元组数与 allowlist 规模一致）——防止把目录扫空后恒真；
5. 纯函数自证（虚构二元组 / 虚构错误码必须被判红），不依赖改仓库文件。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 247 / 249 / 250 / 251 / 252 / 253）：
- 只认第 4 项（手册 4.2 模板的「路径与方法」）里的**反引号**二元组；其余字段里偶发的路径碎片
  （第 16 项的 `server/jvm/...` 源码路径、第 13 项的事件名）不是路径声明，按它们判红等于
  逼人删掉正确说明；
- 不做「第 8 项错误码 ↔ 第 4 项接口」的语义匹配（一个接口列十几个码，机械匹配必造假阳性），
  只查「码是否登记」；
- 不查 FG / CT 编号是否出现在页面标题或第 1 / 16 项：实测 92 / 17 页写法是叙述式（如
  「移除成员」而非 `FG-10`），那是措辞不是缺陷。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
ERRORS = REPO_ROOT / "contracts" / "errors.yaml"

# 手册 4.2 模板第 4 项 / 第 18 项的标签（去掉空格后比对）
LABEL_PAIR = "路径与方法"
LABEL_CLI = "对应CLI命令"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
CODE = re.compile(r"OCH-\d{4}")
ROW = re.compile(r"^\|\s*(\d+)\s*\|\s*([^|]+?)\s*\|\s*(.*?)\s*\|\s*$")


def allowlist_routes() -> list[dict]:
    doc = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return list(doc["routes"])


def registered_pairs() -> set[tuple[str, str]]:
    return {(r["method"].upper(), r["path"]) for r in allowlist_routes()}


def registered_codes() -> set[str]:
    doc = yaml.safe_load(ERRORS.read_text(encoding="utf-8"))
    return {str(e["code"]) for e in doc["errors"]}


def route_pages() -> list[Path]:
    return sorted(ROUTE_DOCS.glob("*.md"))


def parse_rows(text: str) -> dict[str, str]:
    """把 18 项模板表格解析成「标签 → 内容」（标签去空格，便于稳定比对）。"""
    rows: dict[str, str] = {}
    for line in text.splitlines():
        m = ROW.match(line)
        if m:
            rows[m.group(2).replace(" ", "")] = m.group(3)
    return rows


def slug(method: str, path: str) -> str:
    """与 `openchatctl.ck_checks.route_doc_rel` 逐字同形的文件名 slug。"""
    body = path.strip("/").replace("/", "-").replace("{", "").replace("}", "")
    return f"{method.lower()}-{body}"


def check_page(text: str, stem: str, pairs: set[tuple[str, str]]) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。供磁盘扫描与自证共用。"""
    problems: list[str] = []
    rows = parse_rows(text)
    pair_cell = rows.get(LABEL_PAIR)
    if pair_cell is None:
        return [f"{stem}.md: 缺「{LABEL_PAIR}」项"]
    found = PAIR.findall(pair_cell)
    if len(found) != 1:
        problems.append(f"{stem}.md: 「{LABEL_PAIR}」必须恰好含一个二元组，实际 {found}")
        return problems
    method, path = found[0]
    if (method, path) not in pairs:
        problems.append(f"{stem}.md: 二元组 {method} {path} 未在 routes.allowlist.yaml 登记")
    if slug(method, path) != stem:
        problems.append(f"{stem}.md: 二元组 {method} {path} 与文件名不符（应为 {slug(method, path)}.md）")
    cli_cell = rows.get(LABEL_CLI)
    if cli_cell is None:
        problems.append(f"{stem}.md: 缺「{LABEL_CLI}」项")
    return problems


def check_codes(text: str, stem: str, codes: set[str]) -> list[str]:
    return [
        f"{stem}.md: 未登记错误码 {code}"
        for code in sorted({m.group(0) for m in CODE.finditer(text)} - codes)
    ]


class RouteDocPairGuardTest(unittest.TestCase):
    """第 4 项二元组 / 第 18 项 CLI 名 / 页面内错误码三面与契约源一致。"""

    def setUp(self):
        self.pairs = registered_pairs()
        self.codes = registered_codes()
        self.pages = route_pages()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "docs/api/routes 页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.pairs), 130, "allowlist 登记对数量异常")
        self.assertGreaterEqual(len(self.codes), 41, "错误码字典条目数异常")
        pairs_in_pages: set[tuple[str, str]] = set()
        codes_in_pages: set[str] = set()
        for page in self.pages:
            text = page.read_text(encoding="utf-8")
            pair_cell = parse_rows(text).get(LABEL_PAIR, "")
            pairs_in_pages.update(PAIR.findall(pair_cell))
            codes_in_pages.update(m.group(0) for m in CODE.finditer(text))
        # 135 个页面各写一个二元组，去重后应覆盖登记面的绝大部分
        self.assertGreaterEqual(len(pairs_in_pages), 130, f"页面内二元组仅 {len(pairs_in_pages)} 个")
        # 实测 29 个不同码（41 码字典中 12 条属后台异步 / 平台内部，接口页确不列）
        self.assertGreaterEqual(len(codes_in_pages), 28, f"页面内错误码仅 {len(codes_in_pages)} 个")
        # 活体覆盖（本轮实测确实存在的形态）
        self.assertIn(("GET", "/api/app/v1/conversations"), pairs_in_pages)
        self.assertIn(("POST", "/api/admin/v1/moderation/reports/{report_id}/resolution"), pairs_in_pages)
        self.assertIn("OCH-3001", codes_in_pages)

    def test_every_page_pair_registered_and_matches_filename(self):
        problems: list[str] = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem, self.pairs))
        self.assertEqual(problems, [], "\n".join(problems))

    def test_every_page_cli_matches_allowlist(self):
        by_pair = {(r["method"].upper(), r["path"]): r for r in allowlist_routes()}
        problems: list[str] = []
        for page in self.pages:
            text = page.read_text(encoding="utf-8")
            rows = parse_rows(text)
            found = PAIR.findall(rows.get(LABEL_PAIR, ""))
            if len(found) != 1:
                continue  # 由上一个判据点名
            route = by_pair.get(found[0])
            if route is None:
                continue  # 由上一个判据点名
            cli = str(route.get("cli") or "").strip()
            if not cli:
                continue
            cell = rows.get(LABEL_CLI, "")
            if cli not in cell:
                problems.append(f"{page.stem}.md: 「{LABEL_CLI}」未点名 `{cli}`，实际：{cell[:60]}")
        self.assertEqual(problems, [], "\n".join(problems))

    def test_every_code_in_route_pages_is_registered(self):
        problems: list[str] = []
        for page in self.pages:
            problems.extend(check_codes(page.read_text(encoding="utf-8"), page.stem, self.codes))
        self.assertEqual(problems, [], "\n".join(problems))


class RouteDocPairGuardSelfProofTest(unittest.TestCase):
    """负向自证：虚构二元组 / 方法写错 / 文件名不符 / 虚构错误码必须被判红（不改仓库文件）。"""

    def setUp(self):
        self.pairs = registered_pairs()
        self.codes = registered_codes()
        self.template = (
            "| # | 项目 | 内容 |\n|---|---|---|\n"
            "| 4 | {pair} | `{method} {path}`（版本 v1） |\n"
            "| 8 | 错误码 | {code} |\n"
            "| 18 | {cli} | `{cli_name}` |\n"
        )

    def _page(self, method: str, path: str, code: str = "OCH-3001",
              cli_name: str = "conversation list") -> str:
        return self.template.format(pair=LABEL_PAIR, method=method, path=path,
                                    code=code, cli=LABEL_CLI, cli_name=cli_name)

    def test_fabricated_pair_is_flagged(self):
        problems = check_page(self._page("POST", "/api/app/v1/fabricated-probe"),
                              "post-api-app-v1-fabricated-probe", self.pairs)
        self.assertTrue(any("未在 routes.allowlist.yaml 登记" in p for p in problems), problems)

    def test_wrong_method_on_registered_path_is_flagged(self):
        # 路径已登记为 GET，页面写 PATCH（同前缀另一方法）也必须判红
        problems = check_page(self._page("PATCH", "/api/app/v1/conversations"),
                              "patch-api-app-v1-conversations", self.pairs)
        self.assertTrue(any("未在 routes.allowlist.yaml 登记" in p for p in problems), problems)

    def test_filename_mismatch_is_flagged(self):
        problems = check_page(self._page("GET", "/api/app/v1/conversations"),
                              "get-api-app-v1-sync", self.pairs)
        self.assertTrue(any("与文件名不符" in p for p in problems), problems)

    def test_fabricated_code_is_flagged(self):
        problems = check_codes(self._page("GET", "/api/app/v1/conversations", code="OCH-1999"),
                               "get-api-app-v1-conversations", self.codes)
        self.assertEqual(problems, ["get-api-app-v1-conversations.md: 未登记错误码 OCH-1999"])

    def test_slug_equals_ck_route_doc_rel(self):
        import sys

        sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))
        from openchatctl.ck_checks import route_doc_rel  # noqa: E402

        for route in allowlist_routes():
            rel = route_doc_rel(route)
            self.assertEqual(Path(rel).stem, slug(route["method"].upper(), route["path"]),
                             f"slug 与 CK-07 口径漂移: {rel}")
            self.assertTrue((REPO_ROOT / rel).exists(), f"缺文档条目: {rel}")


if __name__ == "__main__":
    unittest.main()
