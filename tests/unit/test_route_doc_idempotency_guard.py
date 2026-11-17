"""单接口页第 10 项「幂等」必须与 OpenAPI 幂等键声明双向一致（D-A-265）。

手册 2.7 规定全部写接口必填 `X-Openchat-Idempotency-Key`，手册 3.1 十八项模板第 10 项要求写明该接口的
幂等口径。既有守卫链覆盖第 1 / 4 / 5 / 8 / 9 / 11 / 12 / 13 / 15 / 16 / 18 项（D-A-254 / 255 / 257 /
258 / 259 / 260 / 261 / 262 / 263 / 264），**第 10 项始终无判据**。缺陷后果双向不对称：

- 写路由页面若写「不适用幂等键」：调用方按页面结论实现重试逻辑 → 重放同一请求产生重复业务事实
  （重复消息、重复上报、重复登记令牌），这正是幂等键存在的目的；
- 读路由页面若写「幂等键必填」：调用方会给只读请求附幂等键并在 4xx 时误判为「缺键」，同时把可选写成
  必填，属于契约性误导。

本判据的三方口径（全部机器可读，不依赖自然语言推断）：

1. **契约源**：`contracts/openapi/*.yaml` 各 operation 是否 `$ref` 了 idempotencyKey 参数；
2. **登记面**：`contracts/routes.allowlist.yaml` 的 `idempotent` 列；
3. **页面**：第 5 项请求头是否列 X-Openchat-Idempotency-Key，第 10 项是否写明必填 / 不适用。

实测（先测后施工，结论：**三方零违约**）：135 页 ↔ 135 条 allowlist 路由 ↔ 135 个 OpenAPI operation，
`idempotent` 为真 88 条、OpenAPI 声明 88 个 operation、页面第 5 项列该头 88 页、第 10 项写必填 88 页；
`GET` 47 页三者同时缺席。**双向零违约**，故本轮**零页面改动**、零契约源改动，只把核对固化为判据
（同 D-A-243 / 244 / 246 / 250 / 252 / 253 / 260 / 262 / 263 / 264）。

口径取舍（宁窄不宽，同 D-A-237 … D-A-264）：

- 只要求第 10 项命中「必填 / 必带 / 必须携带 + 幂等键」的合法组合**之一**，不要求逐字模板——实测写侧
  措辞有 4 类变体（「幂等键必填」「写路由必带幂等键」「写路由必须携带幂等键」「写路由必填幂等键」），
  逼人统一措辞没有信息增量（同 D-A-263 / 264 的「不以判据逼迫改文档」取舍）。
- **不**校验幂等的业务语义（同键异参是否 OCH-4001、重放是否返回首次结果）——那是每条路由各自的业务
  事实，没有机器可读登记面，机械比对必造假阳性（同 D-A-264 对第 15 项语义面的取舍）。
- 允许页面在第 10 项同时叙述幂等业务含义（如「同一 (provider, token) 为幂等 upsert」）：判据只看要求
  的一侧是否存在，不判「另一侧不得出现」。

实测首轮词表假阳性 2 页：「写路由必填幂等键」是「必填 + 幂等键」倒序，首版正则漏收，已按实测补齐；
这 2 页确实写了必填，属词表过窄而非页面缺陷（补词表不等于放宽判据）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"
OPENAPI_DIR = REPO_ROOT / "contracts" / "openapi"

LABEL_HEADERS = "请求头"
LABEL_IDEMPOTENCY = "幂等"
LABEL_PAIR = "路径与方法"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
PATH_PARAM = re.compile(r"\{[^}]+\}")
HEADER_NAME = "X-Openchat-Idempotency-Key"

LABEL_SPACES = str.maketrans("", "", " `")
SPACES = str.maketrans("", "", " ")


def normalize(path: str) -> str:
    return PATH_PARAM.sub("{}", path)


def allowlist_idempotent() -> dict[tuple[str, str], bool]:
    """(方法, 归一路径) -> allowlist 的 idempotent 列是否为真。"""
    routes = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))["routes"]
    return {(r["method"].upper(), normalize(r["path"])): bool(r.get("idempotent")) for r in routes}


def openapi_idempotent() -> dict[tuple[str, str], bool]:
    """(方法, 归一路径) -> 该 operation 是否 $ref 了 idempotencyKey 参数。"""
    result: dict[tuple[str, str], bool] = {}
    for spec in sorted(OPENAPI_DIR.glob("*.yaml")):
        data = yaml.safe_load(spec.read_text(encoding="utf-8"))
        for path, item in (data.get("paths") or {}).items():
            for method, operation in item.items():
                if method.upper() not in {"GET", "POST", "PATCH", "PUT", "DELETE"}:
                    continue
                declared = False
                for parameter in operation.get("parameters") or []:
                    ref = parameter.get("$ref", "")
                    if ref.rsplit("/", 1)[-1] == "idempotencyKey":
                        declared = True
                result[(method.upper(), normalize(path))] = declared
    return result


def parse_rows(text: str) -> dict[str, str]:
    """18 项模板表格 -> 「标签(去空格) -> 内容」，与 D-A-254 / 258 / 259 / 260 / 263 / 264 同口径。"""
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


def says_key_required(cell: str) -> bool:
    """第 10 项是否写明幂等键必填（实测 4 类措辞的全部合法形态）。"""
    flat = cell.translate(SPACES)
    if re.search(r"幂等键(必填|必带|必需|必须)", flat):
        return True
    return bool(re.search(r"(必填|必带|必须携带|必需)幂等键", flat))


def says_not_applicable(cell: str) -> bool:
    flat = cell.translate(SPACES)
    return any(word in flat for word in ("不适用", "不涉及", "读路由", "读接口", "无需"))


def header_declares_key(cell: str) -> bool:
    return HEADER_NAME in cell.translate(LABEL_SPACES)


def check_page(text: str, stem: str, expects_key: bool) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。磁盘扫描与负向自证共用。"""
    rows = parse_rows(text)
    if LABEL_IDEMPOTENCY not in rows:
        return [stem + ".md: 缺「" + LABEL_IDEMPOTENCY + "」项"]
    if LABEL_HEADERS not in rows:
        return [stem + ".md: 缺「" + LABEL_HEADERS + "」项"]
    idem = rows[LABEL_IDEMPOTENCY]
    headers = rows[LABEL_HEADERS]
    problems: list[str] = []
    if expects_key:
        if not says_key_required(idem):
            problems.append(
                stem + ".md: 声明了幂等键却未写明「幂等键必填」（实际 " + repr(idem[:60]) + "）"
            )
        if not header_declares_key(headers):
            problems.append(stem + ".md: 声明了幂等键但第 5 项未列 " + HEADER_NAME)
    else:
        if not says_not_applicable(idem):
            problems.append(
                stem + ".md: 未声明幂等键却未写明「不适用 / 读路由」（实际 " + repr(idem[:60]) + "）"
            )
        if header_declares_key(headers):
            problems.append(stem + ".md: 未声明幂等键但第 5 项列了 " + HEADER_NAME)
    return problems


