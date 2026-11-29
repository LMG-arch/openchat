"""diff 抑制属性不得让历史内容闸失明（硬约束 3 / D-A-324）。

背景：`historical_content_hits()` 只解析 `git log -p` 的 `+` 行，而 diff 是否
输出内容由 attributes 决定。提交一个 `.gitattributes` 写入 `* -diff`（或
`-text` / `binary`）后，所有文本文件在历史 diff 里只显示
`Binary files ... differ`，历史内容闸对泄漏内容完全失明，而 push 上传的
仍是原始文本。仓库内 `.gitattributes`、`.git/info/attributes` 与
`diff.<driver>.binary=true` 都是同一类输入视图改写（与 D-A-296…323 同族）。

判据：
  1. 盲区自证：`* -diff` 后朴素 `git log -p` 与 `historical_content_hits()`
     都看不到泄漏行，而 `check_diff_suppressing_attributes()` 判红并点路径；
  2. 既有合法二进制白名单（`.png` 等）不被误报；
  3. `-text` 同样判红；
  4. `.git/info/attributes` 判红；
  5. `diff.<driver>.binary=true` 判红（fail-closed）；
  6. 干净仓绿色；
  7. CK-14 端到端 exit 4；
  8. 真实仓零命中，`git_env` 含 `GIT_ATTR_NOSYSTEM`；
  9. D-A-325：`diff=<driver>` + `diff.<driver>.textconv` 是第三条失明通道——
     仓库本地任何 textconv 判红；全局 / 系统 driver 仅在 attributes 引用时判红。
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
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import release_check  # noqa: E402
from _history_fixture import baseline_document, clean_seed_sha  # noqa: E402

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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da324-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        # 隔离全局 / 系统 git config，避免宿主机上的 binary driver 影响判据。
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

    def _info_attributes(self) -> Path:
        rel = _git(self.repo, "rev-parse", "--git-path", "info/attributes").stdout.strip()
        path = Path(rel)
        return path if path.is_absolute() else self.repo / path


class BlindSpotTests(_RepoCase):
    def test_minus_diff_hides_plain_log_and_gate_but_guard_red(self):
        self._commit("docs/leak.md", f"联系 {PHONE}\n", "T-P8-08: leak")
        self._commit(".gitattributes", "* -diff\n", "T-P8-08: hide diff")
        # 盲区自证：朴素 git log 看不到泄漏行，修复前的历史内容闸同样看不到。
        plain = subprocess.run(
            ["git", "log", "--all", "--not", self.baseline, "-p", "--unified=0",
             "--no-color", f"--format={release_check.PATCH_COMMIT_PREFIX}%H"],
            cwd=self.repo, env=_env(), capture_output=True, text=True,
            encoding="utf-8", errors="replace",
        )
        self.assertEqual(plain.returncode, 0, plain.stderr)
        self.assertNotIn(PHONE, plain.stdout,
                         "盲区自证：`* -diff` 后朴素 git log 不应包含泄漏行")
        self.assertIn("Binary files", plain.stdout,
                      "盲区自证：被抑制的文件应显示为 Binary files")
        self.assertEqual(release_check.historical_content_hits(self.repo), [],
                         "盲区自证：仅靠 patch 行的内容闸在属性抑制下看不到泄漏")
        self.assertIsNone(release_check.check_historical_file_content(self.repo))
        # 守卫必须判红并点名被抑制的路径。
        suppressed = release_check.diff_suppressing_attributes(self.repo)
        self.assertIn("docs/leak.md", suppressed)
        problem = release_check.check_diff_suppressing_attributes(self.repo)
        self.assertIsNotNone(problem, "`* -diff` 必须判红")
        self.assertIn("D-A-324", problem)


class TextconvBlindSpotTests(_RepoCase):
    def test_textconv_hides_plain_log_and_gate_but_guard_red(self):
        """D-A-325：`diff=<driver>` + `diff.<driver>.textconv` 是第三条失明通道。"""
        self._commit("docs/leak.txt", f"联系 {PHONE}\n", "T-P8-08: leak")
        self._commit(".gitattributes", "*.txt diff=hide\n", "T-P8-08: attr")
        done = _git(self.repo, "config", "diff.hide.textconv", "echo")
        self.assertEqual(done.returncode, 0, done.stderr)
        plain = subprocess.run(
            ["git", "log", "--all", "--not", self.baseline, "-p", "--unified=0",
             "--no-color", f"--format={release_check.PATCH_COMMIT_PREFIX}%H"],
            cwd=self.repo, env=_env(), capture_output=True, text=True,
            encoding="utf-8", errors="replace",
        )
        self.assertEqual(plain.returncode, 0, plain.stderr)
        self.assertNotIn(PHONE, plain.stdout,
                         "盲区自证：textconv 后朴素 git log 不应包含泄漏行")
        self.assertEqual(release_check.historical_content_hits(self.repo), [],
                         "盲区自证：仅靠 patch 行的内容闸在 textconv 下看不到泄漏")
        drivers = release_check.diff_textconv_drivers(self.repo)
        self.assertEqual(drivers, ["diff.hide.textconv"])
        problem = release_check.check_diff_suppressing_attributes(self.repo)
        self.assertIsNotNone(problem, "存在 textconv driver 必须判红")
        self.assertIn("D-A-325", problem)
        self.assertIn("diff.hide.textconv", problem)


class DetectionTests(_RepoCase):
    def test_allowlisted_binary_extension_is_green(self):
        """既有 `.gitattributes` 里的真实二进制扩展名不属于「让文本失明」。"""
        self._commit("assets/logo.png", "not-really-png\n", "T-P8-08: png")
        self._commit(".gitattributes", "*.png binary\n", "T-P8-08: attr")
        self.assertEqual(release_check.diff_suppressing_attributes(self.repo), [])
        self.assertIsNone(release_check.check_diff_suppressing_attributes(self.repo))

    def test_minus_text_is_red(self):
        self._commit("docs/note.md", "hi\n", "T-P8-08: note")
        self._commit(".gitattributes", "docs/*.md -text\n", "T-P8-08: attr")
        suppressed = release_check.diff_suppressing_attributes(self.repo)
        self.assertIn("docs/note.md", suppressed)
        self.assertIsNotNone(release_check.check_diff_suppressing_attributes(self.repo))

    def test_info_attributes_is_red(self):
        path = self._info_attributes()
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("* -diff\n", encoding="utf-8")
        suppressed = release_check.diff_suppressing_attributes(self.repo)
        self.assertIn("README.md", suppressed)
        problem = release_check.check_diff_suppressing_attributes(self.repo)
        self.assertIsNotNone(problem, ".git/info/attributes 的抑制同样必须判红")
        self.assertIn("D-A-324", problem)

    def test_binary_driver_config_is_red(self):
        done = _git(self.repo, "config", "diff.probe.binary", "true")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(release_check.diff_binary_drivers(self.repo),
                         ["diff.probe.binary"])
        self.assertIsNotNone(release_check.check_diff_suppressing_attributes(self.repo))

    def test_unreferenced_textconv_driver_is_red(self):
        """fail-closed：发布闸不判断 driver 是否真被 attributes 引用。"""
        done = _git(self.repo, "config", "diff.unused.textconv", "echo")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(release_check.diff_textconv_drivers(self.repo),
                         ["diff.unused.textconv"])
        problem = release_check.check_diff_suppressing_attributes(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("D-A-325", problem)

    def test_unreferenced_global_textconv_driver_is_green(self):
        """宿主自带 driver（如 Git for Windows 的 astextplain）未被引用时不误报。

        该 driver 不在仓库里、不随 push 传播；只有 attributes 引用它时才可能
        让本地历史闸失明（见下一个用例）。
        """
        self.global_cfg.write_text(
            "[diff \"astextplain\"]\n\ttextconv = as_text\n", encoding="utf-8",
        )
        self._commit("docs/note.md", "hi\n", "T-P8-08: note")
        self.assertEqual(release_check.diff_textconv_drivers(self.repo), [])
        self.assertIsNone(release_check.check_diff_suppressing_attributes(self.repo))

    def test_referenced_global_textconv_driver_is_red(self):
        self.global_cfg.write_text(
            "[diff \"astextplain\"]\n\ttextconv = as_text\n", encoding="utf-8",
        )
        self._commit("docs/note.txt", "hi\n", "T-P8-08: note")
        self._commit(".gitattributes", "*.txt diff=astextplain\n", "T-P8-08: attr")
        self.assertEqual(release_check.diff_textconv_drivers(self.repo),
                         ["diff.astextplain.textconv"])
        problem = release_check.check_diff_suppressing_attributes(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("D-A-325", problem)

    def test_clean_repo_is_green(self):
        self._commit("docs/note.md", "hi\n", "T-P8-08: note")
        self.assertEqual(release_check.diff_suppressing_attributes(self.repo), [])
        self.assertEqual(release_check.diff_binary_drivers(self.repo), [])
        self.assertEqual(release_check.diff_textconv_drivers(self.repo), [])
        self.assertIsNone(release_check.check_diff_suppressing_attributes(self.repo))


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_suppressing_attributes(self):
        self._commit("docs/leak.md", f"联系 {PHONE}\n", "T-P8-08: leak")
        self._commit(".gitattributes", "* -diff\n", "T-P8-08: hide diff")
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-324", buf.getvalue())

    def test_run_release_check_exits_4_on_textconv_driver(self):
        done = _git(self.repo, "config", "diff.hide.textconv", "echo")
        self.assertEqual(done.returncode, 0, done.stderr)
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-325", buf.getvalue())


class StaticAndRealRepoTests(unittest.TestCase):
    def test_git_env_neutralises_system_attributes(self):
        source = inspect.getsource(release_check.git_env)
        self.assertIn("GIT_ATTR_NOSYSTEM", source,
                      "git_env 必须屏蔽系统 / 全局 attributes，否则宿主配置可改写 diff")

    def test_real_repo_no_suppressing_attributes(self):
        self.assertEqual(
            release_check.diff_suppressing_attributes(REPO_ROOT), [],
            "真实仓不得有被 attributes 抑制文本 diff 的受管路径",
        )
        self.assertEqual(
            release_check.diff_binary_drivers(REPO_ROOT), [],
            "真实仓不得配置将 diff 视为二进制的 driver",
        )
        self.assertEqual(
            release_check.diff_textconv_drivers(REPO_ROOT), [],
            "真实仓不得配置任何 textconv 内容改写 driver",
        )
        self.assertIsNone(release_check.check_diff_suppressing_attributes(REPO_ROOT))


if __name__ == "__main__":
    unittest.main()
