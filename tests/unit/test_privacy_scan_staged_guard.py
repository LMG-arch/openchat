"""CK-13 必须在**提交动作**上拦下暂存区的未脱密内容（硬约束 3 / R65，D-A-299）。

背景：`.githooks/pre-commit` 原先只做两件事——禁直推 main/develop、禁暂存
`*.pem` / `*.env` 等**文件名**。提交内容的脱敏检查只存在于 `dev check`（CK-13 全仓扫描），
而 `dev check` 是**事后**动作：泄漏已经进入历史，而历史不可抹除（R65 明文禁止「先传再删」）。

实测取证（`D:/work/toolchain/probe_da299c.py`，临时仓装同一份钩子）：
暂存一个含合成号形的 `.md` 文件 → `git commit` **rc=0，提交成功**。

本轮的修复面：
- `staged_files()` / `staged_text()` / `scan_staged()`：扫 **index** 内容（`git show :<path>`），
  不是工作区文件——提交进去什么就扫什么；
- `privacy scan --staged`：命中即 exit 4；
- `.githooks/pre-commit` 第 3 道闸：调用上述扫描，**工具不可用即 fail-closed exit 4**。

判据：
  1. 暂存内容命中 → 必须红（exit 4），且点名文件与行号；
  2. **工作区已清理但 index 仍是旧内容** → 必须仍然红（专测「扫 index 而非工作区」）；
  3. 未暂存文件不进扫描面（提交内容之外不误判）；
  4. 行级豁免对暂存扫描同样生效（口径不漂移）；
  5. 反软化：钩子脚本必须真的调用 `privacy scan --staged`，且工具缺失时 exit 4。
"""

from __future__ import annotations

import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy  # noqa: E402

PHONE_RULE = "手机号"
# 运行时拼装：本文件正文不得出现可被 CK-13 命中的字面量（同 D-A-295）。
SAMPLE = "".join(["联系 ", "177", "3344", "5566", " 结束"])
CLEAN = "openchat persistence notes, nothing sensitive here"


class _Repo:
    def __init__(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        (self.root / "contracts").mkdir(parents=True)
        (self.root / "docs").mkdir(parents=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.root / "contracts" / "privacy.yaml")
        self._git("init", "-q")
        self._git("config", "user.email", "a@b")
        self._git("config", "user.name", "a")

    def _git(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(["git", *args], cwd=self.root, check=True,
                              capture_output=True)

    def write(self, name: str, text: str) -> None:
        (self.root / name).write_text(text + "\n", encoding="utf-8")

    def stage(self, name: str) -> None:
        self._git("add", name)

    def write_exemptions(self, entries: list[dict]) -> None:
        (self.root / "docs" / "privacy-exemptions.json").write_text(
            json.dumps(entries, ensure_ascii=False), encoding="utf-8")

    def close(self) -> None:
        self._tmp.cleanup()


class StagedScanTest(unittest.TestCase):
    def setUp(self) -> None:
        self.repo = _Repo()

    def tearDown(self) -> None:
        self.repo.close()

    def test_staged_hit_fails_the_gate(self):
        self.repo.write("leak.md", SAMPLE)
        self.repo.stage("leak.md")
        files, hits = privacy.scan_staged(self.repo.root)
        self.assertEqual(1, files)
        self.assertEqual(1, len(hits))
        self.assertEqual(("leak.md", PHONE_RULE, 1), hits[0][:3])
        self.assertEqual(4, privacy.run_scan(["--staged"], self.repo.root))

    def test_index_content_is_scanned_not_the_working_tree(self):
        # 关键盲点：暂存后把工作区改干净，提交进去的仍是旧内容。
        self.repo.write("leak.md", SAMPLE)
        self.repo.stage("leak.md")
        self.repo.write("leak.md", CLEAN)
        _files, hits = privacy.scan_staged(self.repo.root)
        self.assertEqual(1, len(hits), "必须扫 index 内容；扫工作区会漏掉这次提交的泄漏")
        self.assertEqual(4, privacy.run_scan(["--staged"], self.repo.root))

    def test_unstaged_file_is_out_of_scope(self):
        self.repo.write("leak.md", SAMPLE)  # 未 git add
        self.repo.write("ok.md", CLEAN)
        self.repo.stage("ok.md")
        files, hits = privacy.scan_staged(self.repo.root)
        self.assertEqual(1, files)
        self.assertEqual([], hits)
        self.assertEqual(0, privacy.run_scan(["--staged"], self.repo.root))

    def test_clean_staged_content_passes(self):
        self.repo.write("ok.md", CLEAN)
        self.repo.stage("ok.md")
        self.assertEqual([], privacy.scan_staged(self.repo.root)[1])
        self.assertEqual(0, privacy.run_scan(["--staged"], self.repo.root))

    def test_line_exemption_applies_to_staged_scan_too(self):
        # 与全仓扫描共用同一豁免键，口径不得各自漂移。
        self.repo.write("leak.md", SAMPLE)
        self.repo.write_exemptions([{
            "file": "leak.md", "rule": PHONE_RULE, "line": 1,
            "reason": "合成样例（测试夹具）", "expires": "2099-01-01",
            "reviewer": "openchat-impl-agent"}])
        self.repo.stage("leak.md")
        self.repo.stage("docs/privacy-exemptions.json")
        self.assertEqual([], privacy.scan_staged(self.repo.root)[1])
        self.assertEqual(0, privacy.run_scan(["--staged"], self.repo.root))

    def test_staged_scan_excludes_deleted_files(self):
        # 删除的文件不在 index 里，不应被当成 0 行内容去扫或崩掉。
        self.repo.write("drop.md", CLEAN)
        self.repo.stage("drop.md")
        self.repo._git("commit", "-qm", "init: seed")
        self.repo._git("rm", "-q", "drop.md")
        files, hits = privacy.scan_staged(self.repo.root)
        self.assertEqual(0, files)
        self.assertEqual([], hits)


class PreCommitHookWiringTest(unittest.TestCase):
    HOOK = REPO_ROOT / ".githooks" / "pre-commit"

    def setUp(self) -> None:
        self.text = self.HOOK.read_text(encoding="utf-8")

    def test_hook_calls_the_staged_scan(self):
        self.assertIn("privacy scan --staged", self.text,
                      "pre-commit 必须调用 staged 扫描，否则提交前无内容闸")

    def test_hook_is_fail_closed_when_scanner_is_missing(self):
        # 反软化：不允许出现「找不到 python 就跳过」的软通道（R67 禁止全局关闭扫描）。
        head, _, tail = self.text.partition("for cand in")
        self.assertTrue(head, "钩子应包含解释器探测段")
        self.assertIn("export PYTHONPATH", head)
        self.assertIn("exit 4", tail.split("privacy scan --staged")[0],
                      "解释器缺失时必须 exit 4（fail-closed），不得静默放行")

    def test_hook_keeps_the_earlier_guards(self):
        # 新闸不得挤掉既有两道：禁直推 main/develop、禁暂存密钥/运行时文件。
        self.assertIn('branch=', self.text)
        self.assertIn("*.pem", self.text)
        self.assertIn("*.env", self.text)

    def test_hook_parses_as_shell(self):
        shell = shutil.which("sh")
        if not shell:  # pragma: no cover - Windows 上 sh 可能缺失
            self.skipTest("no sh available")
        result = subprocess.run([shell, "-n", str(self.HOOK)], capture_output=True)
        self.assertEqual(0, result.returncode, result.stderr.decode("utf-8", "replace"))


if __name__ == "__main__":
    unittest.main()
