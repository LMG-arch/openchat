"""T-P8-03 全量验收报告的机械化守卫。

判据来源：冻结规划书 v1.0.2 第 9.2 节「AC-01—AC-40 映射」（41 项编号，含 AC-01A）。
本守卫只校验报告的自洽性与可追溯性，不替代任何 AC 的行为断言：

1. 41 个编号不缺、不重、顺序与计划书一致；
2. 每行结果取值合法（通过 / 部分通过 / 缺席），证据列非空；
3. 每行至少有一个反引号证据能在仓库中解析为真实存在的测试类或文件；
4. 缺席项必须点名 B-002 / B-004 与下游任务编号；部分通过项必须点名缺席原因；
5. 汇总数量与逐行结果一致；
6. 禁止悬置措辞（待用户裁决 / 等用户确认 / 待定）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
REPORT = ROOT / "docs" / "acceptance-report.md"

EXPECTED_ACS = (
    ["AC-01", "AC-01A"]
    + ["AC-%02d" % n for n in range(2, 41)]
)

ALLOWED_RESULTS = ("通过", "部分通过", "缺席")
FORBIDDEN_WORDING = ("待用户裁决", "等用户确认", "待定")

ROW_RE = re.compile(r"^\|\s*(AC-[0-9A-Z]+)\s*\|")
BACKTICK_RE = re.compile(r"`([^`]+)`")
TASK_RE = re.compile(r"T-P\d+-\d+")


def _report_text() -> str:
    return REPORT.read_text(encoding="utf-8")


def _ac_rows() -> list[tuple[str, list[str]]]:
    rows: list[tuple[str, list[str]]] = []
    for line in _report_text().splitlines():
        if not ROW_RE.match(line):
            continue
        cells = [cell.strip() for cell in line.strip().strip("|").split("|")]
        rows.append((cells[0], cells))
    return rows


def _test_class_names() -> set[str]:
    names: set[str] = set()
    for path in ROOT.rglob("*.kt"):
        posix = path.as_posix()
        if "/src/test/" not in posix or "/build/" in posix:
            continue
        text = path.read_text(encoding="utf-8", errors="ignore")
        names.update(re.findall(r"\bclass\s+([A-Za-z_][A-Za-z0-9_]*)", text))
    return names


def _repo_files() -> set[str]:
    files: set[str] = set()
    for path in ROOT.rglob("*"):
        if not path.is_file():
            continue
        posix = path.as_posix()
        if "/.git/" in posix or "/build/" in posix or "/node_modules/" in posix:
            continue
        files.add(path.name)
        files.add(path.relative_to(ROOT).as_posix())
    return files


class AcceptanceReportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.rows = _ac_rows()
        cls.class_names = _test_class_names()
        cls.repo_files = _repo_files()

    def test_exactly_the_forty_one_acs_in_plan_order(self) -> None:
        ids = [ac for ac, _ in self.rows]
        self.assertEqual(EXPECTED_ACS, ids, "AC 编号必须与计划书 9.2 的 41 项逐一对应且按序")

    def test_results_are_legal_and_evidence_is_non_empty(self) -> None:
        for ac, cells in self.rows:
            self.assertGreaterEqual(len(cells), 5, f"{ac} 行结构不完整")
            result = cells[2].split()[0]
            self.assertIn(result, ALLOWED_RESULTS, f"{ac} 结果取值非法：{cells[2]}")
            self.assertTrue(cells[3], f"{ac} 证据列不得为空")

    def test_every_row_has_a_resolvable_evidence_reference(self) -> None:
        for ac, cells in self.rows:
            if cells[2].split()[0] == "缺席":
                # 缺席项按定义没有可执行证据；其证据列必须明说「无」，不得伪造引用。
                self.assertTrue(cells[3].startswith("无"), f"{ac} 缺席项的证据列必须以「无」开头")
                continue
            tokens = BACKTICK_RE.findall(cells[3])
            resolved = [
                token
                for token in tokens
                if token in self.class_names
                or token in self.repo_files
                or Path(token).name in self.repo_files
            ]
            self.assertTrue(
                resolved,
                f"{ac} 的证据列没有任何可解析的测试类或文件引用：{tokens}",
            )

    def test_absent_rows_name_cause_and_downstream_task(self) -> None:
        for ac, cells in self.rows:
            result = cells[2].split()[0]
            if result != "缺席":
                continue
            note = cells[4]
            self.assertRegex(note, r"B-00[0-9]", f"{ac} 缺席必须点名阻塞编号")
            self.assertRegex(note, TASK_RE, f"{ac} 缺席必须点名下游任务编号")

    def test_partial_rows_name_the_missing_cause(self) -> None:
        for ac, cells in self.rows:
            result = cells[2].split()[0]
            if result != "部分通过":
                continue
            note = cells[4]
            self.assertRegex(note, r"B-00[0-9]", f"{ac} 部分通过必须点名缺席原因（B-00x）")

    def test_summary_counts_match_rows(self) -> None:
        results = [cells[2].split()[0] for _, cells in self.rows]
        actual = {name: results.count(name) for name in ALLOWED_RESULTS}
        self.assertEqual(41, len(results))
        # 汇总表形如「| 通过 | 27 |」
        for name, count in actual.items():
            pattern = re.compile(r"^\|\s*" + re.escape(name) + r"\s*\|\s*(\d+)\s*\|", re.MULTILINE)
            match = pattern.search(_report_text())
            self.assertIsNotNone(match, f"汇总表缺少「{name}」行")
            self.assertEqual(count, int(match.group(1)), f"汇总「{name}」数量与逐行结果不一致")
        total = re.search(r"^\|\s*合计\s*\|\s*(\d+)\s*\|", _report_text(), re.MULTILINE)
        self.assertIsNotNone(total, "汇总表缺少「合计」行")
        self.assertEqual(41, int(total.group(1)))

    def test_no_dangling_decision_wording(self) -> None:
        for phrase in FORBIDDEN_WORDING:
            self.assertNotIn(phrase, _report_text(), f"验收报告不得出现悬置措辞：{phrase}")


if __name__ == "__main__":
    unittest.main()
