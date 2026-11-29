"""smudge / process filter 不得让工作区扫描致盲（硬约束 3 / D-A-326）。

背景：CK-13 扫描工作区文件内容，而 `.gitattributes` 的 `filter=<driver>` 配合
`filter.<driver>.smudge` / `.process` 会在 checkout 时用命令输出替换工作区文件。
对象库与 `git push` 上传的仍是原文，CK-13 看到的却是掩码视图——与 D-A-324
（`-diff`）和 D-A-325（textconv）同族：输入视图静默失明，发布闸判绿而原文照常
进入历史并被上传。

判据：
  1. 盲区自证：工作区扫描（`privacy.scan_tree`）命中 0，而 `git show` 的
     HEAD blob 命中非 0；守卫判红并点名 driver；
  2. 仓库本地 smudge / process 一律判红（fail-closed）；
  3. 全局 / 系统 scope 的 driver 只在 attributes 引用时判红（避免
     `git lfs install` 写入的全局 `filter.lfs.*` 让所有仓恒红）；
  4. 只有 `.clean` 不判红（clean 改写的是写入对象库的内容，push 上传的
     就是 clean 后的结果，不存在「原文上传而闸看到另一视图」）；
  5. CK-14 端到端 exit 4；
  6. 真实仓零命中。
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from io import StringIO
from pathlib import Path
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy, release_check  # noqa: E402
from _history_fixture import clean_seed_sha  # noqa: E402

# 运行时拼装，避免本测试文件自身被 CK-13 命中（D-A-295 同型）。
PHONE = "1" + "39" + "-" + "1234" + "-" + "5678"
MASK = "XXXXXXXXX"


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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da326-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        empty_cfg = self.repo / "empty.gitconfig"
        empty_cfg.write_text("", encoding="utf-8")
        self.global_cfg = empty_cfg
        patcher = mock.patch.dict(os.environ, {
            "GIT_CONFIG_GLOBAL": str(empty_cfg),
            "GIT_CONFIG_SYSTEM": str(empty_cfg),
        })
        patcher.start()
        self.addCleanup(patcher.stop)

        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        (self.repo / "contracts").mkdir(parents=True, exist_ok=True)
        shutil.copyfile(
            REPO_ROOT / "contracts" / "privacy.yaml",
            self.repo / "contracts" / "privacy.yaml",
        )
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "README.md", "contracts/privacy.yaml")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        self.baseline = clean_seed_sha(self.repo)
        path = self.repo / release_check.HISTORY_CONTENT_BASELINE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({
            "baseline_commit": self.baseline,
            "recorded_at": "2026-11-19",
            "known_pre_baseline_hits": 0,
        }), encoding="utf-8")
        _git(self.repo, "add", path.relative_to(self.repo).as_posix())
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", "T-P8-08: record baseline")
        self.assertEqual(done.returncode, 0, f"基线提交失败: {done.stderr}")

    def _commit(self, rel: str, content: str, message: str = "T-P8-08: probe") -> str:
        target = self.repo / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        _git(self.repo, "add", rel)
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", message)
        self.assertEqual(done.returncode, 0, f"提交失败: {done.stderr}")
        return _git(self.repo, "rev-parse", "HEAD").stdout.strip()

    def _checkout_from_blob(self, rel: str) -> None:
        """删除工作区文件再 checkout，让 smudge / process filter 真正执行。"""
        (self.repo / rel).unlink()
        done = _git(self.repo, "checkout", "--", rel)
        self.assertEqual(done.returncode, 0, f"checkout 失败: {done.stderr}")


class BlindSpotTests(_RepoCase):
    def test_smudge_filter_hides_worktree_scan_but_guard_red(self):
        self._commit("docs/leak.txt", f"联系 {PHONE}\n", "T-P8-08: leak")
        self._commit(".gitattributes", "*.txt filter=mask\n", "T-P8-08: attr")
        cmd = f"sed 's/{PHONE}/{MASK}/g'"
        self.assertEqual(
            _git(self.repo, "config", "filter.mask.clean", "cat").returncode, 0,
        )
        self.assertEqual(
            _git(self.repo, "config", "filter.mask.smudge", cmd).returncode, 0,
        )
        self._checkout_from_blob("docs/leak.txt")

        worktree = (self.repo / "docs/leak.txt").read_text(encoding="utf-8")
        self.assertNotIn(PHONE, worktree, "盲区自证：smudge 后工作区应是掩码视图")
        self.assertEqual(privacy.scan_tree(self.repo), [],
                         "盲区自证：CK-13 工作区扫描看不到被 smudge 掩码的原文")
        blob = subprocess.run(
            ["git", "show", "HEAD:docs/leak.txt"], cwd=self.repo, env=_env(),
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        self.assertEqual(blob.returncode, 0, blob.stderr)
        self.assertIn(PHONE, blob.stdout, "对象库仍保存原文，push 会上传它")
        rules = privacy.load_rules(self.repo)
        self.assertTrue(privacy.scan_text(blob.stdout, rules),
                        "原文经规则扫描必须命中")

        self.assertEqual(release_check.filter_view_drivers(self.repo),
                         ["filter.mask.smudge"])
        problem = release_check.check_filter_view_drivers(self.repo)
        self.assertIsNotNone(problem, "smudge filter 必须判红")
        self.assertIn("D-A-326", problem)
        self.assertIn("filter.mask.smudge", problem)

    def test_local_process_driver_is_red(self):
        self._commit("docs/note.txt", "hi\n", "T-P8-08: note")
        done = _git(self.repo, "config", "filter.probe.process", "cat")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(release_check.filter_view_drivers(self.repo),
                         ["filter.probe.process"])
        problem = release_check.check_filter_view_drivers(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("D-A-326", problem)


class ScopeTests(_RepoCase):
    def test_unreferenced_global_smudge_is_green(self):
        """宿主全局配置（如 `git lfs install` 的 filter.lfs.*）未被引用时不误报。"""
        self.global_cfg.write_text(
            '[filter "lfs"]\n\tsmudge = git-lfs smudge -- %f\n'
            '\tprocess = git-lfs filter-process\n\tclean = git-lfs clean -- %f\n',
            encoding="utf-8",
        )
        self._commit("docs/note.md", "hi\n", "T-P8-08: note")
        self.assertEqual(release_check.filter_view_drivers(self.repo), [])
        self.assertIsNone(release_check.check_filter_view_drivers(self.repo))

    def test_referenced_global_smudge_is_red(self):
        self.global_cfg.write_text(
            '[filter "lfs"]\n\tsmudge = git-lfs smudge -- %f\n', encoding="utf-8",
        )
        self._commit("docs/note.txt", "hi\n", "T-P8-08: note")
        self._commit(".gitattributes", "*.txt filter=lfs\n", "T-P8-08: attr")
        self.assertEqual(release_check.filter_view_drivers(self.repo),
                         ["filter.lfs.smudge"])
        problem = release_check.check_filter_view_drivers(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("filter.lfs.smudge", problem)

    def test_clean_only_driver_is_green(self):
        """clean 只决定写入对象库的内容，push 上传的就是它，不构成失明路径。"""
        self._commit("docs/note.txt", "hi\n", "T-P8-08: note")
        done = _git(self.repo, "config", "filter.probe.clean", "cat")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(release_check.filter_view_drivers(self.repo), [])
        self.assertIsNone(release_check.check_filter_view_drivers(self.repo))


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_filter_view_driver(self):
        done = _git(self.repo, "config", "filter.mask.smudge", "cat")
        self.assertEqual(done.returncode, 0, done.stderr)
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-326", buf.getvalue())


class RealRepoTests(unittest.TestCase):
    def test_real_repo_has_no_filter_view_driver(self):
        self.assertEqual(
            release_check.filter_view_drivers(REPO_ROOT), [],
            "真实仓不得配置改写工作区内容的 smudge / process filter",
        )
        self.assertIsNone(release_check.check_filter_view_drivers(REPO_ROOT))


if __name__ == "__main__":
    unittest.main()
