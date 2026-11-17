"""单接口页第 9 项「权限」必须与 allowlist auth 列逐字一致（D-A-266）。

手册 3.1 十八项模板第 9 项要求写明该接口所需权限，allowlist 的 auth 列是权限的唯一登记面
（none / session / agent_credential / admin / relay_credential）。既有守卫链覆盖第 1 / 4 / 5 / 8 /
10 / 11 / 12 / 13 / 15 / 16 / 18 项（D-A-254 … D-A-265），**第 9 项始终无判据**。缺陷后果：

- 页面把 admin 写成 session（或反之）：第三方按页面结论实现鉴权 → 越权面被当成普通会话面，
  或合法管理员被写成需要账号凭证；这是权限矩阵层面的误导，CK-10 只查路由存在性、查不到这一层；
- 页面把 none 写成有认证：匿名入口被写成需要凭证 → 自助注册 / 登录 / 策略查询在文档层被锁死；
- 页面把有认证写成 none：公开面被放大 → 安全评估会把受限接口当作匿名可达。

判据口径（机器可读，不做自然语言推断）：

1. 第 9 项必须以 `auth: <值>` 形式点名权限（允许全角冒号、允许前置空白）；
2. 该 `<值>` 必须与 `contracts/routes.allowlist.yaml` 对应二元组的 `auth` 列**逐字相等**；
3. 第 3 项「前置条件」若声明「无需认证 / 匿名 / 公开」类开放语义，则 allowlist `auth` 必须为 `none`；
   反之 `auth` 为 `none` 的页面第 3 项也必须声明开放语义（双向）。

实测（先测后施工，结论：**零违约**）：135 页 ↔ 135 条 allowlist 路由逐条对齐——
admin 5 / agent_credential 63 / session 58 / relay_credential 4 / none 5，全部逐字相等；
`auth` 为 `none` 的 5 页第 3 项全部写明匿名入口语义。**双向零违约**，故本轮**零页面改动**、
零契约源改动，只把核对固化为判据。

口径取舍（宁窄不宽，同 D-A-237 … D-A-265）：

- 只认 `auth: <值>` 这一机器可读形态，**不**校验第 9 项其余叙述（如「管理员令牌在 app / agent 面无效」）
  ——那些是权限域分离的补充说明，无登记面可对，机械比对必造假阳性（同 D-A-264 取舍）。
- 第 3 项的开放语义只做**否定侧双向**核对，不校验其余前置条件内容：实测 2 页（`post-api-admin-v1-sessions`
  写「必须配置 `OCH_ADMIN_INITIAL_ACCOUNT`」、`post-api-relay-v1-heartbeats` 写「server_id 已注册」）
  第 3 项不含认证字样但第 9 项已正确点名 `auth: admin` / `auth: relay_credential`——第 9 项才是权限的
  唯一登记面，逼第 3 项复述认证措辞属无信息增量（不以判据逼迫改文档，同 D-A-263 / 264 / 265）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

LABEL_PRECONDITION = "前置条件"
LABEL_PERMISSION = "权限"
LABEL_PAIR = "路径与方法"

PAIR = re.compile(r"`(GET|POST|PUT|PATCH|DELETE)\s+(/api/[^`\s]+)`")
PATH_PARAM = re.compile(r"\{[^}]+\}")
AUTH_CLAIM = re.compile(r"auth\s*[:：]\s*([A-Za-z_]+)")

AUTH_VALUES = {"none", "session", "agent_credential", "admin", "relay_credential"}
OPEN_CLAIM = ("无需认证", "不需要认证", "未认证", "匿名", "免认证", "公开", "无认证")


def normalize(path: str) -> str:
    return PATH_PARAM.sub("{}", path)


def allowlist_auth() -> dict[tuple[str, str], str]:
    routes = yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))["routes"]
    return {(r["method"].upper(), normalize(r["path"])): (r.get("auth") or "none") for r in routes}


def parse_rows(text: str) -> dict[str, str]:
    """18 项模板表格 -> 「标签(去空格) -> 内容」，与 D-A-254 / 260 / 263 / 264 / 265 同口径。"""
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


def check_page(text: str, stem: str, expected_auth: str) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。磁盘扫描与负向自证共用。"""
    rows = parse_rows(text)
    if LABEL_PERMISSION not in rows:
        return [stem + ".md: 缺「" + LABEL_PERMISSION + "」项"]
    claim = AUTH_CLAIM.search(rows[LABEL_PERMISSION])
    if claim is None:
        return [
            stem
            + ".md: 第 9 项未以 auth: <值> 点名权限（实际 "
            + repr(rows[LABEL_PERMISSION][:60])
            + "）"
        ]
    problems: list[str] = []
    got = claim.group(1)
    if got not in AUTH_VALUES:
        problems.append(stem + ".md: 第 9 项 auth 值未登记：" + repr(got))
    elif got != expected_auth:
        problems.append(
            stem + ".md: 第 9 项 auth=" + got + " 与 allowlist 的 " + expected_auth + " 不一致"
        )
    # 第 3 项开放语义只做否定侧双向核对：声明了开放语义就必须真是 none
    pre = rows.get(LABEL_PRECONDITION, "")
    claims_open = any(word in pre for word in OPEN_CLAIM)
    if claims_open and got != "none":
        problems.append(
            stem + ".md: 第 3 项声称开放（无需认证 / 匿名）但第 9 项 auth=" + got
        )
    return problems


