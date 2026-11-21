"""`docs/01-progress.md` 的 T 任务台账与阶段汇总表必须自洽，断点卡必须指向唯一未完成任务（D-A-357）。

`docs/01-progress.md` 是**唯一进度真相源**：每行一个 T 任务（`| T-P<n>-<nn> | P<n> |
状态 | 提交 | 依据 | 证据 | 备注 |`）、P0—P8 阶段汇总表、以及断点续接卡里的
「下一任务编号」。D-A-349 只守 `README.md` 自述数字 ↔ 阶段汇总表；README 已修好后，
**台账本体与断点卡自身仍无判据**：

- 任务行可被漏写 / 重复 / 顺序错乱，而汇总表数字照旧——下一轮会话按表续跑会跳号或重做。
- 断点卡「下一任务编号」可与表内唯一「未开始」行不一致（历史上长期写成「无」），
  冷启动会误判为全部完成。
- 已完成行可缺提交证据，未开始行可不点名阻塞编号（`B-00x`），使「缺席不伪造」纪律
  在文档层失去机械校验。

判据口径（宁窄不宽，沿用 D-A-248…356 的「先实测、只认显式形态」纪律）：

1. 任务行必须恰好是计划书第 7 节的 80 个编号，按 `T-P0-01 … T-P8-08` 顺序出现且不重复；
   第二列阶段必须与编号前缀一致。
2. 每个阶段的汇总行必须满足「任务数 = 已完成 + 环境缺席 + 进行中」，且与任务行逐阶段
   实际计数相等；九行求和必须等于合计行。
3. 断点卡 `**下一任务编号**：**<id>**` 必须命中一次，且 `<id>` 等于表内唯一的未开始任务；
   该行须点名对应 `B-00x` 阻塞编号。状态统计必须为「79 已完成 / 1 未开始 / 0 进行中」。
4. 已完成行的提交列必须非空、非 `—`，且含 7 位以上十六进制短哈希或显式「见提交」；
   未开始行必须在证据 / 备注中同时出现 `B-00x` 与「缺席」。
5. 纯函数负向自证：漏号、重复、乱序、阶段不符、汇总不平、断点卡写「无」、已完成行
   无提交证据，均须判红并逐条点名。
"""

from __future__ import annotations

import re
import unittest
from dataclasses import dataclass
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PROGRESS = REPO_ROOT / "docs" / "01-progress.md"

# 计划书第 7 节 P0—P8 各阶段任务数。
EXPECTED_PHASE_SIZES = {
    "P0": 8,
    "P1": 11,
    "P2": 12,
    "P3": 6,
    "P4": 7,
    "P5": 9,
    "P6": 11,
    "P7": 8,
    "P8": 8,
}
EXPECTED_IDS = [
    f"T-P{p}-{i:02d}" for p, size in ((int(k[1]), v) for k, v in EXPECTED_PHASE_SIZES.items()) for i in range(1, size + 1)
]
ALLOWED_STATUSES = {"未开始", "进行中", "已完成"}
HEX_COMMIT = re.compile(r"\b[0-9a-f]{7,40}\b")
BLOCKER_ID = re.compile(r"B-0\d{2}")

# | T-P8-02 | P8 | 未开始 | — | 第 15 节指标 | 缺席（B-004：…） | … |
TASK_ROW = re.compile(
    r"^\|\s*(T-P([0-8])-(\d{2}))\s*\|\s*(P[0-8])\s*\|\s*(未开始|进行中|已完成)\s*\|(.*)$",
    re.MULTILINE,
)
# | P0 | 8 | 8 | 0 | — |
PHASE_ROW = re.compile(
    r"^\|\s*(P[0-8])\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*"
    r"\|\s*\*{0,2}(\d+)\*{0,2}\s*\|\s*([^|]*)\|",
    re.MULTILINE,
)
TOTAL_ROW = re.compile(
    r"^\|\s*\*{0,2}合计\*{0,2}\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*"
    r"\|\s*\*{0,2}(\d+)\*{0,2}\s*\|",
    re.MULTILINE,
)
NEXT_TASK = re.compile(r"\*\*下一任务编号\*\*：\*\*([^*\n]+?)\*\*")


@dataclass(frozen=True)
class TaskRow:
    task_id: str
    phase: str
    status: str
    tail: str

    @property
    def commit_cell(self) -> str:
        return self.tail.split("|", 1)[0].strip()


def parse_task_rows(text: str) -> list[TaskRow]:
    """只认七列任务行；`T-P8-02 缺席说明` 之类的说明行不会命中。"""
    return [
        TaskRow(task_id=m.group(1), phase=m.group(4), status=m.group(5), tail=m.group(6))
        for m in TASK_ROW.finditer(text)
    ]


