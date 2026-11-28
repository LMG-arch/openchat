"""浅克隆下历史判据静默失效必须被拦（CK-14 / D-A-306）。

D-A-305 给 CK-14 加了历史禁名文件判据（`git log --all`），但浅克隆里 `git log
--all` 只看得到 `--depth` 之内的提交：历史被截断，禁名文件与提交信息两条判据
都只扫到残片却照常判绿。CI 环境常用 `git clone --depth 1`，这正是 D-A-296…305
同一族「执行者缺席而无人察觉」的延续——判据在，输入被截断了。

判据：
  1. 完整仓（含真实仓）不算浅克隆；
  2. `git clone --depth 1 file://…` 必须被识别为浅克隆；
  3. CK-14 在浅克隆上 exit 4 且输出点名「浅克隆」；
  4. 同一个仓的完整副本 exit 0（防过度修复，证明只差浅克隆一个变量）；
  5. 失败信息给出 `--unshallow` 修复路径；
  6. 真实仓历史判据必须在非浅克隆上运行（防「本地恰好完整」掩盖问题）。
"""

from __future__ import annotations

import contextlib
import json
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy, release_check  # noqa: E402


def _env() -> dict[str, str]:
    env = dict(os.environ)
    parts = [str(REPO_ROOT / "tools" / "openchatctl"), "D:/work/toolchain/pylib"]
    if env.get("PYTHONPATH"):
        parts.append(env["PYTHONPATH"])
    env["PYTHONPATH"] = os.pathsep.join(parts)
    env["OPENCHATCTL_PYTHON"] = sys.executable
    return env


def _git(repo: Path, *args: str,
         env: dict[str, str] | None = None) -> subprocess.CompletedProcess:
    run_env = _env()
    if env:
        run_env.update(env)
    return subprocess.run(
        ["git", *args], cwd=repo, env=run_env,
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )


class _FullRepoCase(unittest.TestCase):
    """构造一个 CK-14 除历史深度外全部合规的仓。"""

    def setUp(self):
        self.repo = Path(tempfile.mkdtemp(prefix="och-da306-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        shutil.copytree(REPO_ROOT / ".githooks", self.repo / ".githooks")
        (self.repo / "contracts").mkdir()
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")
        (self.repo / ".github").mkdir()
        shutil.copy(REPO_ROOT / ".github" / "PULL_REQUEST_TEMPLATE.md",
                    self.repo / ".github" / "PULL_REQUEST_TEMPLATE.md")
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "-A")
        _git(self.repo, "update-index", "--chmod=+x", ".githooks/pre-commit")
        _git(self.repo, "update-index", "--chmod=+x", ".githooks/commit-msg")
        _git(self.repo, "update-index", "--chmod=+x", ".githooks/pre-merge-commit")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        # D-A-317：CK-14 新增历史内容闸，完整仓夹具须登记基线后才算「干净」。
        baseline = self.repo / release_check.HISTORY_CONTENT_BASELINE
        baseline.parent.mkdir(parents=True, exist_ok=True)
        rules = privacy.load_rules(self.repo)

        def _baseline_document() -> str:
            sha = _git(self.repo, "rev-parse", "HEAD").stdout.strip()
            return json.dumps({"baseline_commit": sha, "recorded_at": "2026-11-19",
                               "known_pre_baseline_hits": 0})

        # D-A-393：基线文件在 baseline 之后提交，历史内容闸会扫到其中的 seed SHA。
        # 随机 40 位十六进制串含 `1[3-9]\d{9}` 的概率实测约 0.25%/次，会随机误报
        # 手机号。amend seed 提交（换 committer date → 换 SHA）直到文档干净。
        for attempt in range(20):
            document = _baseline_document()
            if not privacy.scan_text(document, rules):
                break
            amended = _git(
                self.repo, "commit", "-q", "--amend", "--no-edit",
                env={"GIT_COMMITTER_DATE": f"2026-11-19T00:00:{attempt:02d}+0800"},
            )
            self.assertEqual(amended.returncode, 0, f"seed amend 失败: {amended.stderr}")
        else:
            self.fail("20 次修正 seed SHA 仍撞隐私规则（D-A-393）")
        baseline.write_text(document, encoding="utf-8")
        _git(self.repo, "add", "-A")
        recorded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: record history baseline")
        self.assertEqual(recorded.returncode, 0, recorded.stderr)
        _git(self.repo, "config", "core.hooksPath", ".githooks")

    def _run(self, root: Path) -> tuple[int, str]:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = release_check.run_release_check([], root)
        return rc, buf.getvalue()

    def _shallow_clone(self) -> Path:
        dest = Path(tempfile.mkdtemp(prefix="och-da306-shallow-")) / "clone"
        self.addCleanup(lambda: shutil.rmtree(dest.parent, ignore_errors=True))
        cloned = _git(
            self.repo.parent, "clone", "-q", "--depth", "1",
            self.repo.as_uri(), str(dest),
        )
        self.assertEqual(cloned.returncode, 0, f"浅克隆失败: {cloned.stderr}")
        # 配置不随 clone 复制；补齐后「浅克隆」是 CK-14 唯一不满足的条件。
        _git(dest, "config", "core.hooksPath", ".githooks")
        return dest


class ShallowHistoryTest(_FullRepoCase):
    def test_full_repository_is_not_shallow(self):
        self.assertFalse(release_check.is_shallow_repository(self.repo))
        self.assertIsNone(release_check.check_history_coverage(self.repo))
        self.assertFalse(release_check.is_shallow_repository(REPO_ROOT))

    def test_shallow_clone_is_detected(self):
        clone = self._shallow_clone()
        self.assertTrue(release_check.is_shallow_repository(clone))
        failure = release_check.check_history_coverage(clone)
        self.assertIsNotNone(failure)
        self.assertIn("浅克隆", failure)

    def test_ck14_passes_on_full_repository(self):
        rc, out = self._run(self.repo)
        self.assertEqual(rc, 0, f"完整仓不应报红: {out}")

    def test_fixture_baseline_line_is_privacy_clean(self):
        """夹具自身不得把随机 SHA 变成手机号误报（D-A-393）。"""
        rules = privacy.load_rules(self.repo)
        document = (self.repo / release_check.HISTORY_CONTENT_BASELINE).read_text(
            encoding="utf-8")
        self.assertEqual(privacy.scan_text(document, rules), [])

    def test_amend_changes_seed_sha(self):
        """修正机制的可执行性：旧 SHA 必然命中、amend 必然换 SHA（D-A-393）。"""
        rules = privacy.load_rules(self.repo)
        # 运行时拼接：源码与提交历史中不得出现完整手机号形态串（CK-13）。
        dirty = '{"baseline_commit": "d1' + '3836822265' + 'd0bf976f7deb6f28d60cf2cd1be0"}'
        self.assertTrue(privacy.scan_text(dirty, rules),
                        "回归样本应命中手机号规则，否则本判据失效")
        before = _git(self.repo, "rev-parse", "HEAD").stdout.strip()
        amended = _git(self.repo, "commit", "-q", "--amend", "--no-edit", "--no-verify",
                       env={"GIT_COMMITTER_DATE": "2026-11-19T00:00:59+0800"})
        self.assertEqual(amended.returncode, 0, amended.stderr)
        after = _git(self.repo, "rev-parse", "HEAD").stdout.strip()
        self.assertNotEqual(before, after, "amend 必须改变 SHA 才能修正误报")

    def test_ck14_fails_on_shallow_clone(self):
        rc, out = self._run(self._shallow_clone())
        self.assertEqual(rc, release_check.EXIT_CHECK_FAILED)
        self.assertIn("浅克隆", out)
        self.assertIn("--unshallow", out)


if __name__ == "__main__":
    unittest.main()