class RouteDocPermissionGuardTest(unittest.TestCase):
    # 第 9 项权限必须与 allowlist 的 auth 列逐字一致。

    def setUp(self):
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))
        self.auth = allowlist_auth()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.auth), 130, "allowlist 路由数异常")
        counts = {}
        for value in self.auth.values():
            counts[value] = counts.get(value, 0) + 1
        self.assertEqual(set(counts), AUTH_VALUES, "allowlist 出现了未登记的 auth 值：" + repr(sorted(counts)))
        for value in ("session", "agent_credential", "none"):
            self.assertGreaterEqual(counts[value], 3, value + " 侧样本过少：" + str(counts[value]))
        # 活体：三类代表页各自点名 auth
        by_stem = {p.stem: p for p in self.pages}
        cases = {
            "get-api-app-v1-conversations": "session",
            "post-api-agent-v1-messages": "agent_credential",
            "post-api-app-v1-auth-sessions": "none",
        }
        for stem, expected in cases.items():
            claim = AUTH_CLAIM.search(parse_rows(by_stem[stem].read_text(encoding="utf-8"))[LABEL_PERMISSION])
            self.assertIsNotNone(claim, stem + " 未点名 auth")
            self.assertEqual(claim.group(1), expected, stem + " 活体断言失败")

    def test_every_page_permission_matches_allowlist(self):
        problems: list[str] = []
        for page in self.pages:
            text = page.read_text(encoding="utf-8")
            pair = page_pair(text)
            if pair is None:
                problems.append(page.stem + ".md: 第 4 项无可解析二元组")
                continue
            if pair not in self.auth:
                problems.append(page.stem + ".md: 二元组 " + repr(pair) + " 未在 allowlist 登记")
                continue
            problems.extend(check_page(text, page.stem, self.auth[pair]))
        self.assertEqual(problems, [], chr(10).join(problems))


class RouteDocPermissionGuardSelfProofTest(unittest.TestCase):
    # 负向自证：权限写错 / 缺 auth 声明 / 开放语义与 auth 矛盾都必须判红。

    def _page(self, permission: str, precondition: str = "已认证（session）", method: str = "GET") -> str:
        nl = chr(10)
        return (
            "| # | 项目 | 内容 |"
            + nl
            + "|---|---|---|"
            + nl
            + "| 3 | "
            + LABEL_PRECONDITION
            + " | "
            + precondition
            + " |"
            + nl
            + "| 4 | "
            + LABEL_PAIR
            + " | `"
            + method
            + " /api/app/v1/conversations` |"
            + nl
            + "| 9 | "
            + LABEL_PERMISSION
            + " | "
            + permission
            + " |"
            + nl
        )

    def test_matching_permission_passes(self):
        self.assertEqual(check_page(self._page("auth: session（登录会话）"), "p", "session"), [])

    def test_wrong_permission_is_flagged(self):
        problems = check_page(self._page("auth: admin（管理面）"), "p", "session")
        self.assertEqual(len(problems), 1)
        self.assertIn("不一致", problems[0])

    def test_missing_auth_claim_is_flagged(self):
        problems = check_page(self._page("需要登录"), "p", "session")
        self.assertEqual(len(problems), 1)
        self.assertIn("未以 auth", problems[0])

    def test_unregistered_auth_value_is_flagged(self):
        problems = check_page(self._page("auth: superuser"), "p", "superuser")
        self.assertEqual(len(problems), 1)
        self.assertIn("未登记", problems[0])

    def test_fullwidth_colon_is_accepted(self):
        self.assertEqual(check_page(self._page("auth：none（匿名入口）"), "p", "none"), [])

    def test_open_claim_contradicting_auth_is_flagged(self):
        problems = check_page(
            self._page("auth: session（登录会话）", precondition="无需认证（匿名入口）"), "p", "session"
        )
        self.assertEqual(len(problems), 1)
        self.assertIn("声称开放", problems[0])

    def test_missing_permission_row_is_flagged(self):
        page = (
            "| # | 项目 | 内容 |"
            + chr(10)
            + "|---|---|---|"
            + chr(10)
            + "| 4 | "
            + LABEL_PAIR
            + " | `GET /api/app/v1/conversations` |"
            + chr(10)
        )
        problems = check_page(page, "p", "session")
        self.assertEqual(len(problems), 1)
        self.assertIn("缺「" + LABEL_PERMISSION + "」项", problems[0])


if __name__ == "__main__":
    unittest.main()
