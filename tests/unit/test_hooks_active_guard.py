"""钩子必须真的生效——否则三道硬闸同时静默消失（R69 / R70 / 硬约束 3，D-A-300）。

背景：`.githooks/pre-commit` + `.githooks/commit-msg` 是三条硬约束的执行面：
禁直推 main / develop（R69）、提交信息带 T 编号（R70）、
提交前 CK-13 内容脱敏扫描（硬约束 3，D-A-299）。三者靠 `core.hooksPath = .githooks` 挂载。

实测取证（`D:/work/toolchain/probe_da300.py`）：
在临时仓把 `core.hooksPath` 指向**空目录** → 不合规提交信息（无 T 编号）
**`git commit` rc=0 成功**；指回真实 `.githooks` → rc=1 被拦。
而 `dev check` 十三阶段里**没有任何一条**核「钩子是否真的生效」，门禁照常全绿。

判据：
  1. 真实仓必须通过（`core.hooksPath` 指向仓内 `.githooks`，两个脚本存在且非空）；
  2. `core.hooksPath` 指向空目录 / 任何别处 → 必红；
  3. `core.hooksPath` 未设置（钩子落到 `.git/hooks`，而本仓的钩子装在 `.githooks`）→ 必红；
  4. 钩子脚本缺失或为空 → 必红；
  5. 纯函数负向自证：返回值必须**点名**具体原因，不得含糊；
  6. 活体：两个钩子正文里必须仍含各自的关键闸（防止「文件在但内容被清空成 exit 0」）。
"""

from __future__ import annotations

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import release_check  # noqa: E402


