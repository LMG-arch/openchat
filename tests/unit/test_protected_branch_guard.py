"""禁直推闸必须连 detached HEAD 一起挡（R69 / D-A-302）。

背景：`.githooks/pre-commit` 用 `git rev-parse --abbrev-ref HEAD` 取分支名，
只比较字面值 `main` / `develop`。detached 时该命令返回字面值 `HEAD`，
两个名字都不匹配 —— 整段判定被跳过。

实测（`D:/work/toolchain/probe_da302.sh` + `probe_da302b.sh`，临时仓装同一份钩子）：
  1. 在 develop 直接 commit        -> 被拦（闸门正常工作）
  2. `git checkout --detach`; commit -> branch=[HEAD] -> 提交成功 5396f42
  3. `git checkout develop`; `merge --ff-only 5396f42`
     -> develop 顶端变成 5396f42 —— 同一份变更落到受保护分支，
        而禁直推闸一次都没执行。

判据：
  1. 真实仓的 pre-commit 必须通过（含 detached 判定且说明原因）；
  2. 去掉 detached 判定的钩子正文 -> 必红，并点名 detached / HEAD；
  3. 提到 HEAD 但只做字符串拼接（没有比较）-> 必红（防「凑关键字」）；
  4. 有判定但拒绝信息不可读（不提 detached）-> 必红；
  5. 纯函数负向自证：返回值必须点名原因，不得含糊。
"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import release_check  # noqa: E402


HOOK = REPO_ROOT / ".githooks" / "pre-commit"


class RealHookTest(unittest.TestCase):
    def test_repository_hook_guards_detached_head(self):
        self.assertIsNone(
            release_check.check_protected_branch_guard(REPO_ROOT),
            "真实仓的 pre-commit 必须拒绝 detached HEAD 提交",
        )

    def test_hook_refuses_detached_commits_on_disk(self):
        text = HOOK.read_text(encoding="utf-8", errors="replace")
        # 活体断言：显式的 detached 判定 + 可读原因缺一不可。
        self.assertIn('"HEAD"', text)
        self.assertIn("detached", text.lower())
        self.assertIn("ff-only", text.lower(), "拒绝信息必须点出绕过路径，否则被当误拦")


class PureNegativeTest(unittest.TestCase):
    """纯函数负向自证：不依赖真实仓，直接喂钩子正文。"""

    def test_missing_detached_guard_is_rejected(self):
        # 修复前的钩子形态：只看 main/develop 两个字面值。
        legacy = "\n".join([
            "#!/bin/sh",
            "branch=$(git rev-parse --abbrev-ref HEAD)",
            'if [ "$branch" = "main" ] || [ "$branch" = "develop" ]; then',
            "  exit 4",
            "fi",
            "exit 0",
        ])
        failure = release_check.check_protected_branch_guard(REPO_ROOT, legacy)
        self.assertIsNotNone(failure, "缺 detached 判定时必须判红")
        self.assertIn("detached", failure.lower())

    def test_mentioning_head_without_comparison_is_rejected(self):
        # 防「凑关键字」：出现 HEAD 字样但没有任何比较。
        text = '#!/bin/sh\necho "HEAD is a thing"\nexit 0\n'
        failure = release_check.check_protected_branch_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure)

    def test_guard_without_readable_reason_is_rejected(self):
        text = "\n".join([
            "#!/bin/sh",
            'if [ "$branch" = "HEAD" ]; then exit 4; fi',
            "exit 0",
        ])
        failure = release_check.check_protected_branch_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure, "拒绝时不说原因等于误拦，必须判红")

    def test_failure_message_names_the_reason(self):
        failure = release_check.check_protected_branch_guard(REPO_ROOT, "#!/bin/sh\nexit 0\n")
        self.assertTrue(failure and len(failure) > 20, f"结论过短，无法定位: {failure!r}")


if __name__ == "__main__":
    unittest.main()
