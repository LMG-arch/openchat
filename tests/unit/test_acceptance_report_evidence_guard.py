"""`docs/acceptance-report.md` 的测试证据引用与汇总计数必须可复核（D-A-388）。

验收报告是交付证据的对外入口：每条 AC 的「证据（可复跑）」列以反引号写出测试类名，
汇总表给出通过 / 部分通过 / 缺席三类计数。D-A-341 回填 Android 补做证据后，
报告内容与真实测试代码之间没有机械校验：

- 测试类可被改名 / 删除，报告仍原样引用，读者按名复跑必然找不到类（与 D-A-387
  台账哈希证据同族：文字存在但对象不可解析）。
- 汇总表数字可与 AC 行实际计数漂移；AC 编号可重复或结果值写成未登记词。
- 反引号里的 Gradle 任务名（`:client:android:testDebugUnitTest`）不是测试类，
  不能被误判为证据引用。

判据口径（宁窄不宽）：

1. 报告中每个 `` `CamelCase...Test` `` 反引号引用必须命中仓库内真实的
   `class <Name>` / `object <Name>` 声明；缺一个即判红并点名。
2. AC 行必须编号唯一、结果 ∈ {通过, 部分通过, 缺席}；汇总表三类计数与 AC 行
   实际计数完全相等，且三类之和等于 AC 行数。
3. 活体规模断言：证据引用 ≥ 60、AC 行 = 41、实际测试类集合 ≥ 300，防止判据空跑。
4. 纯函数负向自证：幽灵类名判红、Gradle 任务名不纳入引用、汇总数字漂移判红。

零 AC 条文 / 判据宽严 / 契约 / 实现改动，仅补证据可复核性守卫。
"""

from __future__ import annotations

import re
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
REPORT = REPO_ROOT / "docs" / "acceptance-report.md"

# 只认首字母大写的驼峰类名，排除 `:client:android:testDebugUnitTest` 这类任务名。
EVIDENCE_REF = re.compile(r"`([A-Z][A-Za-z0-9]*Test)`")
CLASS_DECL = re.compile(r"\b(?:class|object)\s+([A-Za-z0-9_]+Test)\b")
AC_ROW = re.compile(r"^\|\s*(AC-[0-9A-Za-z]+)\s*\|")
SUMMARY_ROW = re.compile(r"^\|\s*(通过|部分通过|缺席)\s*\|\s*(\d+)\s*\|")
ALLOWED_RESULTS = {"通过", "部分通过", "缺席"}


def evidence_refs(text: str) -> list[str]:
    """按出现顺序返回报告中的测试类引用（去重保序）。"""
    seen: list[str] = []
    for name in EVIDENCE_REF.findall(text):
        if name not in seen:
            seen.append(name)
    return seen


def missing_refs(refs: list[str], declared: set[str]) -> list[str]:
    return [name for name in refs if name not in declared]


def ac_rows(text: str) -> list[tuple[str, str]]:
    """返回 (AC 编号, 结果) 列表；只认表格首格为 AC- 的行。"""
    rows: list[tuple[str, str]] = []
    for line in text.splitlines():
        if not AC_ROW.match(line):
            continue
        cells = [cell.strip() for cell in line.strip().strip("|").split("|")]
        if len(cells) >= 3:
            rows.append((cells[0], cells[2]))
    return rows


def summary_counts(text: str) -> dict[str, int]:
    counts: dict[str, int] = {}
    for line in text.splitlines():
        match = SUMMARY_ROW.match(line)
        if match:
            counts[match.group(1)] = int(match.group(2))
    return counts


def declared_test_classes() -> set[str]:
    listed = subprocess.run(
        ["git", "ls-files", "--", "*.kt", "*.java", "*.py"],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=True,
    ).stdout.splitlines()
    declared: set[str] = set()
    for rel in listed:
        path = REPO_ROOT / rel
        try:
            text = path.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        declared.update(CLASS_DECL.findall(text))
    return declared


class AcceptanceReportEvidenceTest(unittest.TestCase):
    def test_every_evidence_ref_resolves(self) -> None:
        refs = evidence_refs(REPORT.read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(refs), 60, "证据引用数量异常，防止判据空跑")
        missing = missing_refs(refs, declared_test_classes())
        self.assertEqual(missing, [], f"报告引用了不存在的测试类：{missing}")

    def test_summary_matches_ac_rows(self) -> None:
        text = REPORT.read_text(encoding="utf-8")
        rows = ac_rows(text)
        self.assertEqual(len(rows), 41, "AC 行数应为 41")
        ids = [ac for ac, _ in rows]
        self.assertEqual(len(ids), len(set(ids)), f"AC 编号重复：{[x for x in ids if ids.count(x) > 1]}")
        bad = [(ac, result) for ac, result in rows if result not in ALLOWED_RESULTS]
        self.assertEqual(bad, [], f"未登记的结果值：{bad}")
        actual = {key: sum(1 for _, result in rows if result == key) for key in ALLOWED_RESULTS}
        summary = summary_counts(text)
        self.assertEqual(set(summary), ALLOWED_RESULTS, "汇总表必须同时列出三类结果")
        self.assertEqual(summary, actual, "汇总表计数与 AC 行实际计数不一致")
        self.assertEqual(sum(summary.values()), len(rows), "三类汇总之和必须等于 AC 行数")

    def test_live_scale(self) -> None:
        declared = declared_test_classes()
        self.assertGreaterEqual(len(declared), 300, "测试类索引过小，防止扫描面失效")

    def test_pure_function_negative_self_check(self) -> None:
        sample = (
            "| AC-01 | 要点 | 通过 | `RealTest`、`GhostTest`、`:client:android:testDebugUnitTest` | — |\n"
            "| AC-02 | 要点 | 部分通过 | `RealTest` | 缺口 |\n"
            "| 通过 | 1 |\n| 部分通过 | 1 |\n| 缺席 | 0 |\n"
        )
        self.assertEqual(evidence_refs(sample), ["RealTest", "GhostTest"])
        self.assertEqual(missing_refs(evidence_refs(sample), {"RealTest"}), ["GhostTest"])
        self.assertEqual(ac_rows(sample), [("AC-01", "通过"), ("AC-02", "部分通过")])
        self.assertEqual(summary_counts(sample), {"通过": 1, "部分通过": 1, "缺席": 0})
        drift = sample.replace("| 部分通过 | 1 |", "| 部分通过 | 2 |")
        self.assertNotEqual(summary_counts(drift), {"通过": 1, "部分通过": 1, "缺席": 0})


if __name__ == "__main__":
    unittest.main()