def parse_phase_summary(text: str) -> tuple[dict[str, tuple[int, int, int]], tuple[int, int, int] | None]:
    """返回 (阶段 -> (任务数, 已完成, 环境缺席), 合计行或 None)。"""
    rows = {
        m.group(1): (int(m.group(2)), int(m.group(3)), int(m.group(4)))
        for m in PHASE_ROW.finditer(text)
    }
    total_match = TOTAL_ROW.search(text)
    total = (
        (int(total_match.group(1)), int(total_match.group(2)), int(total_match.group(3)))
        if total_match
        else None
    )
    return rows, total


def parse_next_task(text: str) -> str | None:
    matches = NEXT_TASK.findall(text)
    return matches[0].strip() if len(matches) == 1 else None


def ledger_problems(text: str) -> list[str]:
    """把任务台账、阶段汇总、断点卡的硬性一致性缺口逐条返回；空列表表示自洽。"""
    problems: list[str] = []
    rows = parse_task_rows(text)
    ids = [r.task_id for r in rows]

    if ids != EXPECTED_IDS:
        if len(ids) != len(EXPECTED_IDS):
            problems.append(f"任务行数量 {len(ids)}，期望 {len(EXPECTED_IDS)}")
        for got, want in zip(ids, EXPECTED_IDS):
            if got != want:
                problems.append(f"任务行顺序不符：期望 {want}，实际 {got}")
                break
        duplicated = sorted({i for i in ids if ids.count(i) > 1})
        if duplicated:
            problems.append(f"任务行重复：{duplicated}")
        missing = sorted(set(EXPECTED_IDS) - set(ids))
        extra = sorted(set(ids) - set(EXPECTED_IDS))
        if missing:
            problems.append(f"缺失任务行：{missing}")
        if extra:
            problems.append(f"未登记任务行：{extra}")

    for row in rows:
        if f"T-P{row.phase[1]}-" not in row.task_id:
            problems.append(f"{row.task_id} 的阶段列 {row.phase} 与编号不一致")
        if row.status not in ALLOWED_STATUSES:
            problems.append(f"{row.task_id} 状态非法：{row.status}")

    actual = {
        phase: (
            sum(1 for r in rows if r.phase == phase),
            sum(1 for r in rows if r.phase == phase and r.status == "已完成"),
            sum(1 for r in rows if r.phase == phase and r.status == "未开始"),
            sum(1 for r in rows if r.phase == phase and r.status == "进行中"),
        )
        for phase in EXPECTED_PHASE_SIZES
    }
    summary, total = parse_phase_summary(text)
    if set(summary) != set(EXPECTED_PHASE_SIZES):
        problems.append(f"阶段汇总行不完整：{sorted(summary)}")
    for phase, (declared, done, absent) in summary.items():
        if phase not in actual:
            continue
        real_total, real_done, real_absent, real_running = actual[phase]
        if declared != real_total:
            problems.append(f"{phase} 汇总任务数 {declared} ≠ 台账实际 {real_total}")
        if done + absent > declared:
            problems.append(f"{phase} 汇总行不平：已完成 {done} + 缺席 {absent} > 任务数 {declared}")
        if real_running:
            problems.append(f"{phase} 存在 {real_running} 项「进行中」，终态进度表不允许悬置")
        if done != real_done:
            problems.append(f"{phase} 汇总已完成 {done} ≠ 台账实际 {real_done}")
        if absent != real_absent:
            problems.append(f"{phase} 汇总缺席 {absent} ≠ 台账实际 {real_absent}")
    if total is None:
        problems.append("缺少合计行")
    else:
        sums = (
            sum(v[0] for v in summary.values()),
            sum(v[1] for v in summary.values()),
            sum(v[2] for v in summary.values()),
        )
        if total != sums:
            problems.append(f"合计行 {total} ≠ 九行求和 {sums}")
        if total[0] != len(EXPECTED_IDS):
            problems.append(f"合计任务数 {total[0]} ≠ {len(EXPECTED_IDS)}")

    unfinished = [r.task_id for r in rows if r.status == "未开始"]
    next_task = parse_next_task(text)
    if next_task is None:
        problems.append("断点卡「下一任务编号」缺失或重复")
    elif next_task != (unfinished[0] if unfinished else None):
        problems.append(f"断点卡下一任务 {next_task} ≠ 台账唯一未开始任务 {unfinished or '无'}")
    elif NEXT_TASK.search(text) and not BLOCKER_ID.search(_next_task_line(text)):
        problems.append(f"断点卡下一任务 {next_task} 未点名 B-00x 阻塞编号")

    for row in rows:
        if row.status == "已完成":
            cell = row.commit_cell
            if not cell or cell in {"—", "-"}:
                problems.append(f"{row.task_id} 已完成但无提交证据")
            elif not HEX_COMMIT.search(cell) and "见提交" not in cell:
                problems.append(f"{row.task_id} 提交列既无短哈希也无「见提交」：{cell[:40]}")
        elif row.status == "未开始":
            if not BLOCKER_ID.search(row.tail):
                problems.append(f"{row.task_id} 未开始但未点名 B-00x 阻塞")
            if "缺席" not in row.tail:
                problems.append(f"{row.task_id} 未开始但未写明「缺席」口径")
    return problems


