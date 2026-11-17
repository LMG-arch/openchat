"""单接口页第 13 项「事件副作用」点名的事件必须已在 contracts/events.yaml 登记（D-A-261）。

手册 3.1 十八项模板第 13 项要求写明该接口的事件副作用，它是第三方「要不要订阅、订阅哪个名字」
的唯一书面依据。此前的守卫链都没有覆盖这一项：D-A-254 / 255 / 257 / 258 / 259 / 260 依次守住第
1 / 4 / 5 / 8 / 9 / 16 / 18 项；D-A-252 只扫 `contracts/` 契约源；CK-04 只比「**代码**里出现的事件必须
已登记」；D-A-246 论证过**文档顶层**事件名机械比对必造假阳性（混杂备份审计记录名 / 字段名 /
asyncapi YAML 键 / 文件名）。于是页面写一个**不存在的事件名**时全部门禁仍绿，第三方订阅一个永不
触发的事件名，排障时只会先怀疑投递通道。

实测缺陷（本轮抓到的唯一一处）：`docs/api/routes/get-api-app-v1-conversations.md` 第 13 项写作
「conversation.created / message.created」，而登记表里根本没有 `conversation.created`——一对一会话
创建事件的真实登记名是 `conversation.direct_created`（`ConversationService` 发射
`EventType.CONVERSATION_DIRECT_CREATED`，`contracts/compat.baseline.json` 与
`generated/docs/api/events.md` 同口径）。按字典改名而非新增事件登记。

判据：

1. 第 13 项里**正向断言**的事件名必须已在 `events.yaml` 登记，违者点名事件名 + 页面；
2. 扫描面非平凡（≥130 页 / ≥60 登记事件 / 正向引用 ≥25 处且 ≥20 个不同名字），并断言本轮
   修复的活体形态（`conversation.direct_created` 在页面上、`conversation.created` 不在登记表里）；
3. 否定语只在本分句生效：同一分句内写了「未登记 / 未注册 / 未在册 / 不存在 / 不发明 / 不新造」时
   该名字视为「声明不存在」不参与正向核对；跨分句的否定**不得**为别处的正向断言开脱（自证断言）。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 246 / 247 / 249 / 250 / 251 / 252 / 253 / 254 / 255 / 257 /
258 / 259 / 260）：

- 只认「首段是 `events.yaml` 已知事件组名」（account / relation / conversation / message / agent /
  moment / media / server / relay / error）的点分小写名。这样 `events.yaml` 这类文件名、
  `meta.rate_limit` 这类响应字段、`T-P2-05` 这类编号都不会被误判为事件引用——D-A-246 放弃文档顶层
  事件判据正因为那类混杂无法机械区分；本页第 13 项是**受控语境**（一栏只讲事件），故可以收紧到
  已知组名后安全判定。代价：组名本身拼错（`moments.created`）不会被归因为事件，属显式接受的窄口径。
- 否定语按 `；。：（）()` 切分句后再判，否定只影响本分句（实测中 `post-api-admin-v1-moderation-reports-
  report_id-resolution.md` 的「**不新造** report.created / account.banned 类事件」必须被判为
  「声明不存在」，否则会把正确的「不发明」说明判成缺陷，同 D-A-255 的否定式教训）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
EVENTS = REPO_ROOT / "contracts" / "events.yaml"

LABEL_EVENTS = "事件副作用"

# 已知事件组名（events.yaml 顶层 groups 的键）；首段不在其中的点分名不归因为事件引用
KNOWN_GROUPS = (
    "account",
    "relation",
    "conversation",
    "message",
    "agent",
    "moment",
    "media",
    "server",
    "relay",
    "error",
)

# 「声明不存在」的措辞：只在本分句内生效
NEGATION = ("未登记", "未注册", "未在册", "不存在", "不发明", "不新造")

CLAUSE_SPLIT = re.compile(r"[；。：（）()]")

DOTTED = re.compile(r"(?<![A-Za-z0-9_.])([a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)+)(?![A-Za-z0-9_])")

NL = chr(10)


def registered_events() -> set[str]:
    data = yaml.safe_load(EVENTS.read_text(encoding="utf-8"))
    return {event["id"] for group in data["groups"].values() for event in group["events"]}


def parse_rows(text: str) -> dict[str, str]:
    """把 18 项模板表格解析成「标签(去空格) -> 内容」，与 D-A-254 / 258 / 259 / 260 同口径。"""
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


def event_claims(cell: str) -> tuple[list[str], list[str]]:
    """返回 (正向断言的事件名, 声明不存在的事件名)，均已按事件组名收窄。"""
    positive: list[str] = []
    negated: list[str] = []
    for clause in CLAUSE_SPLIT.split(cell):
        absent = any(word in clause for word in NEGATION)
        for match in DOTTED.finditer(clause):
            name = match.group(1)
            if name.split(".")[0] not in KNOWN_GROUPS:
                continue
            (negated if absent else positive).append(name)
    return positive, negated


def check_page(text: str, stem: str, registry: set[str]) -> list[str]:
    """纯函数：返回该页面的问题清单（空列表表示通过）。供磁盘扫描与负向自证共用。"""
    cell = parse_rows(text).get(LABEL_EVENTS)
    if cell is None:
        return [stem + ".md: 缺「" + LABEL_EVENTS + "」项"]
    positive, _ = event_claims(cell)
    return [
        stem + ".md: 第 13 项正向断言的事件 `" + name + "` 未在 contracts/events.yaml 登记"
        for name in sorted(set(positive))
        if name not in registry
    ]


class RouteDocEventGuardTest(unittest.TestCase):
    # 第 13 项正向断言的事件名必须已登记。

    def setUp(self):
        self.registry = registered_events()
        self.pages = sorted(ROUTE_DOCS.glob("*.md"))

    def test_scan_surface_is_non_trivial(self):
        self.assertGreaterEqual(len(self.pages), 130, "页面数异常，扫描面可能已空")
        self.assertGreaterEqual(len(self.registry), 60, "事件登记表异常")
        positive: set[str] = set()
        count = 0
        for page in self.pages:
            found, _ = event_claims(parse_rows(page.read_text(encoding="utf-8")).get(LABEL_EVENTS, ""))
            count += len(found)
            positive.update(found)
        self.assertGreaterEqual(count, 25, "第 13 项正向事件引用仅 " + str(count) + " 处，判据可能已空转")
        self.assertGreaterEqual(len(positive), 20, "正向事件名仅 " + repr(sorted(positive)))
        self.assertLessEqual(positive, self.registry, "正向引用含未登记名字：" + repr(sorted(positive - self.registry)))

    def test_live_defect_shape_is_covered(self):
        # 本轮修复的活体形态：页面点名的必须是登记表里真实的一对一会话创建事件
        self.assertIn("conversation.direct_created", self.registry)
        self.assertNotIn("conversation.created", self.registry)
        by_stem = {page.stem: page for page in self.pages}
        page = by_stem["get-api-app-v1-conversations"]
        positive, _ = event_claims(parse_rows(page.read_text(encoding="utf-8"))[LABEL_EVENTS])
        self.assertIn("conversation.direct_created", positive)
        self.assertNotIn("conversation.created", positive)
        # 声明不存在的形态也必须活着（否则判据无法区分「正向断言」与「不发明」）
        ban = by_stem["post-api-admin-v1-moderation-accounts-account_id-ban"]
        _, negated = event_claims(parse_rows(ban.read_text(encoding="utf-8"))[LABEL_EVENTS])
        self.assertIn("account.banned", negated)

    def test_every_page_event_claim_is_registered(self):
        problems = []
        for page in self.pages:
            problems.extend(check_page(page.read_text(encoding="utf-8"), page.stem, self.registry))
        self.assertEqual(problems, [], NL.join(problems))


class RouteDocEventGuardSelfProofTest(unittest.TestCase):
    # 负向自证：虚构事件判红 / 已登记通过 / 同分句否定放行 / 跨分句否定不开脱 / 非事件点分名不误判。

    def setUp(self):
        self.registry = registered_events()

    def _page(self, cell: str) -> str:
        return "| # | 项目 | 内容 |" + NL + "|---|---|---|" + NL + "| 13 | " + LABEL_EVENTS + " | " + cell + " |" + NL

    def test_registered_event_passes(self):
        self.assertEqual(check_page(self._page("同事务发射 `message.created`（接收面 = 双方）"), "p", self.registry), [])

    def test_fabricated_event_is_flagged(self):
        problems = check_page(self._page("同事务发射 `message.fabricated_probe`"), "p", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("message.fabricated_probe", problems[0])

    def test_live_defect_name_is_flagged(self):
        problems = check_page(self._page("无（conversation.created / message.created 事件随 T-P2-05+ 接线）"), "p", self.registry)
        self.assertEqual([p for p in problems if "conversation.created" in p], problems)
        self.assertEqual(len(problems), 1)

    def test_negation_in_same_clause_is_exempt(self):
        self.assertEqual(check_page(self._page("无新增事件（`account.banned` 未登记，不发明）：靠凭证吊销生效"), "p", self.registry), [])

    def test_negation_does_not_excuse_other_clause(self):
        # 跨分句的「不新造」不得为别处的正向断言开脱
        problems = check_page(self._page("不新造 `report.created`；同事务发射 `message.fabricated_probe`"), "p", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("message.fabricated_probe", problems[0])

    def test_filename_and_field_names_are_not_events(self):
        # events.yaml 文件名、响应字段、任务编号都不归因为事件引用
        self.assertEqual(check_page(self._page("见 events.yaml 与 `meta.rate_limit`（T-P2-05）"), "p", self.registry), [])

    def test_missing_row_is_flagged(self):
        text = "| # | 项目 | 内容 |" + NL + "|---|---|---|" + NL + "| 12 | 限流与超时 | 无 |" + NL
        problems = check_page(text, "p", self.registry)
        self.assertEqual(len(problems), 1)
        self.assertIn("缺", problems[0])
