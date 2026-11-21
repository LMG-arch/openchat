"""`README.md` 自述的 T 任务完成 / 缺席账目必须与 `docs/01-progress.md` 阶段汇总表一致（D-A-349）。

`README.md`「仓库状态」一节是仓库门面，向读者自述总账：

    80 个 T 任务中 79 项完成，1 项因环境缺失缺席（T-P8-02 真机兼容受 B-004）

`docs/01-progress.md` 的阶段汇总表是**唯一进度真相源**（按 P0—P8 逐阶段统计任务数 /
已完成 / 环境缺席 / 缺席任务，末行合计）。两处此前**没有任何判据**：

- 既有守卫覆盖接口 / 错误码 / 事件 / CFG / 路径 / 头名等**内容登记性**（D-A-225…348），
  不核「任务账目」；D-A-348 只守 `docs/api/index.md` 的契约规模数字，不涉及 T 任务。
- 实测缺陷：9 项 Android 授权补做（T-P1-09 / T-P2-11 / T-P3-02 / T-P3-03 / T-P4-06 /
  T-P5-07 / T-P6-10 / T-P7-02 / T-P7-03）全部完成后，`README.md` 仍写「70 项完成，
  10 项因环境缺失缺席」，与进度表「79 / 1」矛盾；直到本轮才被发现。

后果：README 是外部读者与新一轮会话最先看到的完成度声明；数字漂移会把 9 个已完成任务
误报为缺席，也可能反向把缺席任务谎报为完成——两者都直接污染验收与续跑判断。

判据口径（宁窄不宽，沿用 D-A-248…348 的「先实测、只认显式形态」纪律）：

1. 只认 README 中 `N 个 T 任务中 D 项完成，A 项因环境缺失缺席（…）` 这一条显式句式，
   必须至少命中一次；解析出的总数 / 完成 / 缺席必须与阶段汇总表**逐项相等**。
2. 阶段汇总表按 `| P<n> | 任务数 | 已完成 | 环境缺席 | 缺席任务 |` 九行解析，每行必须
   满足「任务数 = 已完成 + 环境缺席」，末行合计必须与九行求和一致，防止表内自相矛盾。
3. README 缺席说明里点名的 `T-P<n>-<nn>` 集合必须与进度表缺席任务列点名的集合相等：
   缺席数为 0 时两处都不得点名；缺席数 > 0 时不得漏报或虚报。
4. 纯函数负向自证：`70/10`、`79/2`、漏句式、表内不平、缺席任务集合不符均须判红并点名。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
README = REPO_ROOT / "README.md"
PROGRESS = REPO_ROOT / "docs" / "01-progress.md"

TASK_ID = re.compile(r"T-P[0-8]-\d{2}")

README_CLAIM = re.compile(
    r"(\d+)\s*个\s*T\s*任务中\s*(\d+)\s*项完成\s*[，,]\s*(\d+)\s*项因环境缺失缺席([^\n]*)"
)

# | P0 | 8 | 8 | 0 | — |
STAGE_ROW = re.compile(
    r"^\|\s*(P[0-8])\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*"
    r"\|\s*\*{0,2}(\d+)\*{0,2}\s*\|\s*([^|]*)\|",
    re.MULTILINE,
)
TOTAL_ROW = re.compile(
    r"^\|\s*\*{0,2}合计\*{0,2}\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*\|\s*\*{0,2}(\d+)\*{0,2}\s*"
    r"\|\s*\*{0,2}(\d+)\*{0,2}\s*\|",
    re.MULTILINE,
)

EXPECTED_STAGES = [f"P{i}" for i in range(9)]


def parse_readme_claim(text: str) -> list[tuple[int, int, int, str]]:
    """返回 [(总数, 已完成, 缺席, 其余说明)]；句式未命中返回空列表。"""
    return [
        (int(m.group(1)), int(m.group(2)), int(m.group(3)), m.group(4))
        for m in README_CLAIM.finditer(text)
    ]


def parse_progress_table(text: str) -> tuple[dict[str, tuple[int, int, int, str]], tuple[int, int, int] | None]:
    """返回 (阶段 -> (任务数, 已完成, 缺席, 缺席任务原文), 合计行或 None)。"""
    rows = {
        m.group(1): (int(m.group(2)), int(m.group(3)), int(m.group(4)), m.group(5).strip())
        for m in STAGE_ROW.finditer(text)
    }
    total_match = TOTAL_ROW.search(text)
    total = (
        (int(total_match.group(1)), int(total_match.group(2)), int(total_match.group(3)))
        if total_match
        else None
    )
    return rows, total


def absent_ids(note: str) -> set[str]:
    return set(TASK_ID.findall(note))


def check_accounting(readme_text: str, progress_text: str) -> list[str]:
    """纯函数：返回逐条违约描述；账目一致时返回空列表。"""
    violations: list[str] = []
    claims = parse_readme_claim(readme_text)
    if not claims:
        violations.append("README：未找到「N 个 T 任务中 D 项完成，A 项因环境缺失缺席」句式")

    rows, total = parse_progress_table(progress_text)
    for stage in EXPECTED_STAGES:
        if stage not in rows:
            violations.append(f"进度表：缺少阶段 {stage} 汇总行")
    if total is None:
        violations.append("进度表：缺少合计行")

    sum_total = sum_total_done = sum_absent = 0
    progress_absent: set[str] = set()
    for stage, (tasks, done, absent, note) in sorted(rows.items()):
        if done + absent != tasks:
            violations.append(
                f"进度表 {stage}：任务数 {tasks} ≠ 已完成 {done} + 环境缺席 {absent}"
            )
        sum_total += tasks
        sum_total_done += done
        sum_absent += absent
        progress_absent |= absent_ids(note)

    if total is not None:
        declared_total, declared_done, declared_absent = total
        if (declared_total, declared_done, declared_absent) != (sum_total, sum_total_done, sum_absent):
            violations.append(
                "进度表合计行：写了 "
                f"{declared_total}/{declared_done}/{declared_absent}，"
                f"九阶段求和为 {sum_total}/{sum_total_done}/{sum_absent}"
            )

    for claim_total, claim_done, claim_absent, note in claims:
        if claim_total != sum_total:
            violations.append(f"README：写了总数 {claim_total}，进度表求和为 {sum_total}")
        if claim_done != sum_total_done:
            violations.append(f"README：写了完成 {claim_done}，进度表求和为 {sum_total_done}")
        if claim_absent != sum_absent:
            violations.append(f"README：写了缺席 {claim_absent}，进度表求和为 {sum_absent}")
        readme_absent = absent_ids(note)
        if readme_absent != progress_absent:
            violations.append(
                "README：缺席任务点名 "
                f"{sorted(readme_absent) or '（空）'} ≠ 进度表 {sorted(progress_absent) or '（空）'}"
            )
    return violations


class ReadmeTaskAccountingGuardTest(unittest.TestCase):
    def test_readme_accounting_matches_progress(self) -> None:
        readme_text = README.read_text(encoding="utf-8")
        progress_text = PROGRESS.read_text(encoding="utf-8")
        violations = check_accounting(readme_text, progress_text)
        self.assertEqual([], violations, "\n".join(violations))

    def test_progress_table_is_live_and_non_trivial(self) -> None:
        progress_text = PROGRESS.read_text(encoding="utf-8")
        rows, total = parse_progress_table(progress_text)
        # 九阶段齐全且规模非平凡：总任务数 = 80，已完成 ≥ 79
        self.assertEqual(EXPECTED_STAGES, sorted(rows))
        self.assertIsNotNone(total)
        self.assertEqual(80, sum(tasks for tasks, *_ in rows.values()))
        self.assertGreaterEqual(sum(done for _t, done, *_ in rows.values()), 79)
        # README 句式必须命中（防句式被改名后守卫恒真）
        claims = parse_readme_claim(README.read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(claims), 1, "README 账目句式未命中")

    def test_pure_function_negative_self_check(self) -> None:
        progress = (
            "| 阶段 | 任务数 | 已完成 | 环境缺席 | 缺席任务 |\n"
            "|---|---|---|---|---|\n"
            "| P0 | 8 | 8 | 0 | — |\n"
            "| P1 | 11 | 11 | 0 | — |\n"
            "| P2 | 12 | 12 | 0 | — |\n"
            "| P3 | 6 | 6 | 0 | — |\n"
            "| P4 | 7 | 7 | 0 | — |\n"
            "| P5 | 9 | 9 | 0 | — |\n"
            "| P6 | 11 | 11 | 0 | — |\n"
            "| P7 | 8 | 8 | 0 | — |\n"
            "| P8 | 8 | 7 | 1 | T-P8-02（B-004） |\n"
            "| **合计** | **80** | **79** | **1** | 1 项真机（B-004） |\n"
        )
        good = "80 个 T 任务中 79 项完成，1 项因环境缺失缺席（T-P8-02 真机兼容受 B-004）"
        self.assertEqual([], check_accounting(good, progress))

        stale = "80 个 T 任务中 70 项完成，10 项因环境缺失缺席（9 项 Android 客户端任务受 B-002，T-P8-02 真机兼容受 B-004）"
        joined = "\n".join(check_accounting(stale, progress))
        self.assertIn("写了完成 70，进度表求和为 79", joined)
        self.assertIn("写了缺席 10，进度表求和为 1", joined)

        wrong_absent = "80 个 T 任务中 79 项完成，1 项因环境缺失缺席（T-P8-01 真机兼容受 B-004）"
        joined_absent = "\n".join(check_accounting(wrong_absent, progress))
        self.assertIn("缺席任务点名", joined_absent)
        self.assertIn("T-P8-01", joined_absent)

        missing_sentence = "\n".join(check_accounting("P0—P8 已收口。", progress))
        self.assertIn("未找到", missing_sentence)

        unbalanced = progress.replace("| P8 | 8 | 7 | 1 |", "| P8 | 8 | 8 | 1 |")
        joined_table = "\n".join(check_accounting(good, unbalanced))
        self.assertIn("进度表 P8：任务数 8 ≠ 已完成 8 + 环境缺席 1", joined_table)


if __name__ == "__main__":
    unittest.main()