class RouteDocIdempotencyGuardTest(unittest.TestCase):
    # 第 10 项幂等口径必须与 OpenAPI / allowlist 的幂等键声明双向一致。

    def setUp(self):
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))
        self.allowlist = allowlist_idempotent()
        self.openapi = openapi_idempotent()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.allowlist), 130, "allowlist 路由数异常")
        self.assertGreaterEqual(len(self.openapi), 130, "OpenAPI operation 数异常")
        with_key = sum(1 for v in self.allowlist.values() if v)
        self.assertGreaterEqual(with_key, 80, "幂等写路由数异常：" + str(with_key))
        self.assertLessEqual(with_key, len(self.allowlist) - 40, "幂等路由占比异常，读侧可能已空")
        # 两侧活体：读页不列键、写页列键
        by_stem = {p.stem: p for p in self.pages}
        read_rows = parse_rows(by_stem["get-api-app-v1-conversations"].read_text(encoding="utf-8"))
        self.assertTrue(says_not_applicable(read_rows[LABEL_IDEMPOTENCY]))
        self.assertFalse(header_declares_key(read_rows[LABEL_HEADERS]))
        write_rows = parse_rows(by_stem["post-api-app-v1-messages"].read_text(encoding="utf-8"))
        self.assertTrue(says_key_required(write_rows[LABEL_IDEMPOTENCY]))
        self.assertTrue(header_declares_key(write_rows[LABEL_HEADERS]))

    def test_openapi_and_allowlist_agree(self):
        # 契约源与登记面必须逐条一致：任何一侧单独改都会在这里先炸，而不是被页面判定掩盖
        self.assertEqual(sorted(self.openapi), sorted(self.allowlist), "OpenAPI 与 allowlist 路由集合不一致")
        diff = [k for k in self.allowlist if self.openapi[k] != self.allowlist[k]]
        self.assertEqual(diff, [], "幂等声明两侧不一致：" + repr(diff[:5]))

    def test_every_page_idempotency_matches_contract(self):
        problems: list[str] = []
        for page in self.pages:
            pair = page_pair(page.read_text(encoding="utf-8"))
            if pair is None:
                problems.append(page.stem + ".md: 第 4 项无可解析二元组")
                continue
            if pair not in self.openapi:
                problems.append(page.stem + ".md: 二元组 " + repr(pair) + " 未在 OpenAPI 登记")
                continue
            problems.extend(
                check_page(page.read_text(encoding="utf-8"), page.stem, self.openapi[pair])
            )
        self.assertEqual(problems, [], chr(10).join(problems))


