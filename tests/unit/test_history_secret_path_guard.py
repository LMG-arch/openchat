"""历史提交中的禁名文件复核（硬约束 3 / CK-13 / D-A-305）。

背景：D-A-299 / D-A-304 把内容闸挂在 `pre-commit` 与 `pre-merge-commit` 上，
但它们只看得见**提交入口**：

  1. `git commit --no-verify` 跳过全部本地钩子；
  2. `git merge --ff-only` 不产生合并提交，**不运行任何钩子**。

两种路径都能把 `.env` / `secrets/*` 等禁名文件带进历史。事后 `dev check` 的
CK-13 只扫当前工作区已跟踪文件——文件若随后被删除，历史中的泄漏不留任何痕迹。
实测（`D:/work/toolchain/probe_da305h`）：`.env` 已在 develop 历史中且仍在工作区，
`release check` 返回 RC 0 / OK。

判据：
  1. `--no-verify` 提交 `.env` -> 历史判据必红且点名文件；
  2. 干净历史 -> 通过（防过度修复）；
  3. `*.env.example` 不误报；
  4. `secrets/*` 目录中的文件必红；
  5. 已从工作区删除但仍在历史的禁名文件必红（专测「扫历史」而非扫树）；
  6. CK-14 端到端：同样的仓，无泄漏时 exit 0，有泄漏时 exit 4 且输出点名；
  7. 判定模式与 `.githooks/pre-commit` 逐条一致（防两处漂移）；
  8. 真实仓历史必须干净。
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import release_check  # noqa: E402

PRE_COMMIT_HOOK = REPO_ROOT / ".githooks" / "pre-commit"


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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da305-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "README.md")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")

    def _leak(self, path: str, content: str = "placeholder\n") -> None:
        """--no-verify 模拟绕过提交钩子后已经存在的历史。"""
        _git(self.repo, "switch", "-q", "-c", f"feature/leak-{len(path)}")
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        _git(self.repo, "add", path)
        done = _git(self.repo, "commit", "-q", "--no-verify",
                    "-m", f"T-P8-08: leak {path}")
        self.assertEqual(done.returncode, 0, f"预置泄漏提交失败: {done.stderr}")
        _git(self.repo, "switch", "-q", "develop")
        _git(self.repo, "merge", "-q", "--ff-only", f"feature/leak-{len(path)}")


class HistorySecretPathTest(_RepoCase):
    def test_clean_history_passes(self):
        self.assertIsNone(release_check.check_historical_secret_paths(self.repo))

    def test_no_verify_env_in_history_is_reported(self):
        self._leak(".env")
        self.assertEqual(release_check.historical_secret_paths(self.repo), [".env"])
        failure = release_check.check_historical_secret_paths(self.repo)
        self.assertIsNotNone(failure)
        self.assertIn(".env", failure)
        self.assertIn("历史", failure)

    def test_env_example_is_not_flagged(self):
        self._leak("app.env.example")
        self.assertIsNone(release_check.check_historical_secret_paths(self.repo))

    def test_secrets_directory_is_flagged(self):
        self._leak("secrets/token.txt")
        self.assertEqual(
            release_check.historical_secret_paths(self.repo), ["secrets/token.txt"],
        )

    def test_deleted_from_worktree_is_still_reported(self):
        self._leak(".env")
        _git(self.repo, "rm", "-q", ".env")
        removed = _git(self.repo, "commit", "-q", "--no-verify",
                       "-m", "T-P8-08: remove env")
        self.assertEqual(removed.returncode, 0, removed.stderr)
        self.assertFalse((self.repo / ".env").exists())
        self.assertIn(".env", release_check.historical_secret_paths(self.repo),
                      "文件已删但历史仍在，必须继续判红")


class Ck14EndToEndTest(_RepoCase):
    """让 CK-14 的其它判据全部通过，只留「历史泄漏」一个变量。"""

    def setUp(self):
        super().setUp()
        shutil.copytree(REPO_ROOT / ".githooks", self.repo / ".githooks")
        (self.repo / "contracts").mkdir()
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")
        (self.repo / ".github").mkdir()
        shutil.copy(REPO_ROOT / ".github" / "PULL_REQUEST_TEMPLATE.md",
                    self.repo / ".github" / "PULL_REQUEST_TEMPLATE.md")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-q", "-m", "T-P8-08: add guards")
        # D-A-317：CK-14 新增历史内容闸，干净仓夹具须登记基线后才算「干净」。
        baseline = self.repo / release_check.HISTORY_CONTENT_BASELINE
        baseline.parent.mkdir(parents=True, exist_ok=True)
        sha = _git(self.repo, "rev-parse", "HEAD").stdout.strip()
        baseline.write_text(json.dumps({"baseline_commit": sha, "recorded_at": "2026-11-19",
                                        "known_pre_baseline_hits": 0}), encoding="utf-8")
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-q", "-m", "T-P8-08: record history baseline")
        _git(self.repo, "config", "core.hooksPath", ".githooks")
        for hook in release_check.REQUIRED_HOOKS:
            _git(self.repo, "update-index", "--chmod=+x", f".githooks/{hook}")

    def _run(self) -> tuple[int, str]:
        import contextlib
        import io
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = release_check.run_release_check([], self.repo)
        return rc, buf.getvalue()

    def test_clean_repository_passes(self):
        self.assertIsNone(release_check.check_hooks_active(self.repo))
        rc, out = self._run()
        self.assertEqual(rc, 0, f"无泄漏时 CK-14 不应报红: {out}")

    def test_ck14_fails_on_history_leak(self):
        self._leak(".env")
        rc, out = self._run()
        self.assertEqual(rc, release_check.EXIT_CHECK_FAILED)
        self.assertIn(".env", out)
        self.assertIn("历史", out)


class PatternParityTest(unittest.TestCase):
    def _hook_patterns(self) -> set[str]:
        text = PRE_COMMIT_HOOK.read_text(encoding="utf-8", errors="replace")
        # 用 rsplit：`*.env)` 分支里还嵌了一个 case，第一个 esac 是内层的。
        body = text.split('case "$f" in', 1)[1].rsplit("esac", 1)[0]
        patterns: set[str] = set()
        for line in body.splitlines():
            line = line.strip()
            if ")" not in line:
                continue
            head = line.split(")", 1)[0]
            if head in ("", "*"):
                continue
            for token in head.split("|"):
                token = token.strip()
                # 排除 echo 正文里被 ")" 截断的片段（含空白或引号）。
                if not token or token == "*":
                    continue
                if any(ch.isspace() for ch in token) or '"' in token or "'" in token:
                    continue
                patterns.add(token)
        return patterns

    def test_python_patterns_match_hook_exactly(self):
        expected = set(release_check.FORBIDDEN_PATH_PATTERNS) | set(
            release_check.ALLOWED_PATH_PATTERNS)
        self.assertEqual(
            self._hook_patterns(), expected,
            "release_check 与 pre-commit 的禁名模式出现漂移；两处必须一致",
        )

    def test_real_repository_history_is_clean(self):
        self.assertEqual(
            release_check.historical_secret_paths(REPO_ROOT), [],
            "真实仓历史中出现禁名文件（硬约束 3）",
        )


if __name__ == "__main__":
    unittest.main()
