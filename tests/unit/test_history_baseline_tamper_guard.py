"""历史内容基线不得后移（D-A-318）。

D-A-317 用 `docs/privacy-history-content-baseline.json` 的 `baseline_commit`
划定 CK-14 历史内容扫描面。原实现只校验该值是合法 SHA 且在本仓存在：
把它改成更靠后的提交（极端情况改成 `HEAD`）即可把扫描面缩到零，历史泄漏
全部回到「未检查但判绿」。基线文件本身也参与扫描，改它不触发任何闸。

本判据把基线锚定在**首次引入提交**里记录的值（不可变历史），并要求基线
是 `HEAD` 的祖先：

  1. 未篡改 -> 通过（防过度修复）；
  2. 后移基线 -> 必红且点名 D-A-318；
  3. 删除后重加并写新值 -> 必红；
  4. 基线不是 HEAD 祖先 -> 必红；
  5. 有基线文件但没有引入记录 -> fail-closed；
  6. 真实仓的引入锚点与当前值一致；
  7. CK-14 端到端：篡改时 exit 4 且输出点名；
  8. 合法结构校验仍是纯函数。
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da318-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        rules_src = REPO_ROOT / "contracts" / "privacy.yaml"
        (self.repo / "contracts").mkdir(parents=True, exist_ok=True)
        shutil.copyfile(rules_src, self.repo / "contracts" / "privacy.yaml")
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "README.md", "contracts/privacy.yaml")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        self.seed = clean_seed_sha(self.repo)

    def _commit(self, rel: str, content: str, message: str = "T-P8-08: probe") -> str:
        target = self.repo / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        _git(self.repo, "add", rel)
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", message)
        self.assertEqual(done.returncode, 0, f"提交失败: {done.stderr}")
        return _git(self.repo, "rev-parse", "HEAD").stdout.strip()

    def _write_baseline(self, sha: str, commit: bool = True) -> None:
        path = self.repo / release_check.HISTORY_CONTENT_BASELINE
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({
            "baseline_commit": sha,
            "recorded_at": "2026-11-19",
            "known_pre_baseline_hits": 0,
        }), encoding="utf-8")
        if commit:
            _git(self.repo, "add", path.relative_to(self.repo).as_posix())
            done = _git(self.repo, "commit", "-q", "--no-verify", "-m",
                        "T-P8-08: record baseline")
            self.assertEqual(done.returncode, 0, f"基线提交失败: {done.stderr}")


class BaselineTamperTests(_RepoCase):
    def test_untampered_baseline_passes(self):
        self._write_baseline(self.seed)
        self._commit("notes/readme.md", "干净内容\n")
        self.assertEqual(release_check.load_history_content_baseline(self.repo), self.seed)
        self.assertIsNone(release_check.check_historical_file_content(self.repo))

    def test_forward_shifted_baseline_is_red(self):
        self._write_baseline(self.seed)
        leak = self._commit("notes/readme.md", f"联系 {PHONE}\n")
        self._write_baseline(leak)  # 把基线后移到泄漏提交（泄漏因此「出圈」）
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem, "后移基线必须判红，否则扫描面可被缩到零")
        self.assertIn("D-A-318", problem)
        self.assertIn("后移", problem)

    def test_delete_and_readd_baseline_is_red(self):
        self._write_baseline(self.seed)
        leak = self._commit("notes/readme.md", f"联系 {PHONE}\n")
        path = self.repo / release_check.HISTORY_CONTENT_BASELINE
        _git(self.repo, "rm", "-q", path.relative_to(self.repo).as_posix())
        done = _git(self.repo, "commit", "-q", "--no-verify", "-m", "T-P8-08: drop baseline")
        self.assertEqual(done.returncode, 0, done.stderr)
        self._write_baseline(leak)  # 重加并写新值：引入锚点仍是第一次的 seed
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem, "删除后重加基线必须仍与首次引入锚点比对")
        self.assertIn("D-A-318", problem)

    def test_non_ancestor_baseline_is_red(self):
        # 侧分支上的提交：存在、可解析，但不在当前 HEAD 历史上。
        _git(self.repo, "checkout", "-q", "-b", "side")
        side = self._commit("side.md", "side\n", "T-P8-08: side commit")
        _git(self.repo, "checkout", "-q", "develop")
        self._write_baseline(side)  # 引入提交记录侧分支值（锚点一致）
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem, "基线不是 HEAD 祖先时必须判红")
        self.assertIn("D-A-318", problem)
        self.assertIn("祖先", problem)

    def test_baseline_without_introduction_record_fails_closed(self):
        self._write_baseline(self.seed, commit=False)  # 只落盘、不提交
        problem = release_check.check_historical_file_content(self.repo)
        self.assertIsNotNone(problem)
        self.assertIn("引入记录", problem)


class Ck14EndToEndTests(_RepoCase):
    def test_run_release_check_exits_4_on_tamper(self):
        self._write_baseline(self.seed)
        leak = self._commit("notes/readme.md", f"联系 {PHONE}\n")
        self._write_baseline(leak)
        buf = StringIO()
        with redirect_stdout(buf):
            code = release_check.run_release_check([], root=self.repo)
        self.assertEqual(code, 4)
        self.assertIn("D-A-318", buf.getvalue())


class PureFunctionTests(unittest.TestCase):
    def test_parse_baseline_commit_accepts_valid_sha(self):
        sha = "a" * 40
        self.assertEqual(
            release_check._parse_baseline_commit(json.dumps({"baseline_commit": sha}), "x"),
            sha,
        )

    def test_parse_baseline_commit_rejects_bad_forms(self):
        for payload in ("not json", "[]", "{}", json.dumps({"baseline_commit": "abc"})):
            with self.assertRaises(ValueError, msg=payload):
                release_check._parse_baseline_commit(payload, "probe")


class RealRepositoryTests(unittest.TestCase):
    def test_real_repo_anchor_matches_current_value(self):
        introducing, anchored = release_check.baseline_introduction(REPO_ROOT)
        self.assertRegex(introducing, r"^[0-9a-f]{40}$")
        current = release_check.load_history_content_baseline(REPO_ROOT)
        self.assertEqual(current, anchored, "真实仓基线必须等于引入提交登记值")
        ancestor = subprocess.run(
            ["git", "merge-base", "--is-ancestor", current, "HEAD"],
            cwd=REPO_ROOT, capture_output=True,
        )
        self.assertEqual(ancestor.returncode, 0, "真实仓基线必须是 HEAD 的祖先")


if __name__ == "__main__":
    unittest.main()
