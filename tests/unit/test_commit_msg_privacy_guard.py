"""提交信息内容必须过 CK-13（D-A-307）。

`contracts/privacy.yaml` 的 classification 第 7 类 `metadata_carrier` 明文把
「commit 文本」列为 `allowed: redacted_only`，但四道闸此前都只扫**文件**：
`scan_tree`（工作区）、`scan_staged`（index）、`commit-msg` 钩子只校验首行 T 编号、
CK-14 历史判据只查路径名（D-A-305）与首行格式（R70）。提交信息正文里的手机号形 /
密钥形赋值可直接进入历史而无人察觉（实测：现有钩子下含合成号的正文 commit rc=0）。

判据：
  1. 历史提交信息命中必须被 CK-14 抓到并实名到提交；干净历史通过；
  2. `privacy scan --message` 命中 exit 4、干净 exit 0、缺文件 fail-closed；
  3. 钩子端到端：含命中的提交必须被拒且**不产生提交**；
  4. 干净提交照常通过（防过度修复）；
  5. 静态判据能识别「内容闸被摘掉」与「内容闸排在合并豁免之后」；
  6. 真实仓历史零命中（规则集本身对提交文本不产生误报）；
  7. 探针样本不得以字面量落盘（D-A-295 / D-A-304 自伤教训）。
"""

from __future__ import annotations

import contextlib
import json
import io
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


def _sample_hit() -> str:
    """运行时拼装，避免本文件自身被 CK-13 命中（D-A-295 同型自伤）。"""
    return "1" + "38" + "0013" + "8000"