class RouteDocIdempotencyGuardSelfProofTest(unittest.TestCase):
    # 负向自证：两侧反向写都必须判红，正确两侧写法必须放行。

    def _page(self, idem: str, headers: str, method: str = "POST") -> str:
        return (
            "| # | 项目 | 内容 |"
            + chr(10)
            + "|---|---|---|"
            + chr(10)
            + "| 4 | "
            + LABEL_PAIR
            + " | `"
            + method
            + " /api/app/v1/messages` |"
            + chr(10)
            + "| 5 | "
            + LABEL_HEADERS
            + " | "
            + headers
            + " |"
            + chr(10)
            + "| 10 | "
            + LABEL_IDEMPOTENCY
            + " | "
            + idem
            + " |"
            + chr(10)
        )

    def test_write_with_key_passes(self):
        page = self._page("幂等键必填；同键重放返回首次结果", HEADER_NAME + "（必填）", "POST")
        self.assertEqual(check_page(page, "p", True), [])

    def test_write_missing_key_claim_is_flagged(self):
        page = self._page("不适用（只读接口）", HEADER_NAME + "（必填）", "POST")
        problems = check_page(page, "p", True)
        self.assertEqual(len(problems), 1)
        self.assertIn("幂等键必填", problems[0])

    def test_write_missing_header_is_flagged(self):
        page = self._page("幂等键必填；同键重放返回首次结果", "Authorization（必填）", "POST")
        problems = check_page(page, "p", True)
        self.assertEqual(len(problems), 1)
        self.assertIn(HEADER_NAME, problems[0])

    def test_read_with_not_applicable_passes(self):
        page = self._page("读路由不适用幂等键", "Authorization（必填）", "GET")
        self.assertEqual(check_page(page, "p", False), [])

    def test_read_claiming_key_required_is_flagged(self):
        page = self._page("幂等键必填；同键重放返回首次结果", "Authorization（必填）", "GET")
        problems = check_page(page, "p", False)
        self.assertEqual(len(problems), 1)
        self.assertIn("不适用", problems[0])

    def test_read_declaring_header_is_flagged(self):
        page = self._page("读路由不适用幂等键", HEADER_NAME + "（必填）", "GET")
        problems = check_page(page, "p", False)
        self.assertEqual(len(problems), 1)
        self.assertIn(HEADER_NAME, problems[0])

    def test_reordered_wording_is_accepted(self):
        # 「写路由必填幂等键」倒序写法是实测存在的正确措辞，不得判红（首轮假阳性回归锚）
        page = self._page("写路由必填幂等键；同键同参重放返回首次结果", HEADER_NAME + "（必填）", "PATCH")
        self.assertEqual(check_page(page, "p", True), [])

    def test_missing_row_is_flagged(self):
        page = "| # | 项目 | 内容 |" + chr(10) + "|---|---|---|" + chr(10) + "| 4 | " + LABEL_PAIR + " | `POST /api/app/v1/messages` |" + chr(10)
        problems = check_page(page, "p", True)
        self.assertEqual(len(problems), 1)
        self.assertIn("缺「" + LABEL_IDEMPOTENCY + "」项", problems[0])


if __name__ == "__main__":
    unittest.main()
