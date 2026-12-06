"""T-P8-08 最终交付文档机械化守卫。

计划书 7.9 第 418 行 DoD：已知问题清单、版本兼容说明、升级与备份指南、进度表最终状态；
判据为「未解决问题全部标注影响与后续版本」。本守卫同时校验：
- 已知问题表的列完整性、每条开放项的影响 / 计划版本；
- 版本兼容说明与本仓库真实版本常量一致；
- 升级与备份指南的链接可解析；
- 进度表 80 个任务计数、状态与最终状态表自洽。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
KNOWN_ISSUES = REPO_ROOT / "docs" / "known-issues.md"
COMPATIBILITY = REPO_ROOT / "docs" / "compatibility-0.1.0.md"
UPGRADE_GUIDE = REPO_ROOT / "docs" / "upgrade-and-backup-guide.md"
PROGRESS = REPO_ROOT / "docs" / "01-progress.md"

PEM_HEADER = "-----BEGIN " + "PRIVATE KEY-----"
PHONE_RE = re.compile(r"(?<![0-9])1[3-9][0-9]{9}(?![0-9])")
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}")
HANGING_PHRASES = ("待用户裁决", "待用户环境裁决", "等用户确认", "等待用户确认")
LINK_RE = re.compile(r"\]\(([^)#]+\.md)(?:#[^)]*)?\)")
OPEN_STATUS = ("未解决",)


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def resolve_relative_links(doc: Path) -> list[str]:
    broken: list[str] = []
    for target in LINK_RE.findall(read(doc)):
        if target.startswith(("http://", "https://")):
            continue
        if not (doc.parent / target).resolve().exists():
            broken.append(target)
    return broken


def table_rows(text: str, prefix: str) -> list[list[str]]:
    rows = []
    for line in text.splitlines():
        if line.startswith(prefix):
            cells = [cell.strip() for cell in line.strip().strip("|").split("|")]
            rows.append(cells)
    return rows


class KnownIssuesTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(KNOWN_ISSUES.exists(), "缺交付物 docs/known-issues.md")
        self.text = read(KNOWN_ISSUES)

    def test_issue_ids_are_unique_and_complete(self):
        ids = re.findall(r"^\| (KI-\d{3}) \| P\d \|", self.text, re.MULTILINE)
        self.assertEqual(len(ids), len(set(ids)), "KI 编号重复")
        self.assertEqual(ids, [f"KI-{i:03d}" for i in range(1, 19)], "KI 编号不连续")

    def test_every_issue_row_has_exactly_ten_cells(self):
        # 封闭守卫（D-A-224）：主表每行必须恰好 10 列。
        # 此前 KI-017 多出一个 `—` 单元格（11 列），而下面按 `len(cells) == 10` 过滤，
        # 导致该行被**静默跳过**——既不计入开放数，也不参与影响面 / 版本 / 状态校验。
        # 列数不符必须直接红，不允许"少一列就不校验"。
        all_rows = [ln for ln in self.text.splitlines() if ln.startswith("| KI-")]
        main_rows = [ln for ln in all_rows if re.match(r"^\| KI-\d{3} \| P\d \|", ln)]
        self.assertGreaterEqual(len(main_rows), 18)
        for line in main_rows:
            cells = [c.strip() for c in line.strip().strip("|").split("|")]
            self.assertEqual(
                len(cells), 10, f"{cells[0]} 列数不是 10（多出的列会让该行逃过影响面校验）：{len(cells)}"
            )


    def test_every_open_issue_has_impact_and_followup_version(self):
        rows = self.main_rows
        self.assertGreaterEqual(len(rows), 18)
        for cells in rows:
            self.assertEqual(len(cells), 10, f"{cells[0]} 列数不是 10")
            issue, status, impact, planned = cells[0], cells[9], cells[6], cells[8]
            if any(marker in status for marker in OPEN_STATUS):
                self.assertGreater(len(impact), 10, f"{issue} 缺影响面")
                self.assertRegex(
                    planned,
                    r"0\.(1|2)\.\d",
                    f"{issue} 缺计划解决版本",
                )
                self.assertIn("未解决", status, f"{issue} 状态不规范")

    @property
    def main_rows(self) -> list[list[str]]:
        """主表行：按 ID + 阶段列识别，**不再以列数过滤**（列数不符由专门用例判红）。"""
        rows = []
        for cells in table_rows(self.text, "| KI-"):
            if len(cells) >= 2 and re.fullmatch(r"KI-\d{3}", cells[0]) and re.fullmatch(r"P\d", cells[1]):
                rows.append(cells)
        return rows

    @property
    def open_count(self) -> int:
        """开放问题条数由清单表机械统计（不硬编码数字，数字与表不一致即失败）。"""
        return sum(
            1 for cells in self.main_rows if len(cells) == 10 and any(m in cells[9] for m in OPEN_STATUS)
        )

    def test_release_judgement_is_explicit(self):
        for anchor in (
            "发布判定",
            "无高严重度问题，首版不阻断",
            f"开放 {self.open_count} 条",
            "B-002 / B-004",
            "未把「未执行」写成「通过」",
        ):
            self.assertIn(anchor, self.text, f"发布判定缺锚点: {anchor}")


class CompatibilityTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(COMPATIBILITY.exists(), "缺交付物 docs/compatibility-0.1.0.md")
        self.text = read(COMPATIBILITY)

    def test_snapshot_matches_repository_versions(self):
        version_yaml = read(REPO_ROOT / "contracts" / "version.yaml")
        self.assertIn('contract_version: "0.1.0"', version_yaml)
        self.assertIn("event_contract_version: 1", version_yaml)
        self.assertIn("| 契约版本 | 0.1.0 |", self.text)
        self.assertIn("| 事件契约版本 | 1 |", self.text)
        manifest = read(
            REPO_ROOT
            / "server"
            / "persistence-sqlite"
            / "src"
            / "main"
            / "resources"
            / "migrations"
            / "MANIFEST.txt"
        )
        last = [line.split()[0] for line in manifest.splitlines() if line.strip()][-1]
        self.assertTrue(last.startswith("M"), last)
        self.assertIn(f"数据库迁移版本 | {int(last[1:4])}", self.text)
        models = read(
            REPO_ROOT
            / "server"
            / "backup"
            / "src"
            / "main"
            / "kotlin"
            / "openchat"
            / "backup"
            / "BackupModels.kt"
        )
        self.assertRegex(models, r"FORMAT_VERSION:\s*Int\s*=\s*1")
        self.assertIn("备份包格式版本 | 1", self.text)

    def test_compatibility_commitments_are_explicit(self):
        for anchor in (
            "同版本 additive",
            "破坏性变更升主版本",
            "双跑",
            "事件信封 14 字段为闭集",
            "OCH-4003",
            "旧库 + 新程序",
            "降级运行",
            "备份包 `schema_version` 高于程序",
            "跨平台恢复",
            "回滚 = 恢复升级前备份 + 换回旧 jar",
            "不提供跨服务器联邦",
        ):
            self.assertIn(anchor, self.text, f"兼容说明缺锚点: {anchor}")

    def test_links_resolve(self):
        self.assertEqual(resolve_relative_links(COMPATIBILITY), [])

    def test_post_baseline_additive_changes_are_disclosed(self):
        # 机械读取 contracts/CHANGELOG.md 中在 0.1.0 基线（CHG-027）之后追加的 [0.1.0] 变更 ID，
        # 要求 docs/compatibility-0.1.0.md 显式列明该 additive 追加清单，避免 0.1.0 版本语义失真（D-A-549）。
        changelog = read(REPO_ROOT / "contracts" / "CHANGELOG.md")
        chg_ids = sorted(
            {
                m.group(1)
                for m in re.finditer(r"\*\*变更 ID\*\*：(CHG-(\d{3}))", changelog)
                if int(m.group(2)) >= 28
            }
        )
        self.assertGreaterEqual(len(chg_ids), 3, f"期望至少 3 条基线后 additive 变更，实际：{chg_ids}")
        self.assertIn("0.1.0 基线之后追加的 additive 变更清单", self.text)
        for chg_id in chg_ids:
            self.assertIn(
                chg_id,
                self.text,
                f"docs/compatibility-0.1.0.md 遗漏基线后 additive 变更登记：{chg_id}",
            )
        self.assertIn("148", self.text)
        self.assertIn("176", self.text)


class UpgradeBackupGuideTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(UPGRADE_GUIDE.exists(), "缺交付物 docs/upgrade-and-backup-guide.md")
        self.text = read(UPGRADE_GUIDE)

    def test_guide_is_operational(self):
        for anchor in (
            "升级前检查单",
            "一致性备份",
            "不换数据目录",
            "OCH-7002",
            "日常备份",
            "OCH_BACKUP_PRE_RESTORE_COPIES",
            "回滚",
            "禁止降级运行",
            "故障速查",
            "docs/deployment.md",
            "docs/backup-restore.md",
        ):
            self.assertIn(anchor, self.text, f"升级 / 备份指南缺锚点: {anchor}")

    def test_links_resolve(self):
        self.assertEqual(resolve_relative_links(UPGRADE_GUIDE), [])


class ProgressFinalStateTest(unittest.TestCase):
    def setUp(self):
        self.text = read(PROGRESS)
        self.rows = [
            cells
            for cells in table_rows(self.text, "| T-P")
            if len(cells) >= 3 and re.fullmatch(r"P\d", cells[1])
        ]

    def test_task_table_has_eighty_unique_tasks(self):
        ids = [cells[0] for cells in self.rows]
        self.assertEqual(len(ids), 80, "任务表不是 80 项")
        self.assertEqual(len(set(ids)), 80, "任务编号重复")

    def test_status_totals_match_final_state(self):
        """任务表状态统计必须与「最终状态」汇总行逐项相等。

        2026-11-19 用户授权从零补做 8 项 Android 任务后，完成 / 缺席数量会随
        补做推进变化；因此不再硬编码快照，而是把汇总行当作唯一真相源，禁止
        两处口径漂移（仍要求 80 项且每个未开始项点名阻塞编号）。
        """
        done = sum(1 for cells in self.rows if cells[2] == "已完成")
        pending = sum(1 for cells in self.rows if cells[2] == "未开始")
        self.assertEqual(done + pending, 80, "已完成 + 未开始必须覆盖全部 80 项")
        match = re.search(r"\| \*\*合计\*\* \| \*\*80\*\* \| \*\*(\d+)\*\* \| \*\*(\d+)\*\* \|", self.text)
        self.assertIsNotNone(match, "最终状态汇总行缺失")
        self.assertEqual((done, pending), (int(match.group(1)), int(match.group(2))),
                         "任务表统计与最终状态汇总行不一致")
        for cells in self.rows:
            if cells[2] == "未开始":
                self.assertRegex(
                    " ".join(cells),
                    r"B-00[24]",
                    f"{cells[0]} 缺席未标注 B-002 / B-004",
                )

    def test_breakpoint_card_and_summary_table(self):
        # 仍有缺席任务时必须点名一个具体的下一 T 任务；全部收口后才允许写「无」。
        self.assertRegex(self.text, r"\*\*下一任务编号\*\*：\*\*T-P\d-\d{2}\*\*")
        self.assertIn("T-P8-08", self.text)
        self.assertIn("| T-P8-08 | P8 | 已完成 |", self.text)


class ReleaseDocsHygieneTest(unittest.TestCase):
    def test_no_privacy_or_hanging_placeholders(self):
        for path in (KNOWN_ISSUES, COMPATIBILITY, UPGRADE_GUIDE):
            text = read(path)
            self.assertNotIn(PEM_HEADER, text)
            self.assertIsNone(PHONE_RE.search(text), f"{path.name} 含疑似手机号")
            self.assertIsNone(EMAIL_RE.search(text), f"{path.name} 含疑似邮箱")
            for phrase in HANGING_PHRASES:
                self.assertNotIn(phrase, text, f"{path.name} 含悬置措辞")

    def test_indexes_link_to_release_docs(self):
        readme = read(REPO_ROOT / "README.md")
        for name in ("known-issues.md", "compatibility-0.1.0.md", "upgrade-and-backup-guide.md"):
            self.assertIn(name, readme, f"README 未收录 {name}")


if __name__ == "__main__":
    unittest.main()
