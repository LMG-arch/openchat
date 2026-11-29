"""git replace 引用不得让历史闸看到另一段历史（硬约束 3 / D-A-321）。

背景：`git replace` 在本地对象视图里把一个对象换成另一个。历史内容闸
（D-A-317/319）用 `git log -p` 读历史，默认会应用替换——泄漏提交被替换成
一个干净提交后，`git log -p` 完全看不到泄漏行；而 `git push` 上传的仍是
**原始对象**（替换引用默认不推送），远端拿到未脱密内容。与 D-A-296…320
同族：扫描面存在静默盲区，这次被替换的是判据的输入视图。

判据：
  1. 合成仓：`git replace` 后朴素 `git log -p` 零命中（盲区自证），
     `historical_content_hits()` 仍命中（实现已加 `--no-replace-objects`）；
  2. `replacement_refs()` 点名替换引用，`check_replacement_refs()` 报红并说明原因；
  3. 干净仓无替换引用 -> 绿色（防过度修复）；
  4. 即便替换不改变任何敏感内容，存在替换引用也判红（fail-closed，发布仓不该有它）；
  5. CK-14 端到端 exit 4；
  6. 真实仓零替换引用。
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da321-"))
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

    def _leak_and_clean_commits(self) -> tuple[str, str]:
        leak = self._commit("docs/leak.md", f"联系 {PHONE}\n", "T-P8-08: leak")
        self.assertEqual(_git(self.repo, "checkout", "-q", "-b", "clean", "HEAD~1").returncode, 0)
        clean = self._commit("docs/clean.md", "干净内容\n", "T-P8-08: clean")
        self.assertEqual(_git(self.repo, "checkout", "-q", "develop").returncode, 0)
        return leak, clean

    def _replace(self, old: str, new: str) -> str:
        done = _git(self.repo, "replace", old, new)
        self.assertEqual(done.returncode, 0, f"git replace 失败: {done.stderr}")
        refs = release_check.replacement_refs(self.repo)
        self.assertEqual(len(refs), 1, f"替换引用未生效: {refs}")
        return refs[0]


class ReplacementBlindSpotTests(_RepoCase):
    def test_plain_log_is_blind_but_gate_sees_leak(self):
        leak, clean = self._leak_and_clean_commits()
        self._replace(leak, clean)
        # 朴素 git log（应用替换）——修复前的判据输入视图，看不到泄漏。
        plain = subprocess.run(
            ["git", "log", "--all", "--not", self.baseline, "-p", "--unified=0",
             "--no-color", f"--format={release_check.PATCH_COMMIT_PREFIX}%H"],
            cwd=self.repo, env=_env(), capture_output=True, text=True,
            encoding="utf-8", errors="replace",
        )
        self.assertEqual(plain.returncode, 0, plain.stderr)
        self.assertNotIn(PHONE, plain.stdout, "盲区自证：应用替换后朴素 git log 不应看到泄漏")
        hits = release_check.historical_content_hits(self.repo)
        self.assertTrue(
            any(h[0] == leak[:12] for h in hits),
            f"门禁必须绕过替换、命中原始泄漏提交 {leak[:12]}: {hits}",
        )
        self.assertIsNotNone(release_check.check_historical_file_content(self.repo))


class ReplacementRefDetectionTests(_RepoCase):
    def test_refs_named_and_problem_explains(self):
        leak, clean = self._leak_and_clean_commits()
        ref = self._replace(leak, clean)
        self.assertIn(ref, release_check.replacement_refs(self.repo))
        problem = release_check.check_replacement_refs(self.repo)
        self.assertIsNotNone(problem, "存在替换引用必须报红")
        self.assertIn("D-A-321", problem)
        self.assertIn(ref, problem)

    def test_clean_repo_is_green(self):
        self.assertEqual(release_check.replacement_refs(self.repo), [])
        self.assertIsNone(release_check.check_replacement_refs(self.repo))

    def test_harmless_replacement_still_red(self):
        """替换的是不含敏感内容的对象也判红：发布仓不该有任何替换引用。"""
        _git(self.repo, "checkout", "-q", "-b", "a", "HEAD")
        first = self._commit("docs/a.md", "a\n", "T-P8-08: a")
        _git(self.repo, "checkout", "-q", "-b", "b", "HEAD~1")
        second = self._commit("docs/b.md", "b\n", "T-P8-08: b")
        _git(self.repo, "checkout", "-q", "develop")
        self._replace(first, second)
        self.assertIsNotNone(
            release_check.check_replacement_refs(self.repo),
            "无害替换同样掩盖真实对象视图，必须 fail-closed",
        )


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_replacement_ref(self):
        leak, clean = self._leak_and_clean_commits()
        self._replace(leak, clean)
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-321", buf.getvalue())


class StaticAndRealRepoTests(unittest.TestCase):
    def test_git_output_disables_replace_objects(self):
        source = inspect.getsource(release_check.git_output)
        self.assertIn("--no-replace-objects", source,
                      "git_output 必须禁用替换对象，否则历史判据看的是替换后的视图")

    def test_real_repo_zero_replacement_refs(self):
        self.assertEqual(
            release_check.replacement_refs(REPO_ROOT), [],
            "真实仓不得存在 git replace 引用：它会让历史闸与上传内容脱节",
        )
        self.assertIsNone(release_check.check_replacement_refs(REPO_ROOT))


if __name__ == "__main__":
    unittest.main()
