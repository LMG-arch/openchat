"""`docs/blockers.md` 阻塞登记册必须自洽，且与进度台账互证（D-A-358）。

D-A-349 守 README 自述数字 ↔ 阶段汇总；D-A-357 守台账本体 / 汇总 / 断点卡。但**阻塞登记册**
（B-001…）本身仍无判据，容易出现四类文档层失真：

1. 编号重复 / 跳号 / 非法日期——登记册不再是可引用的稳定编号空间。
2. 文档里引用了从未登记的 `B-00x`（幽灵阻塞编号），读者无从追溯。
3. 台账「未开始（缺席）」行所引阻塞被标成「已解除 / 已裁决」——任务本应恢复却仍缺席，
   或反之，阻塞状态被人为放宽。
4. 出现「待用户裁决 / 等用户确认」这类悬置措辞，违背用户 2026-11-14 全局裁决第 5 条
   （Agent 须自行按三件套优先级裁决，不留悬置状态）。

判据口径（宁窄不宽，沿用 D-A-248…357「只认显式形态」纪律）：

- 只认形如 `| B-<3 位数字> | <YYYY-MM-DD> | … | <类别> | <状态> | … |` 的七列表行；
  说明段落（`## 2026-…`、`- **决定**`）不参与解析。
- 状态列必须以 `已解除 / 已裁决 / 观察 / 阻塞 / 未解除` 之一开头（允许粗体与括号补充）。
- 编号须从 `B-001` 起连续、无重复。
- 进度台账每个「未开始」行至少点名一个登记册内编号，且该阻塞不得是 `已解除 / 已裁决`。
- `README.md` 与 `docs/*.md` 中出现的每个 `B-0xx` 都必须在登记册中有定义。
- 登记册全文不得出现 `待用户裁决 / 等用户确认 / 待用户确认 / 等待用户确认`。
"""

from __future__ import annotations

import re
import sys
import unittest
from dataclasses import dataclass
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from test_progress_ledger_guard import BLOCKER_ID, parse_task_rows

REPO_ROOT = Path(__file__).resolve().parents[2]
BLOCKERS = REPO_ROOT / "docs" / "blockers.md"
PROGRESS = REPO_ROOT / "docs" / "01-progress.md"
README = REPO_ROOT / "README.md"
DOCS_DIR = REPO_ROOT / "docs"

REGISTRY_ROW = re.compile(r"^\|\s*(B-\d{3})\s*\|", re.MULTILINE)
DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
ALLOWED_STATUS_PREFIXES = ("已解除", "已裁决", "观察", "阻塞", "未解除")
RESOLVED_PREFIXES = ("已解除", "已裁决")
SUSPENDED_PHRASES = ("待用户裁决", "等用户确认", "待用户确认", "等待用户确认")
# `docs/working-notes.md` 是历史工作记录，允许引用交接原文；登记册与台账才是终态文档。


@dataclass(frozen=True)
class RegistryRow:
    blocker_id: str
    date: str
    category: str
    status: str
    raw: str

    @property
    def resolved(self) -> bool:
        return self.status.lstrip("*").startswith(RESOLVED_PREFIXES)


def parse_registry(text: str) -> list[RegistryRow]:
    """只解析七列登记行；非表格行（结论 / 复评段落）一律忽略。"""
    rows: list[RegistryRow] = []
    for line in text.splitlines():
        m = REGISTRY_ROW.match(line)
        if not m:
            continue
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if len(cells) != 7:
            # 列数异常仍登记，交给 problems 逐条点名。
            rows.append(RegistryRow(m.group(1), "", "", "", line))
            continue
        rows.append(RegistryRow(cells[0], cells[1], cells[4], cells[5], line))
    return rows


def registry_problems(text: str, progress_text: str) -> list[str]:
    """登记册自身缺口 + 与进度台账的互证缺口；空列表表示自洽。"""
    problems: list[str] = []
    rows = parse_registry(text)
    ids = [r.blocker_id for r in rows]

    duplicated = sorted({i for i in ids if ids.count(i) > 1})
    if duplicated:
        problems.append(f"阻塞编号重复：{duplicated}")
    expected = [f"B-{i:03d}" for i in range(1, len(rows) + 1)]
    if ids != expected:
        for got, want in zip(ids, expected):
            if got != want:
                problems.append(f"阻塞编号不连续：期望 {want}，实际 {got}")
                break
        extra = sorted(set(ids) - set(expected))
        if extra:
            problems.append(f"阻塞编号越界 / 跳号：{extra}")

    for row in rows:
        if not DATE.match(row.date):
            problems.append(f"{row.blocker_id} 登记日期非法：{row.date or '空'}")
        if not row.category:
            problems.append(f"{row.blocker_id} 类别列缺失")
        status = row.status.lstrip("*")
        if not status:
            problems.append(f"{row.blocker_id} 状态列缺失")
        elif not status.startswith(ALLOWED_STATUS_PREFIXES):
            problems.append(f"{row.blocker_id} 状态非法：{row.status[:30]}")

    defined = set(ids)
    for task in parse_task_rows(progress_text):
        if task.status != "未开始":
            continue
        cited = BLOCKER_ID.findall(task.tail)
        if not cited:
            problems.append(f"{task.task_id} 未开始但未点名阻塞编号")
            continue
        unknown = [c for c in cited if c not in defined]
        if unknown:
            problems.append(f"{task.task_id} 引用了未登记的阻塞：{unknown}")
        resolved = [c for c in cited if c in defined and next(r for r in rows if r.blocker_id == c).resolved]
        if resolved:
            problems.append(f"{task.task_id} 未开始但所引阻塞已标解除 / 已裁决：{resolved}")

    for phrase in SUSPENDED_PHRASES:
        if phrase in text:
            problems.append(f"出现悬置措辞「{phrase}」（须按三件套优先级自行裁决）")
    return problems


