"""docs/ 里点名的 `CFG-nn` / `KI-nnn` 编号必须真实存在，且「编号 ↔ 变量名」必须配对（D-A-246）。

D-A-237 只守住**源码字面量**里的「`CFG-n` 与变量名配对」，D-A-245 只守住**文档里的变量名**
必须已登记。两条判据之间仍有缺口：文档写一个**不存在的编号**（拼错 / 越界，如 `CFG-99`）或
指向一个**不存在的缺陷编号**（`KI-999`）时门禁全绿——`deployment.md` / `backup-restore.md` /
`known-issues.md` 是运维与复核的唯一书面依据，照编号去查字典 / 看缺陷表只会一无所获。

判据口径：
- 扫描面 `docs/*.md`，排除四份纯过程日志（记载历史轮次与虚构探针，属过程证据不是使用说明）；
- 编号必须存在：`CFG-nn` 命中 `config_dict.json`，`KI-nnn` 命中 `known-issues.md` 主表；
- **配对只认紧邻形态**：`CFG-n` 之后（可隔空白 / 全角或半角括号）紧跟反引号变量名时，
  该变量名必须是该编号的登记名。同段内其它变量名（如「备份目录必须在 `OCH_DATA_DIR` 之外」）
  是正常上下文，不参与配对——宽口径会把正常行判成张冠李戴（D-A-245 已实测）。
- **不反向要求**「字典每项 / 每个 KI 都要在文档出现」：文档颗粒度不是门禁面。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DOCS = REPO_ROOT / "docs"
DICT_JSON = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"
KNOWN_ISSUES = DOCS / "known-issues.md"
# 纯过程日志：记载历史轮次与虚构探针，属过程证据而非使用说明（新增条目必须写明理由）
PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
}
CFG_REF = re.compile(r"CFG-(\d{2})")
KI_REF = re.compile(r"KI-(\d{3})")
# 紧邻配对：CFG-n [+ 空白 / 括号] + 反引号变量名
CFG_PAIR = re.compile(r"CFG-(\d{2})\s*[（(]?\s*`(OCH_[A-Z][A-Z0-9_]*[A-Z0-9])`")
VAR = re.compile(r"OCH_[A-Z][A-Z0-9_]*[A-Z0-9](?![A-Z0-9_*])")
# 扫描面必须覆盖的活体编号（运维面真实存在的说明点，防判据退化为恒真）
REQUIRED_CFG = {"CFG-10", "CFG-16", "CFG-23"}
REQUIRED_KI = {"KI-018"}


def dictionary_by_cfg() -> dict[str, str]:
    data = json.loads(DICT_JSON.read_text(encoding="utf-8"))
    return {str(item["cfg"]): str(item["name"]) for item in data["variables"]}


def documented_texts() -> dict[str, str]:
    return {
        path.name: path.read_text(encoding="utf-8")
        for path in sorted(DOCS.glob("*.md"))
        if path.name not in PROCESS_LOGS
    }


def main_table_issue_ids() -> set[str]:
    """known-issues.md 主表里的 KI 编号（`| KI-nnn |` 单元格形态，避免正文引用自我证明）。"""
    text = KNOWN_ISSUES.read_text(encoding="utf-8")
    return {"KI-" + m.group(1) for m in re.finditer(r"^\|\s*KI-(\d{3})\s*\|", text, re.M)}


def cfg_refs() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for name, text in documented_texts().items():
        for match in CFG_REF.finditer(text):
            found.setdefault("CFG-" + match.group(1), set()).add(name)
    return found


def ki_refs() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for name, text in documented_texts().items():
        for match in KI_REF.finditer(text):
            found.setdefault("KI-" + match.group(1), set()).add(name)
    return found


def cfg_pairs() -> list[tuple[str, str, str, str]]:
    """返回 (CFG 编号, 文档名, 登记名, 文档写的名) 列表。"""
    by_cfg = dictionary_by_cfg()
    pairs: list[tuple[str, str, str, str]] = []
    for name, text in documented_texts().items():
        for match in CFG_PAIR.finditer(text):
            cfg = "CFG-" + match.group(1)
            pairs.append((cfg, name, by_cfg.get(cfg, ""), match.group(2)))
    return pairs


class DocsCfgKiReferenceGuardTest(unittest.TestCase):
    def test_every_documented_cfg_number_is_in_the_dictionary(self):
        known = dictionary_by_cfg()
        unknown = {cfg: where for cfg, where in cfg_refs().items() if cfg not in known}
        rendered = "; ".join(
            f"{cfg} @ {', '.join(sorted(where)[:3])}" for cfg, where in sorted(unknown.items())
        )
        self.assertEqual(unknown, {}, f"文档点名了字典中不存在的配置编号：{rendered}")

    def test_every_documented_ki_number_is_registered(self):
        known = main_table_issue_ids()
        unknown = {ki: where for ki, where in ki_refs().items() if ki not in known}
        rendered = "; ".join(
            f"{ki} @ {', '.join(sorted(where)[:3])}" for ki, where in sorted(unknown.items())
        )
        self.assertEqual(unknown, {}, f"文档点名了缺陷表中不存在的编号：{rendered}")

    def test_adjacent_cfg_number_and_variable_name_must_match(self):
        pairs = cfg_pairs()
        mismatched = [
            f"{cfg} 应为 {expected} 却写成 {actual} @ {where}"
            for cfg, where, expected, actual in pairs
            if expected != actual
        ]
        self.assertEqual(mismatched, [], "文档里 CFG 编号与变量名张冠李戴：" + "; ".join(mismatched))

    def test_scan_is_not_trivial(self):
        cfgs = cfg_refs()
        kis = ki_refs()
        pairs = cfg_pairs()
        self.assertGreaterEqual(
            len(cfgs), 8, "CFG 编号扫描面过小，判据可能恒真：" + ", ".join(sorted(cfgs))
        )
        self.assertGreaterEqual(
            len(pairs), 8, "紧邻配对样本过少，配对判据可能恒真：" + str(len(pairs))
        )
        self.assertEqual(
            REQUIRED_CFG - set(cfgs), set(), "扫描未覆盖运维面活体编号：" + str(REQUIRED_CFG - set(cfgs))
        )
        self.assertEqual(
            REQUIRED_KI - set(kis), set(), "扫描未覆盖缺陷表活体编号：" + str(REQUIRED_KI - set(kis))
        )
        self.assertGreaterEqual(len(main_table_issue_ids()), 18, "缺陷表主表行数异常，口径需复核")
        for name in PROCESS_LOGS:
            self.assertTrue((DOCS / name).exists(), f"排除项 {name} 不存在，排除理由需复核")

    def test_fabricated_numbers_are_detectable(self):
        # 判据非恒真：虚构编号必须能被解析出来并与真实集合不相交
        self.assertEqual(CFG_REF.findall("另见 CFG-99 与 CFG-10"), ["99", "10"])
        self.assertEqual(KI_REF.findall("另见 KI-999 与 KI-018"), ["999", "018"])
        known_cfgs = dictionary_by_cfg()
        known_kis = main_table_issue_ids()
        self.assertNotIn("CFG-99", known_cfgs)
        self.assertNotIn("KI-999", known_kis)
        # 紧邻配对的正负样例：隔字则不成对，紧邻则成对
        text = "由 CFG-10 `OCH_BACKUP_DIR` 指定；`OCH_DATA_DIR` 之外；CFG-10 条文"
        self.assertEqual(
            [(m.group(1), m.group(2)) for m in CFG_PAIR.finditer(text)], [("10", "OCH_BACKUP_DIR")]
        )
        self.assertEqual(VAR.findall("CFG-16 `OCH_WS_HEARTBEAT_SECONDS`"), ["OCH_WS_HEARTBEAT_SECONDS"])


if __name__ == "__main__":
    unittest.main()
