"""合并提交冲突消解引入的新行必须过 CK-13（硬约束 3 / D-A-319）。

背景：`historical_content_hits()`（D-A-317）原先用 `git log -p`，而 git 默认
**不输出合并提交的 diff**。冲突消解（evil merge / 解错冲突）时写入的行不来自
任何父提交，于是：

  1. 它不会出现在父分支的任一提交里，各自提交的历史扫描看不到；
  2. CK-13 树扫描只看当前工作区，文件后来被清理即零痕迹；
  3. 该行永久留在合并提交里，D-A-317 的历史内容闸却判绿。

判据：
  1. 合成仓：冲突消解写入未脱密内容 -> 必红且点名**合并提交**与文件；
  2. 对照：同一仓去掉 `-m` 的 `git log` 看不到该行（证明定向扫描非空转，
     即修复前确实是盲区）；
  3. 纯合并（无冲突、无新内容）-> 绿色（防过度修复）；
  4. CK-14 端到端：带泄漏合并提交的仓 `run_release_check` 输出点名并以 exit 4 结束；
  5. 真实仓：零新增命中，且基线之后的扫描面里确有合并提交（否则 `-m` 形同虚设）。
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

from openchatctl import privacy, release_check  # noqa: E402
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da319-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        # 规则集是 CK-13 的唯一真相源，临时仓必须带上同一份才能复算。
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
        self._write_baseline()

    @staticmethod
    def _baseline_document(sha: str) -> str:
        return json.dumps({
            "baseline_commit": sha,
            "recorded_at": "2026-11-19",
            "known_pre_baseline_hits": 0,
        })

    def _write_baseline(self, sha: str | None = None) -> None:
        path = self.repo / release_check.HISTORY_CONTENT_BASELINE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(self._baseline_document(sha or self.baseline), encoding="utf-8")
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

    def _conflicting_branches(self) -> None:
        """制造 add/add 冲突：两个分支各自新增同一文件且内容不同。"""
        self.assertEqual(_git(self.repo, "checkout", "-q", "-b", "side").returncode, 0)
        self._commit("docs/shared.md", "来自 side 的正文\n")
        self.assertEqual(_git(self.repo, "checkout", "-q", "develop").returncode, 0)
        self._commit("docs/shared.md", "来自 develop 的正文\n")

    def _merge_with_resolution(self, resolution: str) -> str:
        """执行会产生冲突的合并，用给定内容消解并提交合并提交。"""
        merged = _git(self.repo, "merge", "--no-ff", "-m", "T-P8-08: merge side", "side")
        self.assertNotEqual(merged.returncode, 0, "夹具必须真的产生冲突，否则测不到冲突消解")
        target = self.repo / "docs" / "shared.md"
        target.write_text(resolution, encoding="utf-8")
        _git(self.repo, "add", "docs/shared.md")
        done = _git(
            self.repo, "commit", "-q", "--no-verify", "-m", "T-P8-08: resolve merge",
        )
        self.assertEqual(done.returncode, 0, f"合并提交失败: {done.stderr}")
        return _git(self.repo, "rev-parse", "HEAD").stdout.strip()

    def _hits_without_dash_m(self) -> list[str]:
        """复刻修复前的 `git log -p`（无 `-m`）输出，供盲区对照。"""
        out = release_check.git_output(
            self.repo, "log", "--all", "--not", self.baseline,
            "-p", "--unified=0", "--no-color", "--no-ext-diff",
            f"--format={release_check.PATCH_COMMIT_PREFIX}%H",
        )
        return [line for line in out.splitlines() if line.startswith("+")]


class EvilMergeContentTests(_RepoCase):
    def test_fixture_baseline_is_privacy_clean(self):
        """夹具不得把随机 seed SHA 变成手机号误报（D-A-393）。"""
        rules = privacy.load_rules(self.repo)
        document = (self.repo / release_check.HISTORY_CONTENT_BASELINE).read_text(
            encoding="utf-8")
        self.assertEqual(privacy.scan_text(document, rules), [])

    def test_conflict_resolution_leak_is_red_and_names_merge_commit(self):
        self._conflicting_branches()
        merge_sha = self._merge_with_resolution(f"消解后的正文\n联系 {PHONE}\n")
        hits = release_check.historical_content_hits(self.repo)
        self.assertTrue(hits, "冲突消解写入的未脱密内容必须被历史内容闸命中")
        self.assertTrue(
            any(h[0] == merge_sha[:12] for h in hits),
            f"命中必须点名合并提交 {merge_sha[:12]}: {hits}",
        )
        self.assertTrue(
            any("docs/shared.md" in h[1] for h in hits),
            f"命中必须点名文件: {hits}",
        )
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem)

    def test_blind_spot_without_dash_m(self):
        """修复前的 `git log -p` 看不到合并提交 diff——证明本判据非空转。"""
        self._conflicting_branches()
        self._merge_with_resolution(f"消解后的正文\n联系 {PHONE}\n")
        old_view = self._hits_without_dash_m()
        self.assertFalse(
            any(PHONE in line for line in old_view),
            f"无 -m 的 git log 不应看到合并提交新增行（盲区自证）: {old_view}",
        )
        with_m = release_check.historical_content_hits(self.repo)
        self.assertTrue(any(h[2] for h in with_m), "加 -m 后必须命中同一泄漏")

    def test_clean_conflict_resolution_is_green(self):
        self._conflicting_branches()
        self._merge_with_resolution("消解后的正文，无敏感信息\n")
        self.assertEqual(
            release_check.historical_content_hits(self.repo), [],
            "干净冲突消解不得误报",
        )

    def test_clean_merge_without_conflict_is_green(self):
        self.assertEqual(_git(self.repo, "checkout", "-q", "-b", "side").returncode, 0)
        self._commit("docs/side.md", "side 分支的干净内容\n")
        self.assertEqual(_git(self.repo, "checkout", "-q", "develop").returncode, 0)
        self._commit("docs/main.md", "develop 的干净内容\n")
        done = _git(self.repo, "merge", "--no-ff", "-m", "T-P8-08: merge side", "side")
        self.assertEqual(done.returncode, 0, f"纯合并失败: {done.stderr}")
        self.assertEqual(release_check.historical_content_hits(self.repo), [])


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_evil_merge(self):
        self._conflicting_branches()
        self._merge_with_resolution(f"消解后的正文\n联系 {PHONE}\n")
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-317", buf.getvalue())


class RealRepositoryTests(unittest.TestCase):
    def test_real_repo_zero_hits(self):
        self.assertEqual(
            release_check.historical_content_hits(REPO_ROOT), [],
            "基线之后的历史新增行（含合并提交）必须零命中；命中需改写历史，不得追加豁免",
        )

    def test_scan_surface_contains_merge_commits(self):
        baseline = release_check.load_history_content_baseline(REPO_ROOT)
        merges = release_check.git_output(
            REPO_ROOT, "rev-list", "--all", "--not", baseline, "--merges",
        )
        self.assertTrue(
            [line for line in merges.splitlines() if line.strip()],
            "基线之后的扫描面必须包含合并提交，否则 `-m` 无被测对象、判据形同虚设",
        )


if __name__ == "__main__":
    unittest.main()