def referenced_blocker_ids(texts: list[str]) -> set[str]:
    found: set[str] = set()
    for text in texts:
        found.update(BLOCKER_ID.findall(text))
    return found


class BlockersRegistryGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.blockers = BLOCKERS.read_text(encoding="utf-8")
        cls.progress = PROGRESS.read_text(encoding="utf-8")
        cls.rows = parse_registry(cls.blockers)

    def test_registry_has_contiguous_unique_ids(self) -> None:
        ids = [r.blocker_id for r in self.rows]
        self.assertEqual(ids, [f"B-{i:03d}" for i in range(1, len(ids) + 1)])

    def test_registry_rows_have_required_cells(self) -> None:
        self.assertTrue(self.rows)
        for row in self.rows:
            self.assertRegex(row.date, DATE, row.blocker_id)
            self.assertTrue(row.category, row.blocker_id)
            self.assertTrue(row.status.lstrip("*").startswith(ALLOWED_STATUS_PREFIXES), row.blocker_id)

    def test_every_referenced_blocker_is_registered(self) -> None:
        texts = [README.read_text(encoding="utf-8")]
        texts += [p.read_text(encoding="utf-8") for p in sorted(DOCS_DIR.glob("*.md")) if p.name != "working-notes.md"]
        texts.append(self.progress)
        defined = {r.blocker_id for r in self.rows}
        missing = sorted(referenced_blocker_ids(texts) - defined)
        self.assertEqual(missing, [])

    def test_unfinished_task_cites_an_unresolved_blocker(self) -> None:
        unfinished = [t for t in parse_task_rows(self.progress) if t.status == "未开始"]
        self.assertEqual([t.task_id for t in unfinished], ["T-P8-02"])
        for task in unfinished:
            cited = BLOCKER_ID.findall(task.tail)
            self.assertTrue(cited, task.task_id)
            for blocker_id in cited:
                row = next(r for r in self.rows if r.blocker_id == blocker_id)
                self.assertFalse(row.resolved, f"{task.task_id} 所引 {blocker_id} 已标解除")

    def test_no_suspended_decision_phrases(self) -> None:
        for phrase in SUSPENDED_PHRASES:
            self.assertNotIn(phrase, self.blockers, phrase)

    def test_live_registry_has_no_problems(self) -> None:
        self.assertEqual(registry_problems(self.blockers, self.progress), [])

    def test_parser_rejects_corrupted_registry(self) -> None:
        """纯函数负向自证：每类漂移都必须判红并点名，不静默放行。"""
        self.assertTrue(self.rows)
        first = next(l for l in self.blockers.splitlines() if l.startswith("| B-001 "))

        # 1) 重复编号。
        duplicated = self.blockers + "\n" + first + "\n"
        self.assertTrue(any("重复" in p for p in registry_problems(duplicated, self.progress)))

        # 2) 跳号：B-002 改成 B-007。
        gap = self.blockers.replace("| B-002 |", "| B-007 |", 1)
        self.assertTrue(any("不连续" in p for p in registry_problems(gap, self.progress)))

        # 3) 非法日期。
        bad_date = self.blockers.replace("| B-001 | 2026-11-13 |", "| B-001 | 2026/11/13 |", 1)
        self.assertTrue(any("日期非法" in p for p in registry_problems(bad_date, self.progress)))

        # 4) 未开始任务引用幽灵阻塞：把 T-P8-02 行的 B-004 改成 B-099。
        absent_row = next(l for l in self.progress.splitlines() if l.startswith("| T-P8-02 |"))
        ghost_progress = self.progress.replace(absent_row, absent_row.replace("B-004", "B-099"), 1)
        self.assertTrue(any("未登记" in p for p in registry_problems(self.blockers, ghost_progress)))

        # 5) 未开始任务所引阻塞被标成已解除：B-004 行的「观察」改成「已解除」。
        resolved = next(l for l in self.blockers.splitlines() if l.startswith("| B-004 "))
        self.assertIn("**观察", resolved)
        loosened = self.blockers.replace(
            resolved, resolved.replace("**观察", "**已解除**（伪造）", 1), 1
        )
        self.assertTrue(any("已标解除" in p or "已解除" in p for p in registry_problems(loosened, self.progress)))

        # 6) 悬置措辞。
        suspended = self.blockers + "\n- 该事项待用户裁决。\n"
        self.assertTrue(any("悬置措辞" in p for p in registry_problems(suspended, self.progress)))


if __name__ == "__main__":
    unittest.main()
