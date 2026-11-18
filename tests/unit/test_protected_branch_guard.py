"""禁直推闸必须覆盖 detached HEAD（R69，D-A-302）。

背景：`.githooks/pre-commit` 原先只比较 `git rev-parse --abbrev-ref HEAD` 的字面值
`main` / `develop`。处于 detached HEAD 时该命令返回字面值 `HEAD`，两个受保护分支名
都不匹配，整段判定被跳过；随后 `git checkout develop && git merge --ff-only <sha>`
即可把该提交落到 `develop` 上——**同一份变更落到了受保护分支，而闸门一次都没执行**。

实测取证（`D:/work/toolchain/probe_da302b.sh`，临时仓装同一份 pre-commit）：
  1) develop 直接 commit        -> 被拦
  2) checkout --detach; commit  -> branch=[HEAD]，提交成功
  3) checkout develop; ff-only  -> develop 顶端 == 该提交
修复后同一探针三步全被拦，develop 顶端保持基线。

判据：
  1. 钩子必须显式处理 detached HEAD（含 `HEAD` 比较与拒绝语义）；
  2. detached 提交必红（活体：真跑钩子）；
  3. 正常 feature 分支提交不受影响（防「一刀切禁提交」的过度修复）；
  4. 受保护分支直推仍必红（原行为不得被本次修复破坏）；
  5. 纯函数负向自证：静态检查必须点名缺什么。
"""

from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
HOOK = REPO_ROOT / ".githooks" / "pre-commit"
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import release_check  # noqa: E402

ENV = {
    "PYTHONPATH": f"{REPO_ROOT / 'tools' / 'openchatctl'};D:/work/toolchain/pylib",
    "GIT_AUTHOR_NAME": "a", "GIT_AUTHOR_EMAIL": "a@b",
    "GIT_COMMITTER_NAME": "a", "GIT_COMMITTER_EMAIL": "a@b",
}


class _Repo:
    """临时仓：种子提交走 `core.hooksPath=/dev/null`，之后装真钩子并指向 .githooks。"""

    def __init__(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.git("init", "-q", ".")
        self.git("config", "user.email", "a@b")
        self.git("config", "user.name", "a")
        (self.root / ".githooks").mkdir()
        (self.root / ".githooks" / "pre-commit").write_text(
            HOOK.read_text(encoding="utf-8"), encoding="utf-8")
        (self.root / "contracts").mkdir()
        (self.root / "contracts" / "privacy.yaml").write_text(
            (REPO_ROOT / "contracts" / "privacy.yaml").read_text(encoding="utf-8"),
            encoding="utf-8")
        (self.root / "f.txt").write_text("base\n", encoding="utf-8")
        self.git("add", "-A")
        self.git("-c", "core.hooksPath=/dev/null", "commit", "-q", "-m", "T-P8-08: base")
        self.git("branch", "-M", "develop")
        self.git("config", "core.hooksPath", ".githooks")

    def git(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(["git", *args], cwd=self.root, capture_output=True,
                              env={**ENV, "PATH": __import__("os").environ["PATH"]})

    def commit(self, msg: str) -> tuple[int, str]:
        """返回 (rc, 合并输出)。`git commit` 会把钩子的 exit 4 归一为 1，
        所以判据看「非零 + 未产生提交」，而不是看具体退出码。"""
        (self.root / "f.txt").write_text("change\n", encoding="utf-8")
        self.git("add", "f.txt")
        result = self.git("commit", "-m", msg)
        out = (result.stdout + result.stderr).decode("utf-8", "replace")
        return result.returncode, out

    def head(self) -> str:
        return self.git("rev-parse", "HEAD").stdout.strip().decode()

    def close(self) -> None:
        self._tmp.cleanup()


class ProtectedBranchGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.repo = _Repo()

    def tearDown(self) -> None:
        self.repo.close()

    def test_detached_commit_is_blocked(self):
        self.repo.git("checkout", "-q", "--detach")
        before = self.repo.head()
        rc, out = self.repo.commit("T-P8-08: detached commit")
        self.assertNotEqual(0, rc, "detached HEAD 提交必须被拦（否则可被 ff-only 落到 develop）")
        self.assertIn("detached", out.lower(), "拒绝信息必须点名 detached HEAD")
        self.assertEqual(before, self.repo.head(), "被拦后不得产生提交")

    def test_feature_branch_commit_still_works(self):
        # 防过度修复：正常 feature 分支必须照常可提交。
        self.repo.git("checkout", "-q", "-b", "feature/T-P8-08-x", "develop")
        rc, out = self.repo.commit("T-P8-08: normal work")
        self.assertEqual(0, rc, f"feature 分支提交不得被误拦: {out[-400:]}")

    def test_direct_commit_on_develop_still_blocked(self):
        # 原行为不得被本次修复破坏。
        before = self.repo.head()
        rc, out = self.repo.commit("T-P8-08: direct on develop")
        self.assertNotEqual(0, rc, "develop 直推必须仍然被拦")
        self.assertIn("forbidden", out)
        self.assertEqual(before, self.repo.head(), "被拦后不得产生提交")

    def test_bypass_cannot_reach_develop(self):
        # 端到端：走完三步绕过尝试后，develop 顶端必须仍是基线。
        base = self.repo.git("rev-parse", "develop").stdout.strip()
        self.repo.git("checkout", "-q", "--detach")
        self.repo.commit("T-P8-08: detached")
        self.repo.git("checkout", "-q", "develop")
        tip = self.repo.git("rev-parse", "develop").stdout.strip()
        self.assertEqual(base, tip, "绕过尝试不得改变 develop 顶端")

    def test_static_check_names_the_detached_rule(self):
        # 纯函数负向自证：静态检查必须指出缺什么，不得含糊。
        failure = release_check.check_protected_branch_guard(
            REPO_ROOT, hook_text='branch=$(git rev-parse --abbrev-ref HEAD)\n')
        self.assertIsNotNone(failure, "缺少 detached 判定时必须报红")
        self.assertIn("detached", failure.lower())

    def test_repository_hook_has_the_rule(self):
        self.assertIsNone(release_check.check_protected_branch_guard(REPO_ROOT),
                          "真实仓的 pre-commit 必须已含 detached HEAD 判定")


if __name__ == "__main__":
    unittest.main()
