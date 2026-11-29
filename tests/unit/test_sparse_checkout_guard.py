"""sparse checkout 不得让缺席文件静默退出 CK-13 扫描面（硬约束 3 / D-A-327）。

背景：CK-13 按 `git ls-files` 列举路径后读**工作区**内容。`git sparse-checkout`
让部分 tracked 文件在磁盘上不存在，`read_scannable_texts()` 对
`FileNotFoundError` 返回 `None`（D-A-314 为扫描期删除竞态保留的口径），这些
文件便静默掉出扫描面；而 `git push` 上传的是完整对象库。与 D-A-324/325/326
同族：输入视图静默缺失，未检查被写成通过。

判据：
  1. 盲区自证：稀疏后工作区扫描命中 0，而 `git show` 的 HEAD blob 命中非 0；
     守卫判红并点名 D-A-327；
  2. `core.sparseCheckout` 未启用 / 显式为 false 时判绿；
  3. CK-14 端到端 exit 4；
  4. 真实仓未启用 sparse checkout。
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da327-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        empty_cfg = self.repo / "empty.gitconfig"
        empty_cfg.write_text("", encoding="utf-8")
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

    def _commit(self, rel: str, content: str, message: str = "T-P8-08: probe") -> None:
        target = self.repo / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        _git(self.repo, "add", rel)
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", message)
        self.assertEqual(done.returncode, 0, f"提交失败: {done.stderr}")

    def _sparse(self, *patterns: str) -> None:
        done = _git(self.repo, "sparse-checkout", "init", "--no-cone")
        self.assertEqual(done.returncode, 0, f"sparse init 失败: {done.stderr}")
        done = _git(self.repo, "sparse-checkout", "set", "--no-cone", *patterns)
        self.assertEqual(done.returncode, 0, f"sparse set 失败: {done.stderr}")


class BlindSpotTests(_RepoCase):
    def test_sparse_checkout_hides_worktree_scan_but_guard_red(self):
        self._commit("docs/leak.txt", f"联系 {PHONE}\n", "T-P8-08: leak")
        self._sparse(
            "README.md", "contracts/",
            release_check.HISTORY_CONTENT_BASELINE.as_posix(),
        )

        self.assertFalse(
            (self.repo / "docs/leak.txt").exists(),
            "盲区自证前提：sparse checkout 后泄漏文件必须不在工作区",
        )
        self.assertEqual(
            privacy.scan_tree(self.repo), [],
            "盲区自证：CK-13 工作区扫描看不到缺席的 tracked 文件",
        )
        blob = _git(self.repo, "show", "HEAD:docs/leak.txt")
        self.assertEqual(blob.returncode, 0, blob.stderr)
        self.assertIn(PHONE, blob.stdout, "对象库仍保存原文，push 会上传它")
        rules = privacy.load_rules(self.repo)
        self.assertTrue(privacy.scan_text(blob.stdout, rules),
                        "原文经规则扫描必须命中")

        self.assertTrue(release_check.sparse_checkout_enabled(self.repo))
        problem = release_check.check_sparse_checkout(self.repo)
        self.assertIsNotNone(problem, "启用 sparse checkout 必须判红")
        self.assertIn("D-A-327", problem)
        self.assertIn("sparse checkout", problem)
        self.assertIn("sparse-checkout disable", problem)


class GreenTests(_RepoCase):
    def test_default_repository_is_green(self):
        self.assertFalse(release_check.sparse_checkout_enabled(self.repo))
        self.assertIsNone(release_check.check_sparse_checkout(self.repo))

    def test_explicit_false_is_green(self):
        done = _git(self.repo, "config", "core.sparseCheckout", "false")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertFalse(release_check.sparse_checkout_enabled(self.repo))
        self.assertIsNone(release_check.check_sparse_checkout(self.repo))


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_sparse_checkout(self):
        done = _git(self.repo, "config", "core.sparseCheckout", "true")
        self.assertEqual(done.returncode, 0, done.stderr)
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-327", buf.getvalue())


class RealRepoTests(unittest.TestCase):
    def test_real_repo_has_no_sparse_checkout(self):
        self.assertFalse(
            release_check.sparse_checkout_enabled(REPO_ROOT),
            "真实仓不得启用 sparse checkout：缺席文件无法证明干净",
        )
        self.assertIsNone(release_check.check_sparse_checkout(REPO_ROOT))


if __name__ == "__main__":
    unittest.main()
