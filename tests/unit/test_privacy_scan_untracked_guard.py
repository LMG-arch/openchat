"""CK-13 树扫描必须覆盖未跟踪的非忽略文件（D-A-313）。

缺口实测：`privacy.iter_scannable_files()` 只跑 `git ls-files -z`（仅已跟踪），
工作树里新落盘的 `.env` / 含手机号的样本在 `git add` 之前完全游离于树扫描之外，
`dev scan` / `dev check` 一律判绿；只有等到提交前的 staged 闸才兜住。
`.gitignore` 命中的构建产物不得被拉进来（`--exclude-standard`），否则误报面失控。

判据：
  1. 未跟踪的非忽略文件里的命中必须被 `scan_tree` 暴露，`run_scan` 退出码 4；
  2. `.gitignore` 命中的未跟踪文件不进入扫描面（防误报爆炸）；
  3. 已跟踪文件的命中照旧暴露（防回归）；
  4. 未跟踪二进制（含 NUL）仍排除，不假装覆盖字节级扫描；
  5. 干净的未跟踪文件不产生假阳性，`run_scan` 退出码 0；
  6. staged 闸只读 index：脏的未跟踪文件不得让干净的 staged 提交变红（防越界）；
  7. 真实仓树扫描零命中，且扫描面 == tracked ∪ untracked-non-ignored 文本文件。
"""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy  # noqa: E402


def _sample_hit() -> str:
    """运行时拼装，避免本文件自身被 CK-13 命中（D-A-295 同型自伤）。"""
    return "1" + "39" + "0000" + "0000"


def _env() -> dict[str, str]:
    env = dict(os.environ)
    parts = [str(REPO_ROOT / "tools" / "openchatctl"), "D:/work/toolchain/pylib"]
    if env.get("PYTHONPATH"):
        parts.append(env["PYTHONPATH"])
    env["PYTHONPATH"] = os.pathsep.join(parts)
    env["OPENCHATCTL_PYTHON"] = sys.executable
    return env


def _git(repo: Path, *args: str) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["git", *args], cwd=repo, env=_env(),
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )


class _RepoCase(unittest.TestCase):
    def setUp(self):
        self.repo = Path(tempfile.mkdtemp(prefix="och-da313-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        self.use_real_contracts()

    def write(self, rel: str, data: str | bytes) -> Path:
        path = self.repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(data, bytes):
            path.write_bytes(data)
        else:
            path.write_text(data, encoding="utf-8")
        return path

    def use_real_contracts(self) -> None:
        (self.repo / "contracts").mkdir(exist_ok=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")
        _git(self.repo, "add", "contracts/privacy.yaml")
        _git(self.repo, "commit", "-q", "-m", "fixture")

    def rels(self) -> set[str]:
        return {p.relative_to(self.repo).as_posix()
                for p in privacy.iter_scannable_files(self.repo)}


class UntrackedScanTest(_RepoCase):
    def test_untracked_hit_is_exposed(self):
        """缺口本体：未 `git add` 的文件里的命中必须进树扫描。"""
        self.write("samples/untracked-note.txt", f"联系 {_sample_hit()}\n")
        hits = privacy.scan_tree(self.repo)
        found = {(f, r) for f, r, _n, _s in hits}
        self.assertIn(("samples/untracked-note.txt", "手机号"), found)
        self.assertEqual(privacy.run_scan([], root=self.repo), privacy.EXIT_CHECK_FAILED)

    def test_ignored_file_is_not_scanned(self):
        """`.gitignore` 命中的构建产物不进扫描面，避免误报爆炸。"""
        self.write(".gitignore", "*.log\nbuild/\n")
        _git(self.repo, "add", ".gitignore")
        _git(self.repo, "commit", "-q", "-m", "ignore")
        self.write("debug.log", f"联系 {_sample_hit()}\n")
        self.write("build/out.txt", f"联系 {_sample_hit()}\n")
        self.assertEqual(privacy.scan_tree(self.repo), [])
        self.assertNotIn("debug.log", self.rels())
        self.assertNotIn("build/out.txt", self.rels())

    def test_tracked_hit_still_exposed(self):
        """已跟踪文件的命中不得因扫描面扩展而丢失。"""
        self.write("docs/media/contact.txt", f"联系 {_sample_hit()}\n")
        _git(self.repo, "add", "docs/media/contact.txt")
        _git(self.repo, "commit", "-q", "-m", "tracked")
        found = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertIn(("docs/media/contact.txt", "手机号"), found)

    def test_untracked_binary_excluded(self):
        """含 NUL 的未跟踪文件仍按二进制排除（与已跟踪口径一致）。"""
        self.write("assets/blob.bin",
                   b"\x00\x01" * 32 + _sample_hit().encode() + b"\x00\x01" * 32)
        self.assertNotIn("assets/blob.bin", self.rels())
        self.assertEqual(privacy.scan_tree(self.repo), [])

    def test_clean_untracked_no_false_positive(self):
        """干净的未跟踪文件不得制造假阳性。"""
        self.write("notes/todo.txt", "TODO: 完成文档校对\n")
        self.assertEqual(privacy.scan_tree(self.repo), [])
        self.assertEqual(privacy.run_scan([], root=self.repo), 0)

    def test_staged_gate_stays_index_only(self):
        """staged 闸只读 index：脏的未跟踪文件不能让干净的暂存提交变红。"""
        self.write("clean.txt", "ok\n")
        _git(self.repo, "add", "clean.txt")
        self.write("dirty-untracked.txt", f"联系 {_sample_hit()}\n")
        self.assertEqual(privacy.run_scan(["--staged"], root=self.repo), 0)

    def test_real_repo_zero_hits_and_full_surface(self):
        """真实仓：树扫描零命中；扫描面覆盖 tracked ∪ untracked-non-ignored 文本。"""
        self.assertEqual(privacy.scan_tree(REPO_ROOT), [])
        listing = subprocess.run(
            ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
            cwd=REPO_ROOT, check=True, capture_output=True,
        ).stdout.decode("utf-8", "replace").split("\0")
        expected = {rel for rel in listing if rel and
                    privacy.read_scannable_text(REPO_ROOT / rel) is not None}
        self.assertEqual(self.rels_for(REPO_ROOT), expected)

    def rels_for(self, root: Path) -> set[str]:
        return {p.relative_to(root).as_posix()
                for p in privacy.iter_scannable_files(root)}


if __name__ == "__main__":
    unittest.main()
