"""附注 tag 的消息必须过 CK-13（硬约束 3 / D-A-320）。

背景：`privacy.yaml` 的 `metadata_carrier` 把「commit 文本、PR / issue 描述、
代码注释、示例配置、文档、测试夹具」都列为元数据载体。既有闸覆盖文件树
（CK-13）、暂存 index、commit message（D-A-307）、历史提交 message / patch
（D-A-317 / D-A-319），但**附注 tag（annotated tag）的消息自成一个 git object**：

  1. `git log --all` 只遍历 commit，永远看不到 tag object；
  2. `git tag -a` 不触发 pre-commit / pre-merge-commit / commit-msg 任一钩子；
  3. `git push --tags` 会把 tag object 原样上传，无法「先上传再删除」。

于是 `git tag -a v1.0.0 -m "<未脱密内容>"` 后 `dev check` / CK-14 全部判绿，
与 D-A-296…319「扫描面静默盲区」同族。

判据：
  1. 合成仓：附注 tag 消息含未脱密号码 -> 必红且点名 tag；
  2. 干净附注 tag -> 绿色（防误报）；
  3. 轻量 tag 不重复计入（它没有独立消息，指向提交的 message 归 D-A-307）；
  4. 全角数字等值形态同样命中（证明复用 CK-13 归一化视图，非新规则）；
  5. CK-14 端到端：带泄漏附注 tag 的仓 `run_release_check` 输出点名并以 exit 4 结束；
  6. 反死代码自证：`run_release_check` 必须真的调用本闸；
  7. 规则集缺失 -> fail-closed，不得静默跳过；
  8. 真实仓零命中。
"""

from __future__ import annotations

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

# 运行时拼装，避免本测试文件自身被 CK-13 命中（D-A-295 同型）。
PHONE = "1" + "39" + "-" + "1234" + "-" + "5678"
PHONE_DIGITS = "1" + "39" + "1" + "234" + "5678"
FULLWIDTH_PHONE = "".join(chr(ord(ch) + 0xFEE0) for ch in PHONE_DIGITS)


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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da320-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        self._copy_rules()
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "README.md", "contracts/privacy.yaml")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")

    def _copy_rules(self) -> None:
        (self.repo / "contracts").mkdir(parents=True, exist_ok=True)
        shutil.copyfile(
            REPO_ROOT / "contracts" / "privacy.yaml",
            self.repo / "contracts" / "privacy.yaml",
        )

    def _annotated_tag(self, name: str, message: str) -> None:
        done = _git(self.repo, "tag", "-a", name, "-m", message)
        self.assertEqual(done.returncode, 0, f"附注 tag 创建失败: {done.stderr}")

    def _lightweight_tag(self, name: str) -> None:
        done = _git(self.repo, "tag", name)
        self.assertEqual(done.returncode, 0, f"轻量 tag 创建失败: {done.stderr}")


class AnnotatedTagMessageTests(_RepoCase):
    def test_leak_in_annotated_tag_is_red(self):
        self._annotated_tag("v1.0.0", f"发布说明\n联系 {PHONE}\n")
        hits = release_check.historical_tag_message_hits(self.repo)
        self.assertTrue(hits, "附注 tag 消息里的未脱密内容必须被命中")
        self.assertEqual(hits[0][0], "v1.0.0", f"命中必须点名 tag: {hits}")
        problem = release_check.check_historical_tag_messages(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("D-A-320", problem)
        self.assertIn("v1.0.0", problem)

    def test_clean_annotated_tag_is_green(self):
        self._annotated_tag("v1.0.0", "发布说明：无敏感信息\n")
        self.assertEqual(release_check.historical_tag_message_hits(self.repo), [])
        self.assertIsNone(release_check.check_historical_tag_messages(self.repo))

    def test_fullwidth_message_is_normalized(self):
        self._annotated_tag("v1.0.1", f"联系 {FULLWIDTH_PHONE}\n")
        hits = release_check.historical_tag_message_hits(self.repo)
        self.assertTrue(hits, "全角数字与 ASCII 是同一值形态，必须复用 CK-13 归一化视图")

    def test_surface_counts_only_annotated_tags(self):
        """轻量 tag 没有独立消息，不得重复计入；附注 tag 必须全部进入扫描面。"""
        self._annotated_tag("v1.0.0", "第一条\n")
        self._annotated_tag("v1.0.1", "第二条\n")
        self._lightweight_tag("v1.0.2")
        names = [name for name, _ in release_check.annotated_tag_messages(self.repo)]
        self.assertEqual(names, ["v1.0.0", "v1.0.1"])

    def test_lightweight_tag_does_not_relabel_commit_message(self):
        """轻量 tag 指向的提交 message 若含未脱密内容，归 D-A-307 的提交信息闸。

        本闸按 objecttype 过滤，不得把同一内容以「tag 消息」名义重复计入，
        否则命中来源会被误报成 tag（排查方向错误）。
        """
        (self.repo / "notes.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "notes.md")
        done = _git(
            self.repo, "commit", "-q", "--no-verify",
            "-m", f"T-P8-08: 联系 {PHONE}",
        )
        self.assertEqual(done.returncode, 0, f"提交失败: {done.stderr}")
        self._lightweight_tag("v1.0.0")
        self.assertEqual(release_check.annotated_tag_messages(self.repo), [])
        self.assertEqual(release_check.historical_tag_message_hits(self.repo), [])
        self.assertTrue(
            release_check.historical_commit_message_hits(self.repo),
            "同一泄漏仍须由提交信息闸（D-A-307）覆盖",
        )


class FailClosedTests(unittest.TestCase):
    def test_missing_rules_is_reported_not_skipped(self):
        repo = Path(tempfile.mkdtemp(prefix="och-da320-norules-"))
        self.addCleanup(lambda: shutil.rmtree(repo, ignore_errors=True))
        self.assertEqual(_git(repo, "init", "-q").returncode, 0)
        _git(repo, "config", "user.email", "probe@example.invalid")
        _git(repo, "config", "user.name", "probe")
        (repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(repo, "add", "README.md")
        _git(repo, "commit", "-q", "--no-verify", "-m", "T-P8-08: seed")
        self.assertEqual(_git(repo, "tag", "-a", "v1.0.0", "-m", "x").returncode, 0)
        problem = release_check.check_historical_tag_messages(repo)
        self.assertIsNotNone(problem, "规则集缺失必须 fail-closed")
        self.assertIn("CK-13 规则集缺失", problem)


class WiringTests(unittest.TestCase):
    def test_release_check_calls_tag_guard(self):
        source = Path(release_check.__file__).read_text(encoding="utf-8")
        body = source.split("def run_release_check", 1)[1]
        self.assertIn(
            "check_historical_tag_messages(repo)", body,
            "CK-14 必须真的调用附注 tag 消息闸，否则判据只是死代码（D-A-298 同型）",
        )


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_tag_leak(self):
        self._annotated_tag("v1.0.0", f"发布说明\n联系 {PHONE}\n")
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-320", buf.getvalue())


class RealRepositoryTests(unittest.TestCase):
    def test_real_repo_zero_hits(self):
        self.assertEqual(
            release_check.historical_tag_message_hits(REPO_ROOT), [],
            "真实仓的附注 tag 消息必须零命中；命中需重建脱敏后的 tag，不得追加豁免",
        )


if __name__ == "__main__":
    unittest.main()