def _next_task_line(text: str) -> str:
    for line in text.splitlines():
        if NEXT_TASK.search(line):
            return line
    return ""


class ProgressLedgerGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.text = PROGRESS.read_text(encoding="utf-8")

    def test_task_ledger_is_complete_and_ordered(self) -> None:
        rows = parse_task_rows(self.text)
        self.assertEqual(len(rows), 80)
        self.assertEqual([r.task_id for r in rows], EXPECTED_IDS)
        self.assertEqual([r.task_id for r in rows], sorted(set(r.task_id for r in rows), key=EXPECTED_IDS.index))

    def test_phase_summary_matches_task_rows(self) -> None:
        rows = parse_task_rows(self.text)
        summary, total = parse_phase_summary(self.text)
        self.assertEqual(set(summary), set(EXPECTED_PHASE_SIZES))
        for phase, size in EXPECTED_PHASE_SIZES.items():
            declared, done, absent = summary[phase]
            real = [r.status for r in rows if r.phase == phase]
            self.assertEqual(declared, size)
            self.assertEqual(done + absent, size, phase)
            self.assertEqual(done, real.count("已完成"), phase)
            self.assertEqual(absent, real.count("未开始"), phase)
            self.assertEqual(real.count("进行中"), 0, phase)
        self.assertEqual(total, (80, 79, 1))

    def test_breakpoint_card_points_at_sole_unfinished_task(self) -> None:
        rows = parse_task_rows(self.text)
        unfinished = [r.task_id for r in rows if r.status == "未开始"]
        self.assertEqual(unfinished, ["T-P8-02"])
        self.assertEqual(parse_next_task(self.text), unfinished[0])
        self.assertIn("B-004", _next_task_line(self.text))
        statuses = [r.status for r in rows]
        self.assertEqual(statuses.count("已完成"), 79)
        self.assertEqual(statuses.count("进行中"), 0)

    def test_completed_rows_cite_commits_and_absent_rows_name_blocker(self) -> None:
        for row in parse_task_rows(self.text):
            if row.status == "已完成":
                cell = row.commit_cell
                self.assertNotIn(cell, {"", "—", "-"}, row.task_id)
                self.assertTrue(HEX_COMMIT.search(cell) or "见提交" in cell, row.task_id)
            elif row.status == "未开始":
                self.assertRegex(row.tail, BLOCKER_ID, row.task_id)
                self.assertIn("缺席", row.tail, row.task_id)

    def test_live_ledger_has_no_problems(self) -> None:
        self.assertEqual(ledger_problems(self.text), [])

    def test_parsers_reject_corrupted_ledger(self) -> None:
        """纯函数负向自证：真实台账的每类漂移都必须判红而非静默放行。"""
        rows = parse_task_rows(self.text)
        summary, total = parse_phase_summary(self.text)
        self.assertTrue(rows and summary and total)

        # 1) 漏号：删掉一行任务行。
        missing_id = rows[3].task_id
        dropped = self.text.replace(
            next(l for l in self.text.splitlines() if l.startswith(f"| {missing_id} ")),
            "",
            1,
        )
        self.assertTrue(any(missing_id in p for p in ledger_problems(dropped)))

        # 2) 重复：把 T-P0-01 行再贴一次。
        first = next(l for l in self.text.splitlines() if l.startswith("| T-P0-01 "))
        self.assertTrue(any("重复" in p for p in ledger_problems(self.text + "\n" + first + "\n")))

        # 3) 断点卡写「无」：唯一未开始任务仍在，必须判红。
        no_next = self.text.replace("**下一任务编号**：**T-P8-02**", "**下一任务编号**：**无**", 1)
        self.assertTrue(any("断点卡下一任务" in p for p in ledger_problems(no_next)))

        # 4) 汇总不平：P8 已完成从 7 改成 6。
        skewed = self.text.replace("| P8 | 8 | 7 | 1 |", "| P8 | 8 | 6 | 1 |", 1)
        self.assertNotEqual(skewed, self.text)
        self.assertTrue(any("P8 汇总已完成" in p for p in ledger_problems(skewed)))

        # 5) 已完成行缺提交证据：把 T-P0-01 的提交列改成「—」。
        first_row = next(l for l in self.text.splitlines() if l.startswith("| T-P0-01 |"))
        cells = first_row.split("|")
        cells[4] = " — "
        broken = self.text.replace(first_row, "|".join(cells).rstrip(), 1)
        self.assertTrue(any("T-P0-01 已完成但无提交证据" in p for p in ledger_problems(broken)))

        # 6) 未开始行漏点名阻塞：去掉 T-P8-02 行的 B-004。
        absent_row = next(l for l in self.text.splitlines() if l.startswith("| T-P8-02 |"))
        self.assertTrue(any("B-00" in p for p in ledger_problems(self.text.replace(absent_row, "| T-P8-02 | P8 | 未开始 | — | 第 15 节指标 | 缺席 |", 1))))


if __name__ == "__main__":
    unittest.main()
