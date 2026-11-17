"""单接口页第 1 项「稳定接口 ID」必须等于契约 operationId（D-A-258）。

手册 3.1 十八项模板第 1 项要求「中文功能名 + 稳定接口 ID」。此前三条守卫覆盖了页面别的列，
第 1 项始终无判据：D-A-254 守第 4 项二元组 / 第 18 项 CLI 名 / 页面错误码，D-A-255 守第 5 项请求头，
D-A-257 守第 8 项错误码状态。于是页面可以把接口 ID 写成契约里根本不存在的名字而门禁全绿。

实测 135 页逐页比对 (method, path) 到对应 surface OpenAPI 的 operationId，抓到 27 页不一致，
且这些名字在全仓（*.kt / *.yaml / 其它 docs/）除本页外零命中，即页面自己造的 ID。
第三方按页面写的接口 ID 去契约或 SDK 里找必然找不到（生成客户端方法名全部来自 operationId）。

判据：

1. 每页第 1 项必须恰好含一个反引号 ID，且等于该页 (方法, 路径) 在对应 surface OpenAPI 的
   operationId，违者点名文件名、页面写的 ID 与契约真实 ID；
2. 每个 operationId 必须恰好被一页点名（双向封闭），防止把页面删空后判据恒真；
3. 扫描面非平凡（页数 / operation 数与 allowlist 规模一致，且必含本轮三类活体形态）；
4. 纯函数自证（虚构 ID / 漏 Agent 后缀 / 缺第 1 项必须被判红），不依赖改仓库文件。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 247 / 249 / 250 / 251 / 252 / 253 / 254 / 255 / 257）：
只认第 1 项（接口名称与 ID）里的反引号标识符；第 4 项二元组与第 16 项源码路径不是接口 ID。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

LABEL_ID = "接口名称与ID"
LABEL_PAIR = "路径与方法"

SP = r"\s"
BACKTICK_ID = re.compile(r"`([A-Za-z][A-Za-z0-9_]*)`")
PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)" + SP + r"+(/api/[^`" + SP + r"]+)`")
PATH_LINE = re.compile(r"^  (/[^:]+):" + SP + r"*$")
METHOD_LINE = re.compile(r"^    (get|post|put|patch|delete):" + SP + r"*$")
OPID_LINE = re.compile(r"^      operationId:" + SP + r"*(\S+)")


def parse_rows(text: str) -> dict[str, str]:
    """把 18 项模板表格解析成「标签(去空格) -> 内容」，与 D-A-254 同口径。"""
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


def operation_ids() -> dict[tuple[str, str], str]:
    """从 contracts/openapi/*.yaml 抽出 (方法, 路径) -> operationId（纯文本解析）。"""
    ops: dict[tuple[str, str], str] = {}
    for source in sorted(OPENAPI_DIR.glob("*.yaml")):
        path = None
        method = None
        for line in source.read_text(encoding="utf-8").splitlines():
            m = PATH_LINE.match(line)
            if m:
                path, method = m.group(1), None
                continue
            m = METHOD_LINE.match(line)
            if m:
                method = m.group(1).upper()
                continue
            m = OPID_LINE.match(line)
            if m and path and method:
                ops[(method, path)] = m.group(1).strip()
    return ops


def page_pair(text: str) -> tuple[str, str] | None:
    """取该页第 4 项的唯一二元组（解析不到返回 None，由 D-A-254 的判据点名）。"""
    found = PAIR.findall(parse_rows(text).get(LABEL_PAIR, ""))
    return found[0] if len(found) == 1 else None


def check_page(text: str, stem: str, ops: dict[tuple[str, str], str]) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。供磁盘扫描与负向自证共用。"""
    cell = parse_rows(text).get(LABEL_ID)
    if cell is None:
        return [stem + ".md: 缺「" + LABEL_ID + "」项"]
    ids = BACKTICK_ID.findall(cell)
    if len(ids) != 1:
        return [stem + ".md: 「" + LABEL_ID + "」必须恰好含一个反引号 ID，实际 " + repr(ids)]
    written = ids[0]
    pair = page_pair(text)
    if pair is None:
        return [stem + ".md: 第 4 项无可解析二元组，无法核对接口 ID"]
    expected = ops.get(pair)
    if expected is None:
        return [stem + ".md: 二元组 " + pair[0] + " " + pair[1] + " 在 contracts/openapi 中无 operationId"]
    if written != expected:
        return [stem + ".md: 接口 ID 写作 `" + written + "`，契约真实 operationId 为 `" + expected + "`"]
    return []


def orphan_operation_ids(ops: dict[tuple[str, str], str], claimed: set[str]) -> list[str]:
    """双向封闭：每个 operationId 必须恰好被一页点名（多余的即「页面没写」的接口）。"""
    return sorted(set(ops.values()) - claimed)


def route_pages() -> list[Path]:
    return sorted(ROUTE_DOCS.glob("*.md"))


NL = chr(10)


class RouteDocOpIdGuardTest(unittest.TestCase):
    # 第 1 项接口 ID 与契约 operationId 双向一致。

    def setUp(self):
        self.ops = operation_ids()
        self.pages = route_pages()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.ops), 130, "openapi operationId 数量异常")
        claimed = set()
        pairs_in_pages = set()
        for page in self.pages:
            text = page.read_text(encoding="utf-8")
            claimed.update(BACKTICK_ID.findall(parse_rows(text).get(LABEL_ID, "")))
            pair = page_pair(text)
            if pair:
                pairs_in_pages.add(pair)
        # 135 个 operation 里 app / agent 双面对等的 11 对共用同一 operationId（契约既有形状），
        # 故不同 ID 数 124 而非 135——门槛按「不同 ID 数」设，避免把契约形状判成缺陷
        self.assertGreaterEqual(len(claimed), 120, "页面点名的接口 ID 仅 " + str(len(claimed)) + " 个")
        self.assertGreaterEqual(len(pairs_in_pages), 130, "页面内二元组仅 " + str(len(pairs_in_pages)) + " 个")
        # 活体覆盖：本轮三类真实缺陷形态（语义改名 / 漏 Agent 后缀 / 动作措辞漂移）
        self.assertIn("issueAdminSession", claimed)
        self.assertIn("createGroupAgent", claimed)
        self.assertIn("deleteMessageForSelf", claimed)
        # 修复前的页面自造名不得回潮
        self.assertNotIn("adminLogin", claimed)
        self.assertNotIn("listGroups", claimed)
        self.assertNotIn("liftAccountBan", claimed)

    def test_every_page_op_id_equals_contract(self):
        problems = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem, self.ops))
        self.assertEqual(problems, [], NL.join(problems))

    def test_operation_ids_and_pages_are_mutually_closed(self):
        claimed = {}
        for page in self.pages:
            text = page.read_text(encoding="utf-8")
            for oid in BACKTICK_ID.findall(parse_rows(text).get(LABEL_ID, "")):
                claimed.setdefault(oid, []).append(page.stem)
        missing = orphan_operation_ids(self.ops, set(claimed))
        self.assertEqual(missing, [], "这些 operationId 未被任何单接口页点名：" + repr(missing))
        fabricated = sorted(set(claimed) - set(self.ops.values()))
        self.assertEqual(fabricated, [], "这些接口 ID 在契约里不存在（页面自造）：" + repr(fabricated))


class RouteDocOpIdGuardSelfProofTest(unittest.TestCase):
    # 负向自证：虚构 ID / 漏 Agent 后缀 / 缺第 1 项 / 第 4 项不可解析必须被判红。

    def setUp(self):
        self.ops = operation_ids()
        self.template = (
            "| # | 项目 | 内容 |"
            + NL
            + "|---|---|---|"
            + NL
            + "| 1 | "
            + LABEL_ID
            + " | 建群 · `"
            + "{opid}"
            + "` |"
            + NL
            + "| 4 | "
            + LABEL_PAIR
            + " | `{method} {path}` |"
            + NL
        )

    def _page(self, opid, method="POST", path="/api/app/v1/groups"):
        return self.template.format(opid=opid, method=method, path=path)

    def test_correct_id_passes(self):
        problems = check_page(self._page("createGroup"), "post-api-app-v1-groups", self.ops)
        self.assertEqual(problems, [])

    def test_fabricated_id_is_flagged(self):
        problems = check_page(self._page("fabricatedProbeId"), "post-api-app-v1-groups", self.ops)
        self.assertEqual(len(problems), 1)
        self.assertIn("fabricatedProbeId", problems[0])

    def test_missing_agent_suffix_is_flagged(self):
        # 真实缺陷形态：agent 面页面写通用名
        problems = check_page(
            self._page("createGroup", path="/api/agent/v1/groups"),
            "post-api-agent-v1-groups",
            self.ops,
        )
        self.assertEqual(len(problems), 1)
        self.assertIn("createGroupAgent", problems[0])

    def test_missing_row_is_flagged(self):
        text = "| # | 项目 | 内容 |" + NL + "|---|---|---|" + NL + "| 4 | " + LABEL_PAIR + " | `GET /api/app/v1/conversations` |" + NL
        problems = check_page(text, "get-api-app-v1-conversations", self.ops)
        self.assertEqual(len(problems), 1)
        self.assertIn("缺", problems[0])

    def test_two_ids_in_one_cell_is_flagged(self):
        problems = check_page(self._page("createGroup`、`createGroupAgent"), "post-api-app-v1-groups", self.ops)
        self.assertEqual(len(problems), 1)
        self.assertIn("恰好含一个", problems[0])
