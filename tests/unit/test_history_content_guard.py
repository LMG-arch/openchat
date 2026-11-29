"""历史提交的新增行内容必须过 CK-13（硬约束 3 / D-A-317）。

背景：D-A-305 只查历史里的**禁名文件路径**，D-A-307 只查**提交信息**。
普通文件名（如 `notes.md`）里的未脱密内容从未被任何闸扫描：

  1. CK-13 树扫描只看当前工作区，文件后来被清理 / 删除即零痕迹；
  2. 提交入口钩子可被 `--no-verify` / fast-forward 合并绕过；
  3. 内容进入历史后**不会**因为后续删除而消失（硬约束 3 的「禁止先上传再删除」）。

判据：
  1. 基线之后的新提交里出现手机号 -> 必红且点名提交与文件；
  2. 干净新提交 -> 通过（防过度修复）；
  3. 泄漏后再删除该行 -> 仍然必红（专测「扫历史」而非扫树）；
  4. 基线及更早的历史内容不触发（基线登记语义，已知命中数写在基线文件里）；
  5. 基线文件缺失 -> fail-closed（不得静默跳过）；
  6. 基线提交不存在（浅克隆 / 未 fetch）-> fail-closed；
  7. CK-14 端到端：同一仓有泄漏时 `run_release_check` 输出点名并以 exit 4 结束；
  8. 真实仓：基线文件存在、基线是 HEAD 祖先、基线之后的提交零命中且扫描面非空。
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da317-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        # 规则集是 CK-13 的唯一真相源，临时仓必须带上同一份才能复算。
        rules_src = REPO_ROOT / "contracts" / "privacy.yaml"
        (self.repo / "contracts").mkdir(parents=True, exist_ok=True)
        shutil.copyfile(rules_src, self.repo / "contracts" / "privacy.yaml")
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "README.md", "contracts/privacy.yaml")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        self.baseline = clean_seed_sha(self.repo)

    def _write_baseline(self, sha: str | None = None) -> None:
        path = self.repo / release_check.HISTORY_CONTENT_BASELINE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({
            "baseline_commit": sha or self.baseline,
            "recorded_at": "2026-11-19",
            "known_pre_baseline_hits": 0,
        }), encoding="utf-8")
        # D-A-318：基线值以「首次引入提交」为不可变锚点，夹具必须真实提交它。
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


class PostBaselineContentTests(_RepoCase):
    def test_leak_after_baseline_is_red(self):
        self._write_baseline()
        sha = self._commit("notes/readme.md", f"联系 {PHONE}\n")
        hits = release_check.historical_content_hits(self.repo)
        self.assertTrue(hits, "基线之后的新增行含手机号，历史内容闸必须命中")
        self.assertTrue(any(h[0] == sha[:12] for h in hits), f"命中必须点名提交: {hits}")
        self.assertTrue(any("notes/readme.md" in h[1] for h in hits), f"命中必须点名文件: {hits}")
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("D-A-317", problem)

    def test_clean_commit_passes(self):
        self._write_baseline()
        self._commit("notes/readme.md", "这里只有占位内容。\n")
        self.assertEqual(release_check.historical_content_hits(self.repo), [])
        self.assertIsNone(release_check.check_historical_file_content(self.repo))

    def test_deleting_leaked_line_still_red(self):
        self._write_baseline()
        self._commit("notes/readme.md", f"联系 {PHONE}\n")
        (self.repo / "notes" / "readme.md").write_text("已清理\n", encoding="utf-8")
        _git(self.repo, "add", "notes/readme.md")
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", "T-P8-08: clean up")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertTrue(
            release_check.historical_content_hits(self.repo),
            "泄漏虽已从工作区删除，历史新增行仍在，必须继续判红",
        )

    def test_pre_baseline_content_is_out_of_scope(self):
        # 基线登记语义：既有历史无法整体改写，只做前向零新增复核。
        self._commit("notes/legacy.md", f"历史遗留 {PHONE}\n")
        # D-A-406：显式基线同样要过 seed SHA 卫生。基线文档本身在基线之后提交，
        # 其内容会被历史内容闸扫描；随机 40 位 SHA 约 0.25%/次含手机号形态片段，
        # 会让「基线前泄漏应出圈」的对照判据随机假红。clean_seed_sha 用递增
        # committer date amend HEAD，换来一个基线文档零命中的真实提交。
        legacy_tip = clean_seed_sha(self.repo)
        self._write_baseline(legacy_tip)
        self._commit("notes/readme.md", "干净内容\n")
        self.assertEqual(release_check.historical_content_hits(self.repo), [])


class FailClosedTests(_RepoCase):
    def test_missing_baseline_fails_closed(self):
        self._commit("notes/readme.md", "干净内容\n")
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem, "基线缺失时必须报错，不能静默判绿")
        self.assertIn("基线", problem)

    def test_unknown_baseline_commit_fails_closed(self):
        self._write_baseline("0" * 40)
        self._commit("notes/readme.md", "干净内容\n")
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("不在本仓", problem)

    def test_baseline_file_must_name_a_commit(self):
        self._write_baseline("not-a-sha")
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("baseline_commit", problem)


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_and_names_guard(self):
        self._write_baseline()
        self._commit("notes/readme.md", f"联系 {PHONE}\n")
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-317", buf.getvalue())


class RealRepositoryTests(unittest.TestCase):
    def test_real_repo_baseline_exists_and_is_applied(self):
        baseline = release_check.load_history_content_baseline(REPO_ROOT)
        ancestor = subprocess.run(
            ["git", "merge-base", "--is-ancestor", baseline, "HEAD"],
            cwd=REPO_ROOT, capture_output=True,
        )
        self.assertEqual(ancestor.returncode, 0, "基线提交必须是 HEAD 的祖先")
        self.assertEqual(
            release_check.historical_content_hits(REPO_ROOT), [],
            "基线之后的历史新增行必须零命中；命中需改写历史，不得追加豁免",
        )

    def test_scan_surface_is_non_trivial(self):
        baseline = release_check.load_history_content_baseline(REPO_ROOT)
        out = release_check.git_output(REPO_ROOT, "rev-list", "--all", "--not", baseline)
        self.assertGreaterEqual(
            len([line for line in out.splitlines() if line.strip()]), 1,
            "基线之后至少要有本判据所在的提交，否则扫描面为空、判据形同虚设",
        )


if __name__ == "__main__":
    unittest.main()
