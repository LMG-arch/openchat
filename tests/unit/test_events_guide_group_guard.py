"""`docs/events-guide.md` 第 2 节的事件**分组归属**必须与契约一致（D-A-276）。

背景：`test_docs_api::test_every_registered_event_type_listed` 只断言「每个登记事件类型在文档里
出现过」——是**存在性**判据；`test_docs_registry_reverse_guard` 补了反向（文档不得出现未登记事件）。
两者都不检查**事件被写在哪个组**。

于是把 `message.created` 从 `message` 组挪到 `media` 组，两个判据都照常绿：事件 ID 仍登记、
仍出现、数量不变。而分组是消费方**订阅与路由的依据**——错误分组会让接入方按错的业务域
做权限、限流与告警分级，且没有任何门禁发现。

实测取证（先测后施工）：把 `message.created` 挪到 `media` 组 →
`test_docs_api` + `test_docs_registry_reverse_guard` 共 **14 项全部 OK**。

判据：

1. 文档第 2 节每个「组 → 事件列表」必须与契约 `(group, event_id)` 映射**逐组相等**
   （组名、组内成员双向都不得有差）；
2. 扫描面非平凡 + **活体**：契约组数与事件数、文档解析到的组数与事件数都必须达到实际量级，
   且必须含已知条目（防解析失效后判据恒真）；
3. 纯函数自证：挪组、凭空增组、少写事件三类腐化都必须判红（不依赖改仓库文件）。

口径取舍（宁窄不宽，同 D-A-272 / 274 / 275）：只比对**第 2 节分组表**，不看正文散落提及；
正文叙述里的分组语境无法机械判定，宽口径会大量假阳性。
"""

from __future__ import annotations

import re
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl.contractgen.model import load_contract_model  # noqa: E402

EVENTS_DOC = REPO_ROOT / "docs" / "events-guide.md"
EVENT_ID = re.compile(r"[a-z][a-z0-9_]*(?:\.[a-z0-9_]+)+")

MIN_GROUPS = 8
MIN_EVENTS = 50


def contract_groups() -> dict[str, set[str]]:
    groups: dict[str, set[str]] = {}
    for group, event_id, _version, _summary in load_contract_model(REPO_ROOT).event_types():
        groups.setdefault(group, set()).add(event_id)
    return groups


def doc_groups(text: str) -> dict[str, set[str]]:
    """第 2 节分组表 → {组名: 事件集合}。"""
    section = text.split("## 2.")[1].split("## 3.")[0]
    groups: dict[str, set[str]] = {}
    for line in section.splitlines():
        if not line.startswith("|"):
            continue
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) < 2 or cells[0] in {"组", "---"}:
            continue
        found = {
            token.strip()
            for token in cells[1].split("/")
            if EVENT_ID.fullmatch(token.strip())
        }
        if found:
            groups.setdefault(cells[0], set()).update(found)
    return groups


def group_diff(doc: dict[str, set[str]], contract: dict[str, set[str]]) -> dict[str, dict[str, list[str]]]:
    """逐组差异：{组: {"文档多出": [...], "文档缺少": [...]}}。纯函数，供负向自证复用。"""
    diff: dict[str, dict[str, list[str]]] = {}
    for group in sorted(set(doc) | set(contract)):
        got, want = doc.get(group, set()), contract.get(group, set())
        if got != want:
            diff[group] = {"文档多出": sorted(got - want), "文档缺少": sorted(want - got)}
    return diff


class EventsGuideGroupGuardTest(unittest.TestCase):
    def setUp(self):
        self.contract = contract_groups()
        self.doc = doc_groups(EVENTS_DOC.read_text(encoding="utf-8"))

    def test_every_event_sits_in_its_registered_group(self):
        self.assertGreaterEqual(len(self.contract), MIN_GROUPS,
                                "契约组数异常：" + str(len(self.contract)))
        diff = group_diff(self.doc, self.contract)
        self.assertEqual(diff, {}, "事件分组归属与契约不一致（消费方会按错业务域订阅）：" + repr(diff))

    def test_scan_surface_is_not_trivial_and_alive(self):
        contract_events = {e for ids in self.contract.values() for e in ids}
        doc_events = {e for ids in self.doc.values() for e in ids}
        self.assertGreaterEqual(len(contract_events), MIN_EVENTS,
                                "契约事件数异常：" + str(len(contract_events)))
        self.assertGreaterEqual(len(doc_events), MIN_EVENTS,
                                "文档解析到的事件数过少，判据可能已失效：" + str(len(doc_events)))
        self.assertGreaterEqual(len(self.doc), MIN_GROUPS,
                                "文档解析到的组数过少：" + str(len(self.doc)))
        for live in ("message.created", "account.registered"):
            self.assertIn(live, contract_events, "活体事件已不在契约：" + live)
            self.assertIn(live, doc_events, "活体事件已不在文档：" + live)

    def test_group_diff_is_self_proving(self):
        """纯函数自证：挪组 / 增组 / 漏写都必须判红，一致时必须放行。"""
        contract = {"message": {"message.created", "message.read"}, "media": {"media.upload_completed"}}
        self.assertEqual(group_diff(contract, contract), {})
        moved = {"message": {"message.read"}, "media": {"media.upload_completed", "message.created"}}
        diff = group_diff(moved, contract)
        self.assertIn("message", diff)
        self.assertIn("文档缺少", diff["message"])
        self.assertIn("media", diff)
        self.assertIn("文档多出", diff["media"])
        extra_group = dict(contract, bogus={"bogus.event"})
        self.assertIn("bogus", group_diff(extra_group, contract))


if __name__ == "__main__":
    unittest.main()
