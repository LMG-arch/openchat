"""禁直推闸必须连 detached HEAD 一起挡，且不得误拦未出生分支（R69 / D-A-302 / D-A-303）。

背景：`.githooks/pre-commit` 曾用 `git rev-parse --abbrev-ref HEAD` 取分支名，
只比较字面值 `main` / `develop`。detached 时该命令返回字面值 `HEAD`，
两个名字都不匹配 —— 整段判定被跳过（D-A-302 实测可绕过）。

修 D-A-302 时只加了 `branch = HEAD` 判定，但 **unborn branch（新鲜仓库、首次提交）
同样返回字面值 HEAD** —— 改用 `symbolic-ref -q --short HEAD`：命名分支（含未出生）
返回分支名，detached 返回空（D-A-303 实测：修复前任何新鲜仓首次提交被永久阻断）。

判据：
  1. 真实仓的 pre-commit 必须通过（symbolic-ref + 空值处理 + 可读原因）；
  2. 只用 abbrev-ref / 只比较 main、develop 的旧形态 -> 必红；
  3. 有 symbolic-ref 但不处理空值 -> 必红（detached 仍可绕过）；
  4. 拒绝信息不提 detached -> 必红（被当误拦）；
  5. 纯函数负向自证：返回值必须点名原因，不得含糊；
  6. `pre-merge-commit` 同口径（合并提交不走 pre-commit，D-A-303 实测）。
"""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import release_check  # noqa: E402


HOOK = REPO_ROOT / ".githooks" / "pre-commit"
MERGE_HOOK = REPO_ROOT / ".githooks" / "pre-merge-commit"


class RealHookTest(unittest.TestCase):
    def test_repository_hook_guards_detached_head(self):
        self.assertIsNone(
            release_check.check_protected_branch_guard(REPO_ROOT),
            "真实仓的 pre-commit 必须拒绝 detached HEAD 提交",
        )

    def test_hook_distinguishes_detached_from_unborn_branch(self):
        text = HOOK.read_text(encoding="utf-8", errors="replace")
        # 活体断言：detached 判定 + unborn 区分 + 可读原因缺一不可。
        self.assertIn("symbolic-ref", text, "unborn 分支与 detached 必须可区分（D-A-303）")
        self.assertIn('-z "$branch"', text)
        self.assertIn("detached", text.lower())
        self.assertIn("ff-only", text.lower(), "拒绝信息必须点出绕过路径，否则被当误拦")

    def test_repository_merge_hook_guards_detached_head(self):
        # 合并提交不走 pre-commit（git >= 2.24 走 pre-merge-commit），必须同样挡。
        self.assertIsNone(
            release_check.check_merge_guard(REPO_ROOT),
            "真实仓的 pre-merge-commit 必须拒绝 detached HEAD 上的合并",
        )
        text = MERGE_HOOK.read_text(encoding="utf-8", errors="replace")
        self.assertIn("symbolic-ref", text)
        self.assertIn('-z "$branch"', text)
        self.assertIn("detached", text.lower())


class PureNegativeTest(unittest.TestCase):
    """纯函数负向自证：不依赖真实仓，直接喂钩子正文。"""

    def test_missing_detached_guard_is_rejected(self):
        # D-A-302 修复前的钩子形态：只看 main/develop 两个字面值。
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
        self.assertIn("symbolic-ref", failure)

    def test_symbolic_ref_without_empty_check_is_rejected(self):
        # 防半截修复：读了 symbolic-ref 却不处理空值，detached 仍然可提交。
        text = "\n".join([
            "#!/bin/sh",
            "branch=$(git symbolic-ref -q --short HEAD)",
            'if [ "$branch" = "develop" ]; then echo "detached"; exit 4; fi',
            "exit 0",
        ])
        failure = release_check.check_protected_branch_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure, "不处理空分支名等于放行 detached，必须判红")
        self.assertIn("-z", failure)

    def test_guard_without_readable_reason_is_rejected(self):
        text = "\n".join([
            "#!/bin/sh",
            'branch=$(git symbolic-ref -q --short HEAD) || branch=""',
            'if [ -z "$branch" ]; then exit 4; fi',
            "exit 0",
        ])
        failure = release_check.check_protected_branch_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure, "拒绝时不说原因等于误拦，必须判红")
        self.assertIn("detached", failure.lower())

    def test_failure_message_names_the_reason(self):
        failure = release_check.check_protected_branch_guard(REPO_ROOT, "#!/bin/sh\nexit 0\n")
        self.assertTrue(failure and len(failure) > 20, f"结论过短，无法定位: {failure!r}")

    def test_missing_merge_guard_is_rejected(self):
        # detached 合并提交不经过 pre-commit：缺 pre-merge-commit 等于放开整条合并路径。
        failure = release_check.check_merge_guard(REPO_ROOT, "#!/bin/sh\nexit 0\n")
        self.assertIsNotNone(failure, "缺 symbolic-ref 判定时必须判红")
        self.assertIn("symbolic-ref", failure)

    def test_merge_guard_without_empty_check_is_rejected(self):
        text = "\n".join([
            "#!/bin/sh",
            "branch=$(git symbolic-ref -q --short HEAD)",
            'if [ "$branch" = "develop" ]; then echo "detached"; exit 4; fi',
            "exit 0",
        ])
        failure = release_check.check_merge_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure, "不处理空分支名等于放行 detached 合并，必须判红")
        self.assertIn("-z", failure)

    def test_merge_guard_without_readable_reason_is_rejected(self):
        text = "\n".join([
            "#!/bin/sh",
            'branch=$(git symbolic-ref -q --short HEAD) || branch=""',
            'if [ -z "$branch" ]; then exit 4; fi',
            "hook_dir=$(CDPATH= cd -- \"$(dirname -- \"$0\")\" && pwd)",
            'exec "$hook_dir/pre-commit"',
        ])
        failure = release_check.check_merge_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure, "拒绝时不说原因等于误拦，必须判红")
        self.assertIn("detached", failure.lower())


if __name__ == "__main__":
    unittest.main()
