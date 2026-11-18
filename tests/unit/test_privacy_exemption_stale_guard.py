"""豁免「登记了却命不中」必须被第四道闸拦下（手册 12.4 / D-A-298）。

背景：`docs/privacy-exemptions.json` 的每条豁免必须指向一处**真实存在的命中**
（文件 + 规则 + 行号）。文件改动后行号漂移、或敏感内容已被清理，该条目就变成
「指向空气的许可证」：它不再压制任何东西，却仍然出现在清单里让复核人以为
「这里已经评估过、是误报」——评审结论与代码事实脱节。

D-A-297 引入 `stale_exemptions()` 时只做到「报告」，函数没有任何调用方
（死代码，违反工程规则 5），`run_publish_check()` 的 `verdict_ok` 也不看它。
本轮把它接进第四道闸：`stale` 非空即 `ready_for_human_review = False`。

判据：
  1. 行号漂移（内容下移一行）→ 必须被报告为 stale，且 publish check 判 NOT READY；
  2. 内容已删除 → 必须被报告为 stale；
  3. 指针完全正确 → 不得误报（防判据过严把正常豁免全判失效）；
  4. 活体：真实仓当前零 stale（否则第四道闸恒红）。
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
LEAK_FILE = "leak.md"
# 运行时拼装，避免本文件正文出现可被 CK-13 命中的字面量（同 D-A-295）。
SAMPLE = "".join(["联系 ", "136", "8642", "9753", " 结束"])


class _Repo:
    def __init__(self, lines: list[str], exemption_line: int) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        (self.root / "contracts").mkdir(parents=True)
        (self.root / "docs").mkdir(parents=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.root / "contracts" / "privacy.yaml")
        (self.root / LEAK_FILE).write_text("\n".join(lines) + "\n", encoding="utf-8")
        entry = {"file": LEAK_FILE, "rule": PHONE_RULE, "line": exemption_line,
                 "reason": "合成样例（测试夹具）", "expires": "2099-01-01",
                 "reviewer": "openchat-impl-agent"}
        (self.root / "docs" / "privacy-exemptions.json").write_text(
            json.dumps([entry], ensure_ascii=False), encoding="utf-8")
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        subprocess.run(["git", "add", "-A"], cwd=self.root, check=True)
        subprocess.run(
            ["git", "-c", "user.email=a@b", "-c", "user.name=a", "commit", "-qm", "x"],
            cwd=self.root, check=True)

    def close(self) -> None:
        self._tmp.cleanup()


class StaleExemptionTest(unittest.TestCase):
    def setUp(self) -> None:
        self.repos: list[_Repo] = []

    def tearDown(self) -> None:
        for repo in self.repos:
            repo.close()

    def _repo(self, lines: list[str], exemption_line: int) -> _Repo:
        repo = _Repo(lines, exemption_line)
        self.repos.append(repo)
        return repo

    def test_correct_pointer_is_not_stale(self):
        repo = self._repo([SAMPLE], 1)
        self.assertEqual([], privacy.stale_exemptions(repo.root))
        self.assertEqual([], privacy.scan_tree(repo.root))

    def test_line_drift_is_reported_as_stale(self):
        # 内容从第 1 行下移到第 2 行，豁免仍写 1 → 指向空气。
        repo = self._repo(["# header", SAMPLE], 1)
        stale = privacy.stale_exemptions(repo.root)
        self.assertEqual(1, len(stale), "行号漂移必须被报告")
        self.assertIn("leak.md", stale[0])
        self.assertIn(PHONE_RULE, stale[0])

    def test_removed_content_is_reported_as_stale(self):
        repo = self._repo(["# nothing here"], 1)
        self.assertEqual(1, len(privacy.stale_exemptions(repo.root)))

    def test_publish_check_is_not_ready_when_stale(self):
        # 关键：构造「扫描零命中、但豁免指向空气」的仓——这样 `hits` 为空，
        # 若 `verdict_ok` 漏掉 stale，结果就是 ready（绿），本条专测这个盲点。
        import contextlib
        import io

        repo = self._repo(["# nothing here"], 1)
        self.assertEqual([], privacy.scan_tree(repo.root), "前提：扫描必须零命中")
        self.assertEqual(1, len(privacy.stale_exemptions(repo.root)), "前提：必须有一条失效豁免")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = privacy.run_publish_check(["--json"], repo.root)
        payload = json.loads(out.getvalue())
        self.assertEqual(1, len(payload["stale_exemptions"]))
        self.assertFalse(payload["ready_for_human_review"],
                         "失效豁免存在时不得判 ready（否则评审结论与代码事实脱节）")
        self.assertNotEqual(0, code, "失效豁免必须让第四道闸非 0")

    def test_stale_exemptions_has_a_real_caller(self):
        # 反死代码：D-A-297 引入时无调用方，必须已被第四道闸接上。
        import inspect

        source = inspect.getsource(privacy.run_publish_check)
        self.assertIn("stale_exemptions", source,
                      "stale_exemptions() 必须有调用方，否则是死代码")


class LiveStaleTest(unittest.TestCase):
    def test_repo_has_no_stale_exemptions(self):
        self.assertEqual([], privacy.stale_exemptions(REPO_ROOT),
                         "真实仓的每条豁免都必须指向现存的命中，否则第四道闸恒红")


if __name__ == "__main__":
    unittest.main()
