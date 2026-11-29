"""仅存于 reflog 的提交不得游离于历史闸之外（硬约束 3 / D-A-322）。

背景：D-A-305 / D-A-307 / D-A-317 / D-A-319 的历史判据都基于 `git log --all`。
`--all` 只覆盖**当前 ref 可达**的提交；`git commit --amend` / `git reset --hard`
会把含未脱密内容的提交从历史摘掉，对象仍留在对象库中（可经 reflog 或
`git fsck` 恢复），旧扫描面对它零痕迹。

判据：
  1. reflog-only 提交新增行含手机号 -> 内容闸必红且点名提交与文件；
     同时自证朴素 `git log --all` 视图确实看不到（盲区非臆造）；
  2. reflog-only 提交新增禁名文件 -> 路径闸必红；
  3. reflog-only 提交信息含手机号 -> 消息闸必红；
  4. 干净的 amend / 改写 -> 三道闸放行（防过度修复）；
  5. CK-14 端到端：同一仓 reflog-only 泄漏时 `run_release_check` 以 exit 4 结束；
  6. 真实仓：三类历史闸零命中，reflog 扫描面非空。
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

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import release_check  # noqa: E402
from _history_fixture import clean_seed_sha  # noqa: E402

# 运行时拼装，避免本测试文件自身被 CK-13 命中（D-A-295 / D-A-317 同型）。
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da322-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        rules_src = REPO_ROOT / "contracts" / "privacy.yaml"
        (self.repo / "contracts").mkdir(parents=True, exist_ok=True)
        shutil.copyfile(rules_src, self.repo / "contracts" / "privacy.yaml")
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "README.md", "contracts/privacy.yaml")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        self.baseline = clean_seed_sha(self.repo)

    def _write_baseline(self) -> None:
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
        _git(self.repo, "add", "-f", rel)
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", message)
        self.assertEqual(done.returncode, 0, f"提交失败: {done.stderr}")
        return _git(self.repo, "rev-parse", "HEAD").stdout.strip()

    def _drop_head_into_reflog(self) -> None:
        done = _git(self.repo, "reset", "--hard", "-q", "HEAD~1")
        self.assertEqual(done.returncode, 0, f"reset 失败: {done.stderr}")

    def _reflog_only_commits(self) -> list[str]:
        out = _git(self.repo, "rev-list", "--all", "--reflog", "--not", "--all").stdout
        return [line for line in out.splitlines() if line.strip()]


class ReflogOnlyLeakTests(_RepoCase):
    def test_reflog_only_content_leak_is_red(self):
        self._write_baseline()
        sha = self._commit("notes/readme.md", f"联系 {PHONE}\n")
        self._drop_head_into_reflog()

        self.assertIn(sha, self._reflog_only_commits(), "夹具未构造出 reflog-only 提交")
        plain = _git(
            self.repo, "log", "--all", "--not", self.baseline,
            "-m", "-p", "--unified=0",
        ).stdout
        self.assertNotIn(PHONE, plain, "朴素 --all 视图应看不到被摘掉的提交（盲区自证）")

        hits = release_check.historical_content_hits(self.repo)
        self.assertTrue(hits, "reflog-only 提交的新增行含手机号，内容闸必须命中")
        self.assertTrue(any(h[0] == sha[:12] for h in hits), f"命中必须点名提交: {hits}")
        self.assertTrue(any("notes/readme.md" in h[1] for h in hits), f"命中必须点名文件: {hits}")
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("D-A-317", problem)

    def test_reflog_only_forbidden_path_is_red(self):
        self._write_baseline()
        self._commit(".env", "PLACEHOLDER=1\n")
        self._drop_head_into_reflog()

        plain = _git(
            self.repo, "log", "--all", "--not", self.baseline,
            "--pretty=format:", "--name-only", "--diff-filter=A",
        ).stdout
        self.assertNotIn(".env", plain, "朴素 --all 视图应看不到被摘掉的禁名文件")

        leaked = release_check.historical_secret_paths(self.repo)
        self.assertIn(".env", leaked, "reflog-only 提交里的禁名文件必须被路径闸点名")

    def test_reflog_only_leaky_message_is_red(self):
        self._write_baseline()
        self._commit("notes/readme.md", "占位内容\n", f"T-P8-08: 联系 {PHONE}")
        self._drop_head_into_reflog()

        plain = _git(
            self.repo, "log", "--all", "--not", self.baseline, "--format=%B",
        ).stdout
        self.assertNotIn(PHONE, plain, "朴素 --all 视图应看不到被摘掉的提交信息")

        hits = release_check.historical_commit_message_hits(self.repo)
        self.assertTrue(hits, "reflog-only 提交信息含手机号，消息闸必须命中")

    def test_clean_rewrite_passes(self):
        self._write_baseline()
        self._commit("notes/readme.md", "干净内容\n")
        done = _git(
            self.repo, "commit", "-q", "--amend", "--no-verify",
            "-m", "T-P8-08: clean rewrite",
        )
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(release_check.historical_content_hits(self.repo), [])
        self.assertEqual(release_check.historical_commit_message_hits(self.repo), [])
        self.assertNotIn(".env", release_check.historical_secret_paths(self.repo))


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_reflog_only_leak(self):
        self._write_baseline()
        self._commit("notes/readme.md", f"联系 {PHONE}\n")
        self._drop_head_into_reflog()
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-317", buf.getvalue())


class RealRepositoryTests(unittest.TestCase):
    def test_real_repo_reflog_guards_are_green(self):
        self.assertEqual(
            release_check.historical_secret_paths(REPO_ROOT), [],
            "真实仓历史（含 reflog）不得出现禁名文件",
        )
        self.assertEqual(
            release_check.historical_commit_message_hits(REPO_ROOT), [],
            "真实仓历史（含 reflog）提交信息必须零命中",
        )
        self.assertEqual(
            release_check.historical_content_hits(REPO_ROOT), [],
            "真实仓基线之后（含 reflog）不得有未脱密新增行",
        )

    def test_real_repo_reflog_surface_is_available(self):
        all_commits = release_check.git_output(REPO_ROOT, "rev-list", "--all")
        with_reflog = release_check.git_output(REPO_ROOT, "rev-list", "--all", "--reflog")
        self.assertGreater(len(all_commits.splitlines()), 0)
        self.assertGreaterEqual(
            len(with_reflog.splitlines()), len(all_commits.splitlines()),
            "reflog 扫描面必须覆盖 --all 扫描面（不得缩窄）",
        )


if __name__ == "__main__":
    unittest.main()
