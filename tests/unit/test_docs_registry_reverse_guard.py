"""文档 ↔ 登记表的**反向**判据：文档里不得出现未登记的错误码 / 事件类型（D-A-272）。

背景：`tests/unit/test_docs_api.py` 的两条判据是**单向**的——只断言「登记表里的每一条都在文档里
出现」，不检查「文档里出现的是否都在登记表里」。于是：

- `docs/error-codes.md` 可以凭空多出一行 `OCH-9999`，对外承诺一个服务端永不返回的错误码；
- `docs/events-guide.md` 第 2 节分组表可以凭空多出一个事件类型，消费方会为永不发生的事件写
  处理分支、做告警与容量规划。

实测取证（先测后施工，两个方向都判绿）：把 `OCH-9999` 插进错误码表首行、把幽灵事件插进事件
分组表 media 行，`test_docs_api` 10 项**全部 OK**。而「幽灵登记项」比「遗漏登记项」更危险：
遗漏会被既有单向判据发现，幽灵项没有任何机器判据——只在第三方集成时才暴露为「按文档实现了但
服务端从不返回」。

本守卫只补齐**反向**（正向由 `test_docs_api` 守住），并保留双向活体与扫描面非平凡断言，
防止把文档删空后判据恒真。

判据：

1. `docs/error-codes.md` 全文出现的错误码必须全部登记在 `contracts/errors.yaml`（幽灵即判红）；
2. `docs/events-guide.md` 第 2 节事件分组表列出的事件类型必须全部登记在 `contracts/events.yaml`
   （幽灵即判红）；
3. 扫描面非平凡且**双向活体**：登记表规模、文档中出现的条目数都必须达到实际规模量级，
   且必须各含一条已知在场条目（防解析失效后判据恒真）；
4. 纯函数自证：幽灵错误码 / 幽灵事件类型必须被判定为违例，合法值必须放行。
"""

from __future__ import annotations

import re
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl.contractgen.model import load_contract_model  # noqa: E402

ERROR_DOC = REPO_ROOT / "docs" / "error-codes.md"
EVENTS_DOC = REPO_ROOT / "docs" / "events-guide.md"

ERROR_CODE = re.compile(r"OCH-\d{4}")
EVENT_ID = re.compile(r"[a-z][a-z0-9_]*(?:\.[a-z0-9_]+)+")

# 实际规模量级下限（当前 41 码 / 66 事件；留出合理余量但能识别「文档被删空」）
MIN_REGISTERED_CODES = 30
MIN_REGISTERED_EVENTS = 50
# 文档侧出现的条目数下限（同上，防解析失效后恒真）
MIN_DOC_CODES = 30
MIN_DOC_EVENTS = 50


def registered_codes() -> set[str]:
    return {err["code"] for err in load_contract_model(REPO_ROOT).error_codes()}


def registered_events() -> set[str]:
    return {event_id for _, event_id, _, _ in load_contract_model(REPO_ROOT).event_types()}


def guide_event_ids(text: str) -> list[str]:
    """从事件导览第 2 节的分组表里抽出事件类型（单元格内以 / 分隔）。"""
    section = text.split("## 2.")[1].split("## 3.")[0]
    found: list[str] = []
    for line in section.splitlines():
        if not line.startswith("|"):
            continue
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) < 2 or cells[0] in {"组", "---"}:
            continue
        for token in cells[1].split("/"):
            token = token.strip()
            if EVENT_ID.fullmatch(token):
                found.append(token)
    return found


def phantom(mentioned: set[str] | list[str], registered: set[str]) -> list[str]:
    """文档里出现、但登记表里没有的条目（反向违例）。"""
    return sorted(set(mentioned) - registered)


class RegistryReverseGuardTest(unittest.TestCase):
    def setUp(self):
        self.model = load_contract_model(REPO_ROOT)
        self.codes = registered_codes()
        self.events = registered_events()

    def test_error_codes_doc_mentions_only_registered_codes(self):
        text = ERROR_DOC.read_text(encoding="utf-8")
        mentioned = set(ERROR_CODE.findall(text))
        self.assertGreaterEqual(
            len(mentioned), MIN_DOC_CODES, "错误码文档里解析到的码过少，判据可能已失效：" + str(len(mentioned))
        )
        self.assertIn("contracts/errors.yaml", text, "错误码文档已不再声明契约源")
        ghosts = phantom(mentioned, self.codes)
        self.assertEqual(ghosts, [], "错误码文档出现未登记错误码（对外承诺永不返回的码）：" + repr(ghosts))

    def test_events_guide_lists_only_registered_events(self):
        text = EVENTS_DOC.read_text(encoding="utf-8")
        listed = guide_event_ids(text)
        self.assertGreaterEqual(
            len(listed), MIN_DOC_EVENTS, "事件导览分组表解析到的事件过少，判据可能已失效：" + str(len(listed))
        )
        self.assertIn("contracts/events.yaml", text, "事件导览已不再声明契约源")
        ghosts = phantom(listed, self.events)
        self.assertEqual(ghosts, [], "事件导览列出未登记事件类型（消费方会为永不发生的事件写分支）：" + repr(ghosts))

    def test_scan_surface_is_not_trivial(self):
        """两侧规模都非平凡，且各含一条已知在场条目（双向活体，防解析失效后恒真）。"""
        self.assertGreaterEqual(len(self.codes), MIN_REGISTERED_CODES, "登记错误码过少")
        self.assertGreaterEqual(len(self.events), MIN_REGISTERED_EVENTS, "登记事件过少")
        code_text = ERROR_DOC.read_text(encoding="utf-8")
        events_text = EVENTS_DOC.read_text(encoding="utf-8")

        live_code = "OCH-1001"  # 缺失必填字段：长期在册且文档必列
        self.assertIn(live_code, self.codes, "活体错误码已不在登记表：" + live_code)
        self.assertIn(live_code, code_text, "活体错误码已不在文档：" + live_code)

        live_event = "message.created"  # 核心事件，登记与导览必列
        self.assertIn(live_event, self.events, "活体事件已不在登记表：" + live_event)
        self.assertIn(live_event, guide_event_ids(events_text), "活体事件已不在导览分组表：" + live_event)

    def test_phantom_detection_is_self_proving(self):
        """纯函数自证：幽灵条目必须被判红，合法条目必须放行（不依赖改仓库文件）。"""
        self.assertEqual(phantom({"OCH-1001", "OCH-9999"}, {"OCH-1001"}), ["OCH-9999"])
        self.assertEqual(phantom(["message.created", "media.ghost_probe_event"], {"message.created"}),
                         ["media.ghost_probe_event"])
        self.assertEqual(phantom({"OCH-1001"}, {"OCH-1001"}), [])


if __name__ == "__main__":
    unittest.main()
