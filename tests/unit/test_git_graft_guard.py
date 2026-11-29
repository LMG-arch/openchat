"""`.git/info/grafts` 移植文件不得改写历史闸的输入视图（硬约束 3 / D-A-323）。

背景：D-A-321 处理了 `refs/replace/*`，但 `.git/info/grafts` 是同一类
「输入视图改写」的遗留入口。把某提交写成无父后，`git log --all -p` /
`git log --all --name-only` 只看得到 graft 之后的范围，`git push` 上传的
却是**原始历史**——泄漏祖先对 CK-14 的历史闸全部不可见。grafts 没有
`--no-replace-objects` 这样的 CLI 开关，只能把 graft 文件指向空设备中和。

判据：
  1. 合成仓：graft 后朴素 `git log -p` 零命中（盲区自证），
     `historical_content_hits()` 仍命中（`git_output` 已中和 graft 文件）；
  2. `graft_entries()` 点名条目，`check_grafts()` 报红并说明原因；
  3. 干净仓无 grafts -> 绿色（防过度修复）；
  4. 即便 graft 不影响任何敏感内容，存在 graft 也判红（fail-closed）；
  5. CK-14 端到端 exit 4；
  6. 真实仓零 grafts；
  7. `git_output` 静态含 `GIT_GRAFT_FILE`。
"""

from __future__ import annotations

import inspect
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da323-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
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

    def _graft(self, *lines: str) -> Path:
        path = release_check.graft_file_path(self.repo)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        return path


class GraftBlindSpotTests(_RepoCase):
    def test_plain_log_is_blind_but_gate_sees_leak(self):
        leak = self._commit("docs/leak.md", f"联系 {PHONE}\n", "T-P8-08: leak")
        # 后续提交必须删除泄漏文件：clean 被 graft 成根提交后，`git log -p`
        # 会以空树为基准展示 clean 的整棵树，泄漏文件若仍在树里就仍可见。
        removed = _git(self.repo, "rm", "-q", "docs/leak.md")
        self.assertEqual(removed.returncode, 0, f"删除泄漏文件失败: {removed.stderr}")
        clean = self._commit("docs/clean.md", "干净内容\n", "T-P8-08: clean")
        self._graft(clean)  # clean 被 graft 成无父 -> 祖先 leak 从视图消失
        # 朴素 git log（应用 grafts）——修复前的判据输入视图，看不到泄漏。
        plain = subprocess.run(
            ["git", "log", "--all", "--not", self.baseline, "-p", "--unified=0",
             "--no-color", f"--format={release_check.PATCH_COMMIT_PREFIX}%H"],
            cwd=self.repo, env=_env(), capture_output=True, text=True,
            encoding="utf-8", errors="replace",
        )
        self.assertEqual(plain.returncode, 0, plain.stderr)
        self.assertNotIn(PHONE, plain.stdout, "盲区自证：应用 grafts 后朴素 git log 不应看到泄漏")
        hits = release_check.historical_content_hits(self.repo)
        self.assertTrue(
            any(h[0] == leak[:12] for h in hits),
            f"门禁必须绕过 grafts、命中原始泄漏提交 {leak[:12]}: {hits}",
        )
        self.assertIsNotNone(release_check.check_historical_file_content(self.repo))


class GraftDetectionTests(_RepoCase):
    def test_entries_named_and_problem_explains(self):
        clean = self._commit("docs/clean.md", "干净内容\n", "T-P8-08: clean")
        self._graft(clean)
        self.assertEqual(release_check.graft_entries(self.repo), [clean])
        problem = release_check.check_grafts(self.repo)
        self.assertIsNotNone(problem, "存在 grafts 必须报红")
        self.assertIn("D-A-323", problem)

    def test_comments_and_blank_lines_ignored(self):
        path = self._graft("# 注释", "", "  ")
        self.assertEqual(release_check.graft_entries(self.repo), [])
        self.assertIsNone(release_check.check_grafts(self.repo), f"仅注释/空行不构成移植: {path}")

    def test_clean_repo_is_green(self):
        self.assertEqual(release_check.graft_entries(self.repo), [])
        self.assertIsNone(release_check.check_grafts(self.repo))

    def test_harmless_graft_still_red(self):
        """graft 的是不含敏感内容的提交也判红：发布仓不该有任何 grafts。"""
        a = self._commit("docs/a.md", "a\n", "T-P8-08: a")
        self._commit("docs/b.md", "b\n", "T-P8-08: b")
        self._graft(a)
        self.assertIsNotNone(
            release_check.check_grafts(self.repo),
            "无害 graft 同样掩盖真实父链视图，必须 fail-closed",
        )


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_graft(self):
        clean = self._commit("docs/clean.md", "干净内容\n", "T-P8-08: clean")
        self._graft(clean)
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-323", buf.getvalue())


class StaticAndRealRepoTests(unittest.TestCase):
    def test_git_output_neutralises_graft_file(self):
        source = inspect.getsource(release_check.git_output)
        self.assertIn("git_env", source,
                      "git_output 必须走 git_env 中和 grafts，否则历史判据看的是被 graft 后的视图")
        self.assertIn("GIT_GRAFT_FILE", inspect.getsource(release_check.git_env),
                      "git_env 必须把 GIT_GRAFT_FILE 指向空设备")

    def test_real_repo_zero_grafts(self):
        self.assertEqual(
            release_check.graft_entries(REPO_ROOT), [],
            "真实仓不得存在 .git/info/grafts：它会让历史闸与上传内容脱节",
        )
        self.assertIsNone(release_check.check_grafts(REPO_ROOT))


if __name__ == "__main__":
    unittest.main()