def _sample_key_assignment() -> str:
    key = "api" + "_key"
    return f"{key} = '{'A' * 24}'"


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
    """构造一个 CK-14 除被测条件外全部合规的仓（同 D-A-306 夹具口径）。"""

    def setUp(self):
        self.repo = Path(tempfile.mkdtemp(prefix="och-da307-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        shutil.copytree(REPO_ROOT / ".githooks", self.repo / ".githooks")
        (self.repo / "contracts").mkdir()
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")
        (self.repo / ".github").mkdir()
        shutil.copy(REPO_ROOT / ".github" / "PULL_REQUEST_TEMPLATE.md",
                    self.repo / ".github" / "PULL_REQUEST_TEMPLATE.md")
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        _git(self.repo, "add", "-A")
        for hook in ("pre-commit", "commit-msg", "pre-merge-commit"):
            _git(self.repo, "update-index", "--chmod=+x", f".githooks/{hook}")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        # 后续提交走 feature 分支：develop 直推由 pre-commit 拒绝（CK-14），
        # 不在本判据的验证面上。
        self.assertEqual(
            _git(self.repo, "checkout", "-q", "-b", "feature/T-P8-08-probe").returncode, 0
        )
        _git(self.repo, "config", "core.hooksPath", ".githooks")

    def _stage(self, name: str = "b.txt") -> None:
        (self.repo / name).write_text("x\n", encoding="utf-8")
        _git(self.repo, "add", name)

    def _commit(self, subject: str, body: str | None, *extra: str):
        args = ["commit", "-q", "-m", subject]
        if body is not None:
            args += ["-m", body]
        return _git(self.repo, *args, *extra)

    def _run_ck14(self) -> tuple[int, str]:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = release_check.run_release_check([], self.repo)
        return rc, buf.getvalue()


class HistoricalMessageTest(_RepoCase):
    def _write_baseline(self) -> None:
        """D-A-317：CK-14 新增历史内容闸，干净仓夹具须登记基线后才算「干净」。"""
        path = self.repo / release_check.HISTORY_CONTENT_BASELINE
        path.parent.mkdir(parents=True, exist_ok=True)
        sha = _git(self.repo, "rev-parse", "HEAD").stdout.strip()
        path.write_text(json.dumps({"baseline_commit": sha, "recorded_at": "2026-11-19",
                                    "known_pre_baseline_hits": 0}), encoding="utf-8")
        _git(self.repo, "add", path.relative_to(self.repo).as_posix())
        done = _git(self.repo, "commit", "-q", "--no-verify",
                    "-m", "T-P8-08: record history baseline")
        self.assertEqual(done.returncode, 0, done.stderr)

    def test_clean_history_passes(self):
        self._write_baseline()
        self.assertEqual(release_check.historical_commit_message_hits(self.repo), [])
        self.assertIsNone(release_check.check_historical_commit_messages(self.repo))
        rc, out = self._run_ck14()
        self.assertEqual(rc, 0, f"干净仓不应报红: {out}")

    def test_leaky_history_is_caught_and_attributed(self):
        # --no-verify 绕过全部本地钩子，模拟 D-A-305 的「入口可被绕过」。
        self._stage()
        committed = self._commit("T-P8-08: probe", f"contact {_sample_hit()}", "--no-verify")
        self.assertEqual(committed.returncode, 0, committed.stderr)
        sha = _git(self.repo, "rev-parse", "--short=12", "HEAD").stdout.strip()

        hits = release_check.historical_commit_message_hits(self.repo)
        self.assertTrue(hits, "历史提交信息命中未被发现")
        self.assertEqual(hits[0][0], sha)
        failure = release_check.check_historical_commit_messages(self.repo)
        self.assertIsNotNone(failure)
        self.assertIn(sha, failure)
        self.assertIn("元数据载体", failure)

    def test_ck14_fails_on_leaky_history(self):
        self._stage()
        self._commit("T-P8-08: probe", f"token-ish {_sample_key_assignment()}", "--no-verify")
        rc, out = self._run_ck14()
        self.assertEqual(rc, release_check.EXIT_CHECK_FAILED, out)
        self.assertIn("历史提交信息", out)

    def test_real_repository_history_is_clean(self):
        self.assertEqual(
            release_check.historical_commit_message_hits(REPO_ROOT), [],
            "真实仓历史提交信息出现命中：规则误报或确有泄漏，需先核查再合并",
        )


class HookEndToEndTest(_RepoCase):
    def test_hook_rejects_leaky_message_and_creates_no_commit(self):
        self._stage()
        self._commit("T-P8-08: seed2", None, "--no-verify")
        before = _git(self.repo, "rev-parse", "HEAD").stdout.strip()
        self._stage("c.txt")

        blocked = self._commit("T-P8-08: second", f"contact {_sample_hit()}")
        self.assertNotEqual(blocked.returncode, 0, "含未脱密内容的提交信息未被拦下")
        self.assertIn("CK-13", blocked.stderr)
        after = _git(self.repo, "rev-parse", "HEAD").stdout.strip()
        self.assertEqual(before, after, "被拒的提交不得产生任何提交对象")

    def test_hook_allows_clean_message(self):
        (self.repo / "b.txt").write_text("x\n", encoding="utf-8")
        _git(self.repo, "add", "b.txt")
        ok = self._commit("T-P8-08: second", "desc uses <REDACTED> placeholders only")
        self.assertEqual(ok.returncode, 0, ok.stderr)

    def test_merge_message_is_not_exempt_from_content_gate(self):
        text = (self.repo / ".githooks" / "commit-msg").read_text(encoding="utf-8")
        gate = text.find("privacy scan --message")
        merge = text.find("Merge\\ *")
        self.assertNotEqual(gate, -1, "commit-msg 缺少内容闸")
        if merge != -1:
            self.assertLess(gate, merge, "内容闸不得排在合并豁免之后")


class ScannerCliTest(_RepoCase):
    def _msg(self, text: str) -> Path:
        path = self.repo / "MSG.txt"
        path.write_text(text, encoding="utf-8")
        return path

    def test_message_cli_fails_on_hit(self):
        path = self._msg(f"T-P8-08: probe\n\ncontact {_sample_hit()}\n")
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = privacy.run_scan(["--message", str(path)], self.repo)
        self.assertEqual(rc, privacy.EXIT_CHECK_FAILED)
        self.assertIn("FAILED", buf.getvalue())
        self.assertIn(_sample_hit(), buf.getvalue())

    def test_message_cli_passes_clean(self):
        path = self._msg("T-P8-08: probe\n\nno real values here\n")
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = privacy.run_scan(["--message", str(path)], self.repo)
        self.assertEqual(rc, 0, buf.getvalue())

    def test_missing_message_file_is_fail_closed(self):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = privacy.run_scan(["--message", str(self.repo / "absent.txt")], self.repo)
        self.assertEqual(rc, privacy.EXIT_CHECK_FAILED)

    def test_missing_message_argument_is_fail_closed(self):
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            rc = privacy.run_scan(["--message"], self.repo)
        self.assertEqual(rc, privacy.EXIT_CHECK_FAILED)


class StaticGuardTest(unittest.TestCase):
    def test_real_hook_passes(self):
        self.assertIsNone(release_check.check_commit_msg_guard(REPO_ROOT))

    def test_gate_removed_is_caught(self):
        text = "#!/bin/sh\n# commit-msg: only R70 format check\nexit 0\n"
        failure = release_check.check_commit_msg_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure)
        self.assertIn("metadata_carrier", failure)

    def test_gate_placed_after_merge_exemption_is_caught(self):
        text = (
            "#!/bin/sh\n"
            'case "$first" in\n'
            "  Merge\\ *) exit 0 ;;\n"
            "esac\n"
            '"$py" -m openchatctl privacy scan --message "$msgfile" || exit 4\n'
        )
        failure = release_check.check_commit_msg_guard(REPO_ROOT, text)
        self.assertIsNotNone(failure)
        self.assertIn("合并豁免", failure)

    def test_probe_samples_are_not_literal_on_disk(self):
        source = Path(__file__).read_text(encoding="utf-8")
        rules = privacy.load_rules(REPO_ROOT)
        self.assertEqual(
            privacy.scan_text(source, rules), [],
            "本测试文件自身被 CK-13 命中：样本必须运行时拼装",
        )


if __name__ == "__main__":
    unittest.main()
