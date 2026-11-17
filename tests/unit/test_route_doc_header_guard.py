"""`docs/api/routes/*.md` 第 5 项「请求头」必须与 allowlist 的 `idempotent` / `auth` 列一致（D-A-255）。

已有判据覆盖的接口文档面（都不碰第 5 项）：
- `test_docs_api`（T-P5-05）只断言 18 项标签齐全、逐项非空；
- `test_route_doc_pair_guard.py`（D-A-254）守住第 4 项二元组、第 18 项 CLI 名、页面内错误码；
- CK-03 只比对 allowlist ↔ OpenAPI 的 `(方法, 路径)`。

**第 5 项「请求头」此前无任何机械判据**。而服务端对它的要求是硬的：
`WritePipeline.executeAuthorized` 第 3 步对**全部写接口**强制要求 `X-Openchat-Idempotency-Key`，
缺失即以 `OCH_1002`（400）失败，且服务端**不自动兜底**（手册 2.3 / 2.7）；allowlist 88 条写路由
的 `idempotent` 全为 `true`。第三方照着页面写请求时，第 5 项是唯一书面依据。

**本轮实测抓到真实缺陷**：`post-{app,agent}-v1-relations-requests.md` 与
`post-{app,agent}-v1-relations-requests-{request_id}-acceptance.md` 四页的第 5 项
**漏写 `X-Openchat-Idempotency-Key`**（只写 Api-Version / Authorization / Request-Id / Client），
而它们的第 10 项又把幂等语义（同键重放返回同一申请、同键异参 `OCH-4001`）写得明明白白 ——
**页面自相矛盾**，照第 5 项照做必然 422。已按其余 84 条写路由页的写法补正。

判据（只加不减）：
1. allowlist `idempotent is True` 的页面，第 5 项必须点名 `X-Openchat-Idempotency-Key`；
2. allowlist `idempotent is not True` 的页面，第 5 项**不得**点名该头（读接口要求幂等键是噪声，
   会诱使调用方在 GET 上带无用头）；
3. allowlist `auth == "none"` 的页面，第 5 项**不得**要求 `Authorization`（未登记认证的接口
   要求凭证等于把人挡在门外，与 `test_console_auth_guard` 的 `credential_leak` 同族）；
4. 扫描面非平凡（写路由页 ≥80、全部页面 ≥130）+ 纯函数负向自证（虚构头 / 漏头 / 多要求凭证）。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 247 / 249 / 250 / 251 / 252 / 253 / 254）：
- 只认第 5 项**整格文本里的子串**，不解析头顺序 / 括号里的必填说明措辞——各页写法在
  「必填 / 可选」「带不带反引号」上不统一（实测两种写法都在用），按措辞判红等于逼人重写 135 页；
- 不查「第 3 项前置条件是否也提到幂等键」（实测写法各异，且第 5 项才是请求头的规范位置）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

LABEL_HEADERS = "请求头"
LABEL_PAIR = "路径与方法"

IDEMPOTENCY_HEADER = "X-Openchat-Idempotency-Key"
AUTHORIZATION_HEADER = "Authorization"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
ROW = re.compile(r"^\|\s*(\d+)\s*\|\s*([^|]+?)\s*\|\s*(.*?)\s*\|\s*$")


def allowlist_routes() -> list[dict]:
    doc = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))
    return list(doc["routes"])


def by_pair() -> dict[tuple[str, str], dict]:
    return {(r["method"].upper(), r["path"]): r for r in allowlist_routes()}


def parse_rows(text: str) -> dict[str, str]:
    rows: dict[str, str] = {}
    for line in text.splitlines():
        m = ROW.match(line)
        if m:
            rows[m.group(2).replace(" ", "")] = m.group(3)
    return rows


def route_pages() -> list[Path]:
    return sorted(ROUTE_DOCS.glob("*.md"))


def check_headers(headers_cell: str, route: dict, stem: str) -> list[str]:
    """纯函数：返回该页第 5 项的问题清单（空列表表示通过）。"""
    problems: list[str] = []
    has_idem = IDEMPOTENCY_HEADER in headers_cell
    idempotent = route.get("idempotent") is True
    if idempotent and not has_idem:
        problems.append(
            f"{stem}.md: 路由登记 idempotent=true，但「{LABEL_HEADERS}」未点名 {IDEMPOTENCY_HEADER}"
            "（服务端缺失即 OCH-1002，不自动兜底）"
        )
    if (not idempotent) and has_idem:
        problems.append(
            f"{stem}.md: 路由登记 idempotent=false，「{LABEL_HEADERS}」不得要求 {IDEMPOTENCY_HEADER}"
        )
    if route.get("auth") == "none" and requires_authorization(headers_cell):
        problems.append(
            f"{stem}.md: 路由登记 auth=none，「{LABEL_HEADERS}」不得要求 {AUTHORIZATION_HEADER}"
        )
    return problems


# 否定式写法（「Authorization 不需要（匿名入口）」）是**正确**的说明，不算「要求凭证」。
# 实测 `get-api-agent-v1-self-registration-policy.md` / `post-api-app-v1-auth-registrations.md`
# 两页正是这种写法——按裸子串判红会把正确的「本接口不需要凭证」判成缺陷（同 D-A-249 的假阳性教训）。
NEGATIONS = ("不需要", "无需", "不得", "不必", "不应", "禁止")


def requires_authorization(headers_cell: str) -> bool:
    """第 5 项是否**要求** `Authorization`（否定式说明不算）。"""
    for match in re.finditer(re.escape(AUTHORIZATION_HEADER), headers_cell):
        tail = headers_cell[match.end():match.end() + 12]
        if any(neg in tail for neg in NEGATIONS):
            continue
        return True
    return False


class RouteDocHeaderGuardTest(unittest.TestCase):
    def setUp(self):
        self.routes = by_pair()
        self.pages = route_pages()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "docs/api/routes 页面数异常")
        write_routes = [r for r in self.routes.values()
                        if r["method"].upper() in ("POST", "PATCH", "PUT", "DELETE")]
        self.assertGreaterEqual(len(write_routes), 80, f"写路由仅 {len(write_routes)} 条")
        self.assertTrue(all(r.get("idempotent") is True for r in write_routes),
                        "写路由必须全部登记 idempotent=true（validate 的 ALLOWLIST 规则）")
        none_routes = [r for r in self.routes.values() if r.get("auth") == "none"]
        self.assertGreaterEqual(len(none_routes), 4, f"auth=none 路由仅 {len(none_routes)} 条")
        # 实测活体覆盖：本次修复的 4 页必须在扫描面内且已被补正
        for page in ("post-api-app-v1-relations-requests.md",
                     "post-api-agent-v1-relations-requests-request_id-acceptance.md"):
            path = ROUTE_DOCS / page
            self.assertTrue(path.exists(), f"缺页面 {page}")
            self.assertIn(IDEMPOTENCY_HEADER, parse_rows(path.read_text(encoding="utf-8"))[LABEL_HEADERS],
                          f"{page}: 回归——幂等键又被漏写")

    def test_every_page_headers_match_allowlist(self):
        problems: list[str] = []
        checked = 0
        for page in self.pages:
            text = page.read_text(encoding="utf-8")
            rows = parse_rows(text)
            found = PAIR.findall(rows.get(LABEL_PAIR, ""))
            if len(found) != 1:
                continue  # 由 D-A-254 的判据点名
            route = self.routes.get(found[0])
            if route is None:
                continue  # 由 D-A-254 的判据点名
            headers_cell = rows.get(LABEL_HEADERS)
            if headers_cell is None:
                continue  # 由 T-P5-05 的 18 项完整性判据点名
            checked += 1
            problems.extend(check_headers(headers_cell, route, page.stem))
        self.assertEqual(problems, [], "\n".join(problems))
        self.assertGreaterEqual(checked, 130, f"实际核对页面仅 {checked} 个")


class RouteDocHeaderGuardSelfProofTest(unittest.TestCase):
    """负向自证：漏写幂等键 / 读接口多要求幂等键 / auth=none 多要求凭证，全部必须判红。"""

    POST_ROUTE = {"method": "POST", "path": "/api/app/v1/x", "idempotent": True, "auth": "session"}
    GET_ROUTE = {"method": "GET", "path": "/api/app/v1/x", "idempotent": False, "auth": "session"}
    OPEN_ROUTE = {"method": "GET", "path": "/api/server/v1/metadata", "idempotent": False, "auth": "none"}

    def test_missing_idempotency_header_is_flagged(self):
        problems = check_headers("X-Openchat-Api-Version（必填）；Authorization（必填）",
                                 self.POST_ROUTE, "post-api-app-v1-x")
        self.assertEqual(len(problems), 1, problems)
        self.assertIn(IDEMPOTENCY_HEADER, problems[0])

    def test_idempotency_header_on_read_route_is_flagged(self):
        problems = check_headers(f"{IDEMPOTENCY_HEADER}（必填）；Authorization（必填）",
                                 self.GET_ROUTE, "get-api-app-v1-x")
        self.assertEqual(len(problems), 1, problems)
        self.assertIn("不得要求", problems[0])

    def test_authorization_on_public_route_is_flagged(self):
        problems = check_headers("X-Openchat-Api-Version（必填）；Authorization（必填）",
                                 self.OPEN_ROUTE, "get-api-server-v1-metadata")
        self.assertEqual(len(problems), 1, problems)
        self.assertIn(AUTHORIZATION_HEADER, problems[0])

    def test_compliant_cells_pass(self):
        self.assertEqual(check_headers(
            f"X-Openchat-Api-Version（必填）；Authorization（必填）；{IDEMPOTENCY_HEADER}（必填，缺失 OCH-1002）",
            self.POST_ROUTE, "post-api-app-v1-x"), [])
        self.assertEqual(check_headers("X-Openchat-Api-Version（必填）；Authorization（必填）",
                                       self.GET_ROUTE, "get-api-app-v1-x"), [])
        self.assertEqual(check_headers("X-Openchat-Api-Version（必填）",
                                       self.OPEN_ROUTE, "get-api-server-v1-metadata"), [])

    def test_negated_authorization_is_not_a_requirement(self):
        # 「Authorization 不需要（匿名入口）」是正确说明，不得判红（实测两页正是这种写法）
        self.assertEqual(check_headers("X-Openchat-Api-Version（必填）；Authorization 不需要（匿名入口）",
                                       self.OPEN_ROUTE, "post-api-app-v1-auth-registrations"), [])
        # 但裸要求仍然要判红（防否定词表把真要求也放过）
        self.assertTrue(requires_authorization("Authorization（必填）"))
        self.assertFalse(requires_authorization("Authorization 不需要"))


if __name__ == "__main__":
    unittest.main()
