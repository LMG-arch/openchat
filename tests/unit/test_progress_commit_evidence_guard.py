"""进度台账「已完成任务」的提交哈希证据闸（D-A-387，只读判据）。

`docs/01-progress.md` 的 T 任务台账是 `dev trace` 的起点：每行「提交」列必须给出
至少一个可解析到本仓提交对象的哈希，且该提交必须是当前 HEAD 的祖先。修复前
80 行里有 29 行只写「见提交（分支 feature/...）」——分支名既不是提交对象，也可能
被删除或改名，任务完成证据无法回溯：

- `git cat-file -e <hash>^{commit}` 只证明对象存在；改名 / 删除分支不影响它；
- `git merge-base --is-ancestor <hash> HEAD` 证明该提交确实在当前开发线上，
  而不是游离在别的分支或仅存于对象库。

本判据只读 `docs/01-progress.md` 与 `git` 元数据，零路由 / 字段 / 错误码 /
事件 / 迁移 / 契约改动。
"""

from __future__ import annotations

import re
import subprocess
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
PROGRESS = REPO_ROOT / "docs" / "01-progress.md"

ROW_RE = re.compile(r"^\|\s*(T-P\d-\d\d)\s*\|(.*)\|\s*$")
HASH_RE = re.compile(r"(?<![0-9a-f])[0-9a-f]{7,40}(?![0-9a-f])")
BARE_ENTRY_RE = re.compile(r"见提交")


def ledger_rows(text: str) -> list[tuple[str, list[str]]]:
    """返回 (T 编号, 各列) 列表；只认台账行，忽略阶段汇总与缺席说明行。"""
    rows: list[tuple[str, list[str]]] = []
    for line in text.splitlines():
        m = ROW_RE.match(line)
        if not m:
            continue
        rows.append((m.group(1), [cell.strip() for cell in m.group(2).split("|")]))
    return rows


def commit_cell(cells: list[str]) -> str:
    """台账列序：阶段 / 状态 / 提交 / 判据 / 证据 / 备注；越界返回空串。"""
    return cells[2] if len(cells) > 2 else ""


def hash_tokens(cell: str) -> list[str]:
    return HASH_RE.findall(cell)


def is_bare_entry(cell: str) -> bool:
    """「见提交（分支 …）」这类没有任何提交对象的写法。"""
    return bool(BARE_ENTRY_RE.search(cell)) and not hash_tokens(cell)


def commit_exists(root: Path, h: str) -> bool:
    r = subprocess.run(
        ["git", "cat-file", "-e", f"{h}^{{commit}}"],
        cwd=root,
        capture_output=True,
    )
    return r.returncode == 0


def commit_is_ancestor(root: Path, h: str) -> bool:
    r = subprocess.run(
        ["git", "merge-base", "--is-ancestor", h, "HEAD"],
        cwd=root,
        capture_output=True,
    )
    return r.returncode == 0


class ProgressCommitEvidenceTest(unittest.TestCase):
    def _rows(self) -> list[tuple[str, list[str]]]:
        return ledger_rows(PROGRESS.read_text(encoding="utf-8"))

    def test_every_completed_row_has_resolvable_commit(self) -> None:
        rows = self._rows()
        self.assertEqual(len(rows), 80, "T 任务台账必须是 80 行")
        problems: list[str] = []
        for tid, cells in rows:
            status = cells[1] if len(cells) > 1 else ""
            cell = commit_cell(cells)
            if status == "已完成":
                if is_bare_entry(cell):
                    problems.append(f"{tid}: 仅有『见提交』无提交对象")
                    continue
                hashes = hash_tokens(cell)
                if not hashes:
                    problems.append(f"{tid}: 已完成但提交列为空或无哈希")
                    continue
                for h in hashes:
                    if not commit_exists(REPO_ROOT, h):
                        problems.append(f"{tid}: 哈希 {h} 不是本仓提交对象")
            elif status == "未开始":
                if hash_tokens(cell):
                    problems.append(f"{tid}: 未开始却登记了提交哈希 {cell}")
        self.assertEqual(problems, [], "台账提交证据缺口：" + "；".join(problems))

    def test_hashes_are_ancestors_of_head(self) -> None:
        problems: list[str] = []
        for tid, cells in self._rows():
            if (cells[1] if len(cells) > 1 else "") != "已完成":
                continue
            for h in hash_tokens(commit_cell(cells)):
                if not commit_is_ancestor(REPO_ROOT, h):
                    problems.append(f"{tid}: {h} 不在当前 HEAD 历史")
        self.assertEqual(problems, [], "台账提交不在开发线：" + "；".join(problems))

    def test_live_scale_and_uniqueness(self) -> None:
        rows = self._rows()
        completed = [r for r in rows if len(r[1]) > 1 and r[1][1] == "已完成"]
        all_hashes = [
            h for _, cells in rows for h in hash_tokens(commit_cell(cells))
        ]
        self.assertGreaterEqual(len(completed), 79)
        self.assertEqual(len(all_hashes), len(set(all_hashes)), "同一哈希不应重复登记")
        self.assertGreaterEqual(len(all_hashes), 150)
        self.assertEqual(
            [tid for tid, cells in rows if len(cells) > 1 and cells[1] == "未开始"],
            ["T-P8-02"],
        )

    def test_pure_function_negative_self_check(self) -> None:
        sample = (
            "| T-P0-01 | P0 | 已完成 | 见提交（分支 feature/x） | 判据 | 证据 | — |\n"
            "| T-P0-02 | P0 | 已完成 | `abc1234`（合并 `def5678`） | 判据 | 证据 | — |\n"
            "| T-P0-03 | P0 | 未开始 | — | 判据 | 证据 | B-004 |\n"
        )
        rows = ledger_rows(sample)
        self.assertEqual([r[0] for r in rows], ["T-P0-01", "T-P0-02", "T-P0-03"])
        self.assertTrue(is_bare_entry(commit_cell(rows[0][1])))
        self.assertFalse(is_bare_entry(commit_cell(rows[1][1])))
        self.assertEqual(hash_tokens(commit_cell(rows[1][1])), ["abc1234", "def5678"])
        self.assertEqual(hash_tokens(commit_cell(rows[2][1])), [])
        # 非台账行（阶段汇总、缺席说明）不得被误认为 T 行
        self.assertEqual(ledger_rows("| T-P1-03 缺席说明 | 说明 |"), [])
        self.assertEqual(ledger_rows("| 进入条件：x | 通过 |"), [])


if __name__ == "__main__":
    unittest.main()
