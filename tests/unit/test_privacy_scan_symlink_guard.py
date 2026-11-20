"""CK-13 扫描面必须排除符号链接条目（D-A-342）。

缺口实测：`iter_scannable_files()` 以 `git ls-files --cached --others --exclude-standard`
列路径，再用 `Path.is_file()` 判定；`is_file()` **跟随符号链接**，于是工作树里一个指向
仓库外普通文件的链接会被当成仓库内容读取：CK-13 越界读取外部文件（超大文件可拖垮门禁），
并把外部内容命中记在仓库路径上（可用该路径的豁免压制，或产生与提交内容无关的假阳性）。
提交进 git 的是链接对象本身，外部目标内容不会进入仓库，因此扫描面按「可提交内容」
口径排除链接条目；合法符号链接本身不阻断开发。

判据：
  1. 指向仓库外的链接（目标含命中）不进入扫描面，`scan_tree` 零命中，`run_scan` 退出码 0；
  2. 同样内容的真实文件必须被抓住（证明规则是活体，排除「全都不扫」的假绿）；
  3. 指向目录的链接与仓库内链接同样不进入扫描面；
  4. 静态自证：`iter_scannable_files()` 在 `is_file()` 之前判 `is_symlink()` 并跳过。
"""

from __future__ import annotations

import inspect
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da342-"))
        self.outside = Path(tempfile.mkdtemp(prefix="och-da342-outside-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.addCleanup(lambda: shutil.rmtree(self.outside, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        (self.repo / "contracts").mkdir(exist_ok=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")
        _git(self.repo, "add", "contracts/privacy.yaml")
        _git(self.repo, "commit", "-q", "-m", "fixture")

    def write(self, rel: str, data: str) -> Path:
        path = self.repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(data, encoding="utf-8")
        return path

    def link(self, target: Path, rel: str, *, directory: bool = False) -> Path:
        path = self.repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        try:
            os.symlink(target, path, target_is_directory=directory)
        except (OSError, NotImplementedError) as exc:  # pragma: no cover
            self.skipTest(f"symlink unavailable: {exc}")
        return path

    def rels(self) -> set[str]:
        return {p.relative_to(self.repo).as_posix()
                for p in privacy.iter_scannable_files(self.repo)}


class SymlinkScanBoundaryTest(_RepoCase):
    def test_external_file_link_is_not_scanned(self):
        """缺口本体：仓库外目标含命中，链接不得被跟随读取，且不得误报。"""
        external = self.outside / "contact.txt"
        external.write_text(f"联系 {_sample_hit()}\n", encoding="utf-8")
        self.link(external, "samples/external-note.txt")

        self.assertNotIn("samples/external-note.txt", self.rels())
        self.assertEqual(privacy.scan_tree(self.repo), [])
        self.assertEqual(privacy.run_scan([], root=self.repo), 0)

    def test_same_content_real_file_is_caught(self):
        """活体证明：同样内容的真实文件必须被抓，排除「全都不扫」的假绿。"""
        self.write("samples/real-note.txt", f"联系 {_sample_hit()}\n")
        found = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertIn(("samples/real-note.txt", "手机号"), found)
        self.assertEqual(privacy.run_scan([], root=self.repo), privacy.EXIT_CHECK_FAILED)

    def test_directory_and_in_repo_links_excluded(self):
        """目录链接与仓库内链接同样不进入扫描面（链接目标是链接条目的属性）。"""
        self.write("docs/inside.txt", f"联系 {_sample_hit()}\n")
        self.link(self.repo / "docs", "docs-link", directory=True)
        self.link(self.repo / "docs" / "inside.txt", "inside-link.txt")

        rels = self.rels()
        self.assertNotIn("docs-link", rels)
        self.assertNotIn("inside-link.txt", rels)
        # 真实文件仍被扫描，命中照旧暴露。
        found = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertIn(("docs/inside.txt", "手机号"), found)
        # 仓库外目标未进入命中归因。
        self.assertTrue(all(f != "inside-link.txt" for f, _r, _n, _s in
                            privacy.scan_tree(self.repo)))

    def test_symlink_guard_precedes_is_file(self):
        """静态自证：`is_symlink()` 必须在 `is_file()` 之前判并跳过。"""
        source = inspect.getsource(privacy.iter_scannable_files)
        symlink_at = source.find("path.is_symlink()")
        is_file_at = source.find("path.is_file()")
        self.assertGreaterEqual(symlink_at, 0)
        self.assertGreater(is_file_at, symlink_at)
        guard = source[symlink_at:is_file_at]
        self.assertIn("continue", guard)


if __name__ == "__main__":
    unittest.main()
