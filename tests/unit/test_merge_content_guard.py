"""合并提交也必须过内容闸（硬约束 3 / CK-13 / D-A-304）。

背景：D-A-299 把 CK-13 扫描与密钥文件名闸接到了 `pre-commit`，但 **`git merge`
从不运行 `pre-commit`**（git >= 2.24 的合并提交走 `pre-merge-commit`）。当时的
`pre-merge-commit` 只判 detached HEAD，于是存在这条路径：

  1. 某分支用 `--no-verify` 提交 `.env` 或密钥样内容（钩子被跳过）；
  2. 在 develop 上 `git merge --no-ff` 该分支 —— 合并钩子判 detached 通过后直接放行；
  3. 未脱密内容进入 develop 历史，文件名闸与 CK-13 一次都没执行。

实测（`D:/work/toolchain/probe_da304.sh`）：修复前 merge rc=0、develop 树里出现
`.env`；修复后同一探针被拦、develop 顶端不变。

判据：
  1. 真实仓的 pre-merge-commit 必须把内容闸委托给 pre-commit；
  2. 只判 detached、不委托的钩子正文 -> 必红；
  3. 行为：正常合并放行（防过度修复）；
  4. 行为：合并带入 `.env` 必拦，且 develop 顶端不变；
  5. 行为：合并带入密钥样内容必拦，且 develop 顶端不变。
"""

from __future__ import annotations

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

MERGE_HOOK = REPO_ROOT / ".githooks" / "pre-merge-commit"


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


class MergeContentBehaviourTest(unittest.TestCase):
    """在临时仓里装真实钩子，走真实的 merge 路径。"""

    def setUp(self):
        self.repo = Path(tempfile.mkdtemp(prefix="och-da304-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        _git(self.repo, "init", "-q")
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        _git(self.repo, "config", "core.hooksPath", str(REPO_ROOT / ".githooks"))
        # CK-13 扫描需要共享规则集；只复制契约文件，不改源仓。
        (self.repo / "contracts").mkdir()
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "README.md")
        seed = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seed.returncode, 0, f"seed 提交失败: {seed.stderr}")
        # develop 指向 seed 提交；不在受保护分支上直接提交。
        _git(self.repo, "branch", "-m", "develop")

    def _make_branch_with(self, name: str, path: str, content: str) -> None:
        self.assertEqual(_git(self.repo, "switch", "-q", "-c", name).returncode, 0)
        (self.repo / path).write_text(content, encoding="utf-8")
        _git(self.repo, "add", path)
        # --no-verify 模拟「钩子被绕过后才存在的分支」；合并时内容闸必须补上。
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", f"bad: add {path}")
        self.assertEqual(done.returncode, 0, f"预置提交失败: {done.stderr}")
        self.assertEqual(_git(self.repo, "switch", "-q", "develop").returncode, 0)

    def _develop_head(self) -> str:
        return _git(self.repo, "rev-parse", "HEAD").stdout.strip()

    def test_clean_merge_is_allowed(self):
        self._make_branch_with("feature/clean", "clean.txt", "hello\n")
        before = self._develop_head()
        merged = _git(self.repo, "merge", "--no-ff", "-q", "feature/clean",
                      "-m", "Merge branch 'feature/clean' into develop")
        self.assertEqual(merged.returncode, 0, f"合规合并被误拦: {merged.stderr}")
        self.assertNotEqual(self._develop_head(), before)
        self.assertTrue((self.repo / "clean.txt").is_file())

    def test_merge_carrying_env_file_is_blocked(self):
        self._make_branch_with("feature/leaky-env", ".env", "API_KEY=placeholder\n")
        before = self._develop_head()
        merged = _git(self.repo, "merge", "--no-ff", "-q", "feature/leaky-env",
                      "-m", "Merge branch 'feature/leaky-env' into develop")
        self.assertNotEqual(merged.returncode, 0, "合并带入 .env 必须被拦（CK-13）")
        self.assertIn(".env", merged.stderr + merged.stdout)
        self.assertEqual(self._develop_head(), before, "被拦的合并不得推进 develop")
        # 合并失败时 git 可能把内容留在工作区 / 索引（MERGE_HEAD 未清），
        # 关键判据是「没有进入 HEAD 的树与历史」——工作区残留不等于已提交。
        tree = _git(self.repo, "ls-tree", "--name-only", "HEAD").stdout
        self.assertNotIn(".env", tree.splitlines(), "合并结果不得进入 develop 历史")

    def test_merge_carrying_secret_content_is_blocked(self):
        # 样本必须运行时拼装：写成字面量会让本测试文件自身被 CK-13 命中，
        # 判据变成未脱敏内容（D-A-295 已踩过一次，见自证用例）。
        secret = "api_" + 'key = "' + "s" * 32 + '"\n'
        self._make_branch_with("feature/leaky-md", "notes.md", secret)
        before = self._develop_head()
        merged = _git(self.repo, "merge", "--no-ff", "-q", "feature/leaky-md",
                      "-m", "Merge branch 'feature/leaky-md' into develop")
        self.assertNotEqual(merged.returncode, 0, "合并带入密钥样内容必须被拦（CK-13）")
        self.assertEqual(self._develop_head(), before, "被拦的合并不得推进 develop")


class StaticGuardTest(unittest.TestCase):
    def test_repository_merge_hook_delegates_content_gate(self):
        self.assertIsNone(
            release_check.check_merge_guard(REPO_ROOT),
            "真实仓的 pre-merge-commit 必须把内容闸委托给 pre-commit",
        )
        text = MERGE_HOOK.read_text(encoding="utf-8", errors="replace")
        self.assertIn("pre-commit", text)
        self.assertIn("privacy", (REPO_ROOT / ".githooks" / "pre-commit")
                      .read_text(encoding="utf-8", errors="replace").lower())

    def test_detached_only_merge_hook_is_rejected(self):
        # D-A-303 修复前的形态：挡住 detached，但合并内容无人扫描。
        text = "\n".join([
            "#!/bin/sh",
            'branch=$(git symbolic-ref -q --short HEAD) || branch=""',
            'if [ -z "$branch" ]; then echo "detached"; exit 4; fi',
            "exit 0",
        ])
        failure = release_check.check_merge_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure, "不委托内容闸的合并钩子必须判红")
        self.assertIn("pre-commit", failure)
        self.assertIn("CK-13", failure)

    def test_probe_samples_are_not_literal_on_disk(self):
        # 自证：本文件正文不得出现任何可被 CK-13 命中的完整样本，否则判据自身
        # 就是未脱敏内容，`privacy publish check` 会由绿转红（D-A-295 教训）。
        source = Path(__file__).read_text(encoding="utf-8")
        hits = privacy.scan_text(source, privacy.load_rules(REPO_ROOT))
        self.assertEqual(
            [], hits,
            f"本测试文件正文出现可被 CK-13 命中的字面量（{hits}）；样本必须运行时拼装",
        )


if __name__ == "__main__":
    unittest.main()
