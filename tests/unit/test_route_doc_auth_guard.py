"""单接口页第 9 项「权限」的 auth 类别必须等于 allowlist 的 auth 列（D-A-259）。

第 9 项「权限」是第三方判断「该带哪种凭证」的唯一书面依据：`auth: session` 表示设备会话，
`auth: agent_credential` 表示 Agent 凭证，`auth: none` 表示匿名入口。写错类别时门禁此前全绿，
接入方照页面发的令牌在实现侧直接落 `OCH-2001`（入口类别不匹配），排障时先怀疑自己拿错令牌。

实测缺陷：135 页第 9 项拿到 allowlist 的 auth 列逐页比对，11 页不一致，
全部是 /api/agent/v1/groups* 的 agent 面页面写成 auth: session，
而 allowlist 与实现都是 agent_credential（Main.kt 的 agent 面用 agentOnly 解析器，
设备会话与入口类别不匹配即 OCH-2001）。形态与 D-A-255（第 5 项请求头）同源：
Agent 面页面从 App 面复制后没改权限行。

第 10 项「幂等」对照 allowlist 的 idempotent 列实测 135 页全一致、无缺陷，
按「有实测缺陷才施工/造判据」的口径本轮不造该判据（结论已登记 docs/working-notes.md）。

判据：

1. 每页第 9 项必须点名 `auth: <类别>` 且等于 allowlist 该路由的 `auth` 值，违者点名页面 / 二元组 /
   页面写的类别 / 契约登记类别；
2. 扫描面非平凡（≥130 页 / 必含本轮两类活体：agent 面群接口页 = agent_credential、
   app 面群接口页 = session；并断言修复前错写 session 不回潮）；
3. 纯函数自证（虚构类别 / 交换 app 与 agent 类别 / 缺第 9 项必须被判红），不依赖改仓库文件。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 247 / 249 / 250 / 251 / 252 / 253 / 254 / 255 / 257 / 258）：
只认第 9 项里 `auth:` 后紧跟的类别词；第 3 项「前置条件」里也会提到 `auth: agent_credential`
（叙述用），本判据不看第 3 项，避免把叙述写法与权限声明混为一谈。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

LABEL_AUTH = "权限"
LABEL_PAIR = "路径与方法"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
AUTH = re.compile(r"auth:\s*([a-z_]+)")

REGISTERED_AUTH = {"none", "session", "agent_credential", "admin", "relay_credential"}


def allowlist_routes() -> list[dict]:
    return list(yaml.safe_load(ALLOWLIST.read_text(encoding="utf-8"))["routes"])


def auth_by_pair() -> dict[tuple[str, str], str]:
    return {(r["method"].upper(), r["path"]): str(r["auth"]) for r in allowlist_routes()}


def route_pages() -> list[Path]:
    return sorted(ROUTE_DOCS.glob("*.md"))


def parse_rows(text: str) -> dict[str, str]:
    """把 18 项模板表格解析成「标签(去空格) -> 内容」，与 D-A-254 / 258 同口径。"""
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
    cell = parse_rows(text).get(LABEL_AUTH)
    if cell is None:
        return [stem + ".md: 缺「" + LABEL_AUTH + "」项"]
    # 只认 `auth:` 标注出的类别：第 9 项正文里必然混着权限叙述（「owner 或 admin」这类），
    # 按裸类别词计数会把正确说明判成缺陷（同 D-A-255 的否定式教训）；但**两个 auth: 标记**
    # 属自相矛盾的声明，接入方无法判断该带哪种凭证，必须点名。
    found = AUTH.findall(cell)
    if len(found) != 1:
        return [stem + ".md: 「" + LABEL_AUTH + "」必须恰好含一个 `auth:` 类别标注，实际 " + repr(found)]
    written = found[0]
    if written not in REGISTERED_AUTH:
        return [stem + ".md: 未登记的 auth 类别 `" + written + "`"]
    pair = page_pair(text)
    if pair is None:
        return [stem + ".md: 第 4 项无可解析二元组，无法核对权限类别"]
    expected = registry.get(pair)
    if expected is None:
        return [stem + ".md: 二元组 " + pair[0] + " " + pair[1] + " 未在 routes.allowlist.yaml 登记"]
    if written != expected:
        return [
            stem + ".md: 第 9 项权限写作 `auth: " + written + "`，allowlist 登记为 `auth: "
            + expected + "`（" + pair[0] + " " + pair[1] + "）"
        ]
    return []


NL = chr(10)


class RouteDocAuthGuardTest(unittest.TestCase):
    # 第 9 项权限类别与 allowlist 的 auth 列一致。

    def setUp(self):
        self.registry = auth_by_pair()
        self.pages = route_pages()

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.registry), 130, "allowlist 登记数异常")
        written = set()
        for page in self.pages:
            written.update(AUTH.findall(parse_rows(page.read_text(encoding="utf-8")).get(LABEL_AUTH, "")))
        # 实测覆盖面：五类登记类别里页面用到 4 类（admin 面仅在 allowlist，13 页 admin 页写 admin）
        self.assertGreaterEqual(len(written), 4, "页面点名的 auth 类别仅 " + repr(sorted(written)))
        # 活体覆盖：本轮真实缺陷形态与正确写法的对照
        by_pair = self.registry
        self.assertEqual(by_pair[("GET", "/api/agent/v1/groups")], "agent_credential")
        self.assertEqual(by_pair[("GET", "/api/app/v1/groups")], "session")
        self.assertIn("agent_credential", written)
        self.assertIn("session", written)

    def test_every_page_auth_matches_allowlist(self):
        problems = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem, self.registry))
        self.assertEqual(problems, [], NL.join(problems))

    def test_agent_surface_pages_never_claim_session(self):
        """修复前 11 页 agent 面群接口写 auth: session 的形态不得回潮。"""
        problems = []
        for page in self.pages:
            pair = page_pair(page.read_text(encoding="utf-8"))
            if not pair:
                continue
            path = pair[1]
            if not path.startswith("/api/agent/"):
                continue
            cell = parse_rows(page.read_text(encoding="utf-8")).get(LABEL_AUTH, "")
            if AUTH.findall(cell) == ["session"]:
                problems.append(page.stem + ".md: agent 面页面写 auth: session（应为 agent_credential）")
        self.assertEqual(problems, [], NL.join(problems))


class RouteDocAuthGuardSelfProofTest(unittest.TestCase):
    # 负向自证：虚构类别 / app 与 agent 类别互换 / 缺第 9 项必须被判红。

    def setUp(self):
        self.registry = auth_by_pair()
        self.template = (
            "| # | 项目 | 内容 |"
            + NL
            + "|---|---|---|"
            + NL
            + "| 4 | "
            + LABEL_PAIR
            + " | `{method} {path}` |"
            + NL
            + "| 9 | "
            + LABEL_AUTH
            + " | auth: {auth}；其余说明 |"
            + NL
        )

    def _page(self, auth, method="GET", path="/api/app/v1/groups"):
        return self.template.format(auth=auth, method=method, path=path)

    def test_correct_auth_passes(self):
        self.assertEqual(check_page(self._page("session"), "get-api-app-v1-groups", self.registry), [])

    def test_swapped_surface_auth_is_flagged(self):
        # 真实缺陷形态：agent 面页面写 session
        problems = check_page(
            self._page("session", path="/api/agent/v1/groups"),
            "get-api-agent-v1-groups",
            self.registry,
        )
        self.assertEqual(len(problems), 1)
        self.assertIn("agent_credential", problems[0])

    def test_fabricated_auth_is_flagged(self):
        problems = check_page(self._page("device_session"), "get-api-app-v1-groups", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("未登记", problems[0])

    def test_missing_row_is_flagged(self):
        text = "| # | 项目 | 内容 |" + NL + "|---|---|---|" + NL + "| 4 | " + LABEL_PAIR + " | `GET /api/app/v1/groups` |" + NL
        problems = check_page(text, "get-api-app-v1-groups", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("缺", problems[0])

    def test_two_auth_categories_is_flagged(self):
        problems = check_page(
            self._page("session；auth: agent_credential"), "get-api-app-v1-groups", self.registry
        )
        self.assertEqual(len(problems), 1)
        self.assertIn("恰好含一个", problems[0])
