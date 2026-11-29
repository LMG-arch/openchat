"""working-tree-encoding 不得让工作区扫描致盲（硬约束 3 / D-A-328）。

背景：attributes 写 `working-tree-encoding=IBM037` 后，对象库与 push 上传的
仍是 UTF-8 原文，`git checkout` 落到工作区的是该编码的字节流（UTF-16 已由 D-A-309/310 用 BOM / NUL 启发式覆盖，EBCDIC 类编码则让 ASCII 数字彻底变形）。CK-13 按字节读
**工作区**，UTF-8 判据在 UTF-16 视图上匹配 0，而 `git show HEAD:<path>` 原文
仍命中。与 D-A-324…327 同族：工作区视图静默失明。

判据：
  1. 盲区自证：工作区扫描命中 0，而 `git show` 的 HEAD blob 命中非 0；
     守卫判红并点名 D-A-328 与具体路径；
  2. 未设置该属性（含仅设置 `text`）时判绿；
  3. CK-14 端到端 exit 4；
  4. 真实仓零命中。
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
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy, release_check  # noqa: E402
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da328-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        empty_cfg = self.repo / "empty.gitconfig"
        empty_cfg.write_text("", encoding="utf-8")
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

    def _commit(self, rel: str, content: str, message: str = "T-P8-08: probe") -> None:
        target = self.repo / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        _git(self.repo, "add", rel)
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", message)
        self.assertEqual(done.returncode, 0, f"提交失败: {done.stderr}")

    def _recheckout(self, rel: str) -> None:
        target = self.repo / rel
        target.unlink()
        done = _git(self.repo, "checkout", "--", rel)
        self.assertEqual(done.returncode, 0, f"重新检出失败: {done.stderr}")


class BlindSpotTests(_RepoCase):
    def test_working_tree_encoding_hides_worktree_scan_but_guard_red(self):
        # 只用 ASCII 载体：IBM037 无法映射 CJK，含中文会让 git 放弃编码转换。
        self._commit("docs/leak.txt", f"contact {PHONE}\n", "T-P8-08: leak")
        self._commit(
            ".gitattributes", "docs/leak.txt working-tree-encoding=IBM037\n",
            "T-P8-08: attr",
        )
        self._recheckout("docs/leak.txt")

        raw = (self.repo / "docs" / "leak.txt").read_bytes()
        self.assertNotIn(PHONE.encode("utf-8"), raw,
                         "盲区自证前提：工作区文件必须是 IBM037 视图，ASCII 数字不再是 UTF-8 字节")
        self.assertEqual(
            privacy.scan_tree(self.repo), [],
            "盲区自证：CK-13 的 UTF-8 判据在 IBM037 工作区视图上匹配 0",
        )
        blob = _git(self.repo, "show", "HEAD:docs/leak.txt")
        self.assertEqual(blob.returncode, 0, blob.stderr)
        self.assertIn(PHONE, blob.stdout, "对象库仍保存原文，push 会上传它")
        rules = privacy.load_rules(self.repo)
        self.assertTrue(privacy.scan_text(blob.stdout, rules),
                        "原文经规则扫描必须命中")

        self.assertEqual(
            release_check.working_tree_encoding_paths(self.repo), ["docs/leak.txt"],
        )
        problem = release_check.check_working_tree_encoding(self.repo)
        self.assertIsNotNone(problem, "设置 working-tree-encoding 必须判红")
        self.assertIn("D-A-328", problem)
        self.assertIn("docs/leak.txt", problem)


class GreenTests(_RepoCase):
    def test_default_repository_is_green(self):
        self.assertEqual(release_check.working_tree_encoding_paths(self.repo), [])
        self.assertIsNone(release_check.check_working_tree_encoding(self.repo))

    def test_plain_text_attribute_is_green(self):
        self._commit(".gitattributes", "README.md text\n", "T-P8-08: text attr")
        self.assertEqual(release_check.working_tree_encoding_paths(self.repo), [])
        self.assertIsNone(release_check.check_working_tree_encoding(self.repo))


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_working_tree_encoding(self):
        self._commit(
            ".gitattributes", "README.md working-tree-encoding=IBM037\n",
            "T-P8-08: attr",
        )
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-328", buf.getvalue())


class RealRepoTests(unittest.TestCase):
    def test_real_repo_has_no_working_tree_encoding(self):
        self.assertEqual(
            release_check.working_tree_encoding_paths(REPO_ROOT), [],
            "真实仓不得设置 working-tree-encoding：工作区视图无法代表上传内容",
        )
        self.assertIsNone(release_check.check_working_tree_encoding(REPO_ROOT))


if __name__ == "__main__":
    unittest.main()
