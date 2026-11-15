"""安全测试集可追溯性守卫（T-P5-09 / 计划书 7.6、9.1 / 规格 14 节 SEC-001—023）。

判据（机械化，不涉人工判断）：
1. `docs/security/sec-coverage.md` 覆盖 SEC-001—SEC-023 全部 23 条，一条不缺、无重复；
2. 每条 SEC 只能落在两种形态之一：**有效断言**（给出测试类 + 用例名，且两者在仓库中
   真实存在）或**外部依赖缺席**（给出缺席原因并点名下游 T 编号）；
3. 缺席行不得写成「通过」，也不得留「待补 / TODO / 待定」这类悬置状态；
4. 断言行引用的 Kotlin 测试类文件必须存在，且用例名必须在该文件中逐字出现
   （防止「凑字面通过」：写了名字却没有测试）；
5. 缺席行点名的下游 T 编号必须形如 `T-P<数字>-<数字>`，且不得指向本任务自身。

本守卫只校验可追溯性，不代替行为断言——行为断言在 Kotlin 测试集里跑。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
COVERAGE = REPO_ROOT / "docs" / "security" / "sec-coverage.md"

SPEC_SEC_IDS = [f"SEC-{index:03d}" for index in range(1, 24)]

# 形态列取值（第三节「缺席项汇总」表复用同一套词，故只在主表里取形态列）
FORM_ASSERTION = "断言"
FORM_PARTIAL = "部分断言 + 缺席"
FORM_ABSENT = "缺席（文档交付）"
FORM_ABSENT_TASK = "缺席（下游任务）"
VALID_FORMS = {FORM_ASSERTION, FORM_PARTIAL, FORM_ABSENT, FORM_ABSENT_TASK}

SUSPENDED_MARKERS = ("待补", "待定", "TODO", "TBD", "待用户裁决", "等用户确认")

TASK_ID = re.compile(r"T-P\d-\d{2}")


def _read() -> str:
    assert COVERAGE.exists(), f"缺交付物 {COVERAGE.relative_to(REPO_ROOT).as_posix()}"
    return COVERAGE.read_text(encoding="utf-8")


def _main_table_rows(text: str) -> list[list[str]]:
    """解析第一节逐条映射表的数据行（跳过表头与分隔行）。"""
    rows: list[list[str]] = []
    in_main = False
    for line in text.splitlines():
        if line.startswith("## 一、逐条映射"):
            in_main = True
            continue
        if in_main and line.startswith("## "):
            break
        if not in_main or not line.startswith("|"):
            continue
        cells = [cell.strip() for cell in line.strip().strip("|").split("|")]
        if len(cells) < 5:
            continue
        if cells[0] in ("SEC", "") or set(cells[0]) <= {"-", " "}:
            continue
        if not cells[0].startswith("SEC-"):
            continue
        rows.append(cells)
    return rows


def _kotlin_test_sources() -> dict[str, Path]:
    """仓库内全部 Kotlin 测试源文件，按类名索引（不含路径，便于跨模块取件）。"""
    index: dict[str, Path] = {}
    for path in REPO_ROOT.glob("server/**/src/test/**/*.kt"):
        index.setdefault(path.stem, path)
    return index


class SecCoverageTest(unittest.TestCase):
    def setUp(self):
        self.text = _read()
        self.rows = _main_table_rows(self.text)
        self.by_id = {row[0]: row for row in self.rows}
        self.sources = _kotlin_test_sources()

    # ---- 判据 1：23 条一条不缺、无重复 ----

    def test_all_sec_items_are_mapped_exactly_once(self):
        self.assertEqual(
            sorted(self.by_id), SPEC_SEC_IDS,
            "SEC-001—023 未逐条覆盖或有重复行",
        )
        self.assertEqual(len(self.rows), len(SPEC_SEC_IDS), "逐条映射表出现重复 SEC 行")

    # ---- 判据 2 / 3：形态合法、无悬置、缺席必须在册 ----

    def test_every_row_declares_a_valid_form_without_suspension(self):
        for row in self.rows:
            sec_id, form = row[0], row[2]
            with self.subTest(sec=sec_id):
                self.assertIn(form, VALID_FORMS, f"{sec_id} 形态列非法: {form}")
                for marker in SUSPENDED_MARKERS:
                    self.assertNotIn(marker, "|".join(row), f"{sec_id} 含悬置状态标记: {marker}")

    def test_absent_rows_are_not_reported_as_passing_and_name_a_downstream_task(self):
        absent_rows = [row for row in self.rows if row[2] in (FORM_ABSENT, FORM_ABSENT_TASK)]
        # 规格 14 节的法务 / 发布文档类外部依赖在 T-P8-05 / T-P8-06 交付前必须仍以「缺席」登记：
        # 精确点名比计数更强（防止悄悄把缺席改写成通过，也防止空缺席表）。
        # SEC-020 自 T-P6-07 起转为有效断言（注销流程已交付），故不再出现在本集合内。
        required_absent = {"SEC-011", "SEC-013"}
        self.assertTrue(
            required_absent <= {row[0] for row in absent_rows},
            "外部依赖行（法务 / 发布文档）被改写成通过或漏登记",
        )
        for row in absent_rows:
            sec_id = row[0]
            with self.subTest(sec=sec_id):
                self.assertNotIn("通过", "|".join(row), f"{sec_id} 是缺席项却写成通过")
                task_ids = TASK_ID.findall("|".join(row))
                self.assertTrue(task_ids, f"{sec_id} 是缺席项但未点名下游 T 编号")
                self.assertNotIn("T-P5-09", task_ids, f"{sec_id} 缺席却点名本任务自身")

    # ---- 判据 4：断言行引用的测试类与用例名必须真实存在 ----

    def test_assertion_rows_reference_existing_test_classes_and_case_names(self):
        checked = 0
        for row in self.rows:
            sec_id, form = row[0], row[2]
            if form not in (FORM_ASSERTION, FORM_PARTIAL):
                continue
            classes = re.findall(r"`(openchat\.[A-Za-z0-9_.]+)`", row[3])
            case_names = re.findall(r"`([^`]+)`", row[4])
            with self.subTest(sec=sec_id):
                self.assertTrue(classes, f"{sec_id} 断言行未给出测试类")
                self.assertTrue(case_names, f"{sec_id} 断言行未给出用例名")
                for fqcn in classes:
                    simple = fqcn.rsplit(".", 1)[-1]
                    source = self.sources.get(simple)
                    self.assertIsNotNone(source, f"{sec_id} 引用的测试类不存在: {fqcn}")
                    body = source.read_text(encoding="utf-8")
                    self.assertIn(f"class {simple}", body, f"{simple} 文件内无该类声明")
                for case in case_names:
                    # 用例名必须能在被引用的测试类文件里逐字找到（Kotlin 反引号用例名）
                    hit = any(
                        case in self.sources[c.rsplit(".", 1)[-1]].read_text(encoding="utf-8")
                        for c in classes
                        if c.rsplit(".", 1)[-1] in self.sources
                    )
                    self.assertTrue(hit, f"{sec_id} 引用的用例名在测试类中不存在: {case}")
                    checked += 1
        self.assertGreater(checked, 0, "没有任何断言行被校验")

    # ---- 判据 5：缺席汇总表与主表口径一致 ----

    def test_absence_summary_matches_main_table(self):
        absent_ids = {row[0] for row in self.rows if row[2] in (FORM_ABSENT, FORM_ABSENT_TASK)}
        partial_ids = {row[0] for row in self.rows if row[2] == FORM_PARTIAL}
        summary_section = self.text.split("## 二、缺席项汇总", 1)
        self.assertEqual(len(summary_section), 2, "缺「缺席项汇总」小节")
        body = summary_section[1].split("## 三、", 1)[0]
        summary_ids = set(re.findall(r"\| (SEC-\d{3}) \|", body))
        # 汇总表覆盖「纯缺席」与「部分缺席」两类：主表登记的缺席面必须在汇总表里逐条落地
        self.assertEqual(
            summary_ids, absent_ids | partial_ids,
            "缺席汇总表与逐条映射表口径不一致（不得只在主表里写缺席）",
        )
        for sec_id in summary_ids:
            row_body = [line for line in body.splitlines() if line.startswith(f"| {sec_id} |")]
            self.assertTrue(row_body, f"缺席汇总表缺 {sec_id} 行")
            self.assertTrue(
                TASK_ID.search(row_body[0]), f"缺席汇总表 {sec_id} 行未点名下游 T 编号",
            )


if __name__ == "__main__":
    unittest.main()