class _Repo:
    def __init__(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        subprocess.run(["git", "config", "user.email", "a@b"], cwd=self.root, check=True)
        subprocess.run(["git", "config", "user.name", "a"], cwd=self.root, check=True)
        (self.root / ".githooks").mkdir()
        for name in release_check.REQUIRED_HOOKS:
            shutil.copy(REPO_ROOT / ".githooks" / name, self.root / ".githooks" / name)
        # D-A-301：钩子必须已纳入 index 且带可执行位，否则 Linux 上会被 git 静默跳过。
        # 夹具默认给「正确状态」，负向用例再显式破坏它。
        subprocess.run(["git", "add", ".githooks"], cwd=self.root, check=True)
        self.set_hook_mode("100755")

    def set_hook_mode(self, mode: str) -> None:
        """把两个钩子的 index 模式改成 `mode`（如 '100644' 去可执行位）。"""
        subprocess.run(
            ["git", "update-index", f"--chmod={'+x' if mode == '100755' else '-x'}", *[
                f".githooks/{n}" for n in release_check.REQUIRED_HOOKS
            ]],
            cwd=self.root, check=True,
        )

    def set_hooks_path(self, value: str | None) -> None:
        if value is None:
            subprocess.run(["git", "config", "--unset", "core.hooksPath"],
                           cwd=self.root, capture_output=True)
            return
        subprocess.run(["git", "config", "core.hooksPath", value],
                       cwd=self.root, check=True)

    def close(self) -> None:
        self._tmp.cleanup()


class HooksActiveTest(unittest.TestCase):
    def setUp(self) -> None:
        self.repo = _Repo()

    def tearDown(self) -> None:
        self.repo.close()

    def test_repo_hooks_are_active(self):
        self.repo.set_hooks_path(".githooks")
        self.assertIsNone(release_check.check_hooks_active(self.repo.root))

    def test_empty_directory_target_is_rejected(self):
        empty = self.repo.root / "empty-hooks"
        empty.mkdir()
        self.repo.set_hooks_path(str(empty))
        failure = release_check.check_hooks_active(self.repo.root)
        self.assertIsNotNone(failure, "hooksPath 指向空目录时钩子全部失效，必须判红")
        self.assertIn("core.hooksPath", failure)

    def test_other_directory_target_is_rejected(self):
        self.repo.set_hooks_path(".git/hooks")
        self.assertIsNotNone(release_check.check_hooks_active(self.repo.root))

    def test_unset_hooks_path_is_rejected(self):
        self.repo.set_hooks_path(None)
        failure = release_check.check_hooks_active(self.repo.root)
        self.assertIsNotNone(failure, "未设置 hooksPath 时钩子落到 .git/hooks，本仓钩子不生效")
        self.assertIn("core.hooksPath", failure)

    def test_missing_hook_script_is_rejected(self):
        self.repo.set_hooks_path(".githooks")
        (self.repo.root / ".githooks" / "commit-msg").unlink()
        failure = release_check.check_hooks_active(self.repo.root)
        self.assertIsNotNone(failure)
        self.assertIn("commit-msg", failure)

    def test_empty_hook_script_is_rejected(self):
        self.repo.set_hooks_path(".githooks")
        (self.repo.root / ".githooks" / "pre-commit").write_text("", encoding="utf-8")
        failure = release_check.check_hooks_active(self.repo.root)
        self.assertIsNotNone(failure)
        self.assertIn("pre-commit", failure)

    def test_non_executable_hook_is_rejected(self):
        # D-A-301 实测缺口：index 里长期是 100644。Linux 上 git 直接跳过不可执行的钩子，
        # 三道硬闸消失且**一句报错都没有**——比「文件不存在」更隐蔽。
        self.repo.set_hooks_path(".githooks")
        self.repo.set_hook_mode("100644")
        failure = release_check.check_hooks_active(self.repo.root)
        self.assertIsNotNone(failure, "index 里非 100755 的钩子在 Linux 上不会被 git 执行")
        self.assertIn("100644", failure)
        self.assertIn("chmod", failure, "必须给出可执行的修复指引")

    def test_untracked_hook_is_rejected(self):
        # 钩子只在工作区、没进 index：克隆后压根不存在。
        self.repo.set_hooks_path(".githooks")
        subprocess.run(["git", "rm", "-q", "--cached", ".githooks/commit-msg"],
                       cwd=self.repo.root, check=True)
        failure = release_check.check_hooks_active(self.repo.root)
        self.assertIsNotNone(failure)
        self.assertIn("版本控制", failure)

    def test_hook_index_modes_are_read_from_index(self):
        # 纯函数自证：读的是 index，不是工作区——Windows 上 core.fileMode=false
        # 会让工作区恒显示 rwxr-xr-x，与 index 真相不一致。
        self.repo.set_hook_mode("100644")
        modes = release_check.hook_index_modes(self.repo.root)
        self.assertEqual("100644", modes.get("pre-commit"))
        self.assertEqual("100644", modes.get("commit-msg"))

    def test_failure_messages_name_the_reason(self):
        # 纯函数负向自证：不得返回「不通过」这种含糊结论，必须指出缺什么。
        self.repo.set_hooks_path("/elsewhere")
        failure = release_check.check_hooks_active(self.repo.root)
        self.assertTrue(failure and len(failure) > 20, f"结论过短，无法定位: {failure!r}")


class LiveHooksTest(unittest.TestCase):
    def test_repository_hooks_pass(self):
        self.assertIsNone(release_check.check_hooks_active(REPO_ROOT),
                          "真实仓的钩子必须已挂载且脚本存在")

    def test_repository_hooks_are_executable_in_index(self):
        # D-A-301：本仓这两行长期是 100644。克隆到 Linux 后钩子静默失效。
        modes = release_check.hook_index_modes(REPO_ROOT)
        for name in release_check.REQUIRED_HOOKS:
            self.assertEqual("100755", modes.get(name),
                             f"{name} 在 index 里必须是 100755（否则 Linux 上 git 跳过它）")

    def test_hooks_still_contain_their_guards(self):
        pre = (REPO_ROOT / ".githooks" / "pre-commit").read_text(encoding="utf-8")
        self.assertIn("main", pre)
        self.assertIn("develop", pre)
        self.assertIn("privacy scan --staged", pre)

        msg = (REPO_ROOT / ".githooks" / "commit-msg").read_text(encoding="utf-8")
        self.assertIn("T-P", msg)
        self.assertIn("exit 4", msg)

    def test_ck14_reports_hook_problems(self):
        # 端到端：钩子旁路必须出现在 CK-14 的 problems 里，而不只是纯函数层面。
        import json
        import contextlib
        import io

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            shutil.copytree(REPO_ROOT / ".githooks", root / ".githooks")
            shutil.copytree(REPO_ROOT / ".github", root / ".github")
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            for key, value in (("user.email", "a@b"), ("user.name", "a")):
                subprocess.run(["git", "config", key, value], cwd=root, check=True)
            # 必须先有一个提交，否则 HEAD 未出生（rev-parse 直接 128），
            # 那是夹具缺陷而不是本轮要验证的性质。首行用合规格式，
            # 让唯一的问题来自被旁路的钩子。
            (root / "seed.txt").write_text("seed\n", encoding="utf-8")
            subprocess.run(["git", "add", "seed.txt"], cwd=root, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "T-P8-08: seed"],
                           cwd=root, check=True)
            empty = root / "empty-hooks"
            empty.mkdir()
            subprocess.run(["git", "config", "core.hooksPath", str(empty)],
                           cwd=root, check=True)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = release_check.run_release_check(["--json"], root)
            payload = json.loads(out.getvalue())
            joined = " ".join(payload["problems"])
            self.assertIn("core.hooksPath", joined,
                          "CK-14 必须把钩子旁路列为问题（否则 dev check 全绿但钩子已失效）")
            self.assertEqual(4, code)


if __name__ == "__main__":
    unittest.main()
