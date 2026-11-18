"""CK-13 豁免的生效范围必须精确到行（手册 12.4 / R67，D-A-297）。

背景：`docs/privacy-exemptions.json` 的豁免键此前是 (文件, 规则)——同一文件里
只要为某条规则登记过一次，该文件里这条规则的所有命中都被放行，包括事后新增的。
手册 12.4 明确要求「生效范围与有效期：精确到文件 / 行 / 规则，禁止整目录或全仓豁免」。

实测取证（先测后施工，`D:/work/toolchain/probe_da297_mut.py`）：
在已登记「手机号」豁免的测试文件末尾追加一处新的合成号形命中——
- 旧实现（按 文件+规则 放行）：scan_tree 0 命中、run_scan exit 0（缺口成立）；
- 本实现（按 文件+规则+行号 放行）：scan_tree 1 命中、run_scan exit 4。

后果：一条历史豁免会让整个文件在该规则类别上永久免检，新增泄漏被静默放行，
而门禁记录显示 no unredacted privacy content found——这正是 12.4 禁止的
「把范围放大到整文件」。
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
# 样本运行时拼装：本文件正文不得出现可被 CK-13 命中的字面量（同 D-A-295）。
SAMPLE_A = "".join(["联系 ", "135", "2468", "1357", " 结束"])
SAMPLE_B = "".join(["再一处 ", "159", "3579", "2468", " 结束"])


class _TempRepo:
    """最小可扫描仓：真实字典 + 指定行上的命中 + 行级豁免表。"""

    def __init__(self, body: str, exemption_line: int | None) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        (self.root / "contracts").mkdir(parents=True)
        (self.root / "docs").mkdir(parents=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.root / "contracts" / "privacy.yaml")
        (self.root / LEAK_FILE).write_text(body, encoding="utf-8")
        if exemption_line is not None:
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


class ExemptionScopeIsPerLineTest(unittest.TestCase):
    def setUp(self) -> None:
        self.repos: list[_TempRepo] = []

    def tearDown(self) -> None:
        for repo in self.repos:
            repo.close()

    def _repo(self, body: str, exemption_line: int | None) -> _TempRepo:
        repo = _TempRepo(body, exemption_line)
        self.repos.append(repo)
        return repo

    def test_exempt_line_is_suppressed_but_a_new_hit_in_the_same_file_is_not(self):
        # 第 1 行有豁免，第 2 行是同一文件里**新增的**同类命中 → 必须暴露。
        repo = self._repo(SAMPLE_A + "\n" + SAMPLE_B + "\n", 1)
        hits = privacy.scan_tree(repo.root)
        self.assertEqual(1, len(hits), "同文件内未登记豁免行的命中不得被顺带放行")
        self.assertEqual((LEAK_FILE, PHONE_RULE, 2), hits[0][:3])
        self.assertEqual(4, privacy.run_scan([], repo.root), "新增命中必须让 CK-13 退出 4")

    def test_only_the_registered_line_is_suppressed(self):
        # 对照：只登记第 2 行时，第 1 行的命中必须暴露（证明键真正含行号，而非错位放行）。
        repo = self._repo(SAMPLE_A + "\n" + SAMPLE_B + "\n", 2)
        hits = privacy.scan_tree(repo.root)
        self.assertEqual([(LEAK_FILE, PHONE_RULE, 1)], [h[:3] for h in hits])

    def test_all_hits_suppressed_when_every_line_is_registered(self):
        # 防判据过严：逐行都登记后必须全部放行，CK-13 exit 0。
        tmp = _TempRepo(SAMPLE_A + "\n" + SAMPLE_B + "\n", None)
        self.repos.append(tmp)
        entries = [
            {"file": LEAK_FILE, "rule": PHONE_RULE, "line": line, "reason": "合成样例",
             "expires": "2099-01-01", "reviewer": "openchat-impl-agent"}
            for line in (1, 2)
        ]
        (tmp.root / "docs" / "privacy-exemptions.json").write_text(
            json.dumps(entries, ensure_ascii=False), encoding="utf-8")
        self.assertEqual([], privacy.scan_tree(tmp.root))
        self.assertEqual(0, privacy.run_scan([], tmp.root))

    def test_line_field_is_mandatory_and_must_be_a_positive_integer(self):
        # 缺 line → ValueError（12.4 要求精确到行）；非正整数同理。
        for bad in ({}, {"line": 0}, {"line": -3}, {"line": "3"}, {"line": None}):
            with tempfile.TemporaryDirectory() as tmpdir:
                root = Path(tmpdir)
                (root / "docs").mkdir()
                entry = {"file": "a.md", "rule": PHONE_RULE, "reason": "x",
                         "expires": "2099-01-01", "reviewer": "y"}
                entry.update(bad)
                (root / "docs" / "privacy-exemptions.json").write_text(
                    json.dumps([entry], ensure_ascii=False), encoding="utf-8")
                with self.assertRaises(ValueError, msg=str(bad)):
                    privacy.load_exemptions(root)

    def test_line_key_prevents_whole_file_exemption(self):
        # 纯函数负向自证：豁免键必须含行号，否则同文件任意行都被放行。
        import inspect

        source = inspect.getsource(privacy.scan_tree)
        self.assertIn('e["line"]', source,
                      "scan_tree 的豁免键必须包含行号，否则退化为整文件豁免（12.4 禁止）")


class LiveExemptionScopeTest(unittest.TestCase):
    def test_register_is_line_precise_and_live(self):
        entries = privacy.load_exemptions(REPO_ROOT)
        rules = privacy.load_rules(REPO_ROOT)
        found: set[tuple[str, str, int]] = set()
        for path in privacy.iter_scannable_files(REPO_ROOT):
            rel = path.relative_to(REPO_ROOT).as_posix()
            text = path.read_text(encoding="utf-8", errors="ignore")
            for rule_name, line_no, _snippet in privacy.scan_text(text, rules):
                found.add((rel, rule_name, line_no))
        self.assertTrue(found, "全仓零命中，判据失去活体")
        for entry in entries:
            key = (entry["file"], entry["rule"], entry["line"])
            self.assertIn(key, found, f"豁免指向的命中不存在（行号漂移需复核）: {key}")

    def test_no_two_entries_share_the_same_key(self):
        keys = [(e["file"], e["rule"], e["line"]) for e in privacy.load_exemptions(REPO_ROOT)]
        self.assertEqual(len(keys), len(set(keys)), "豁免表存在重复键，复核结论被稀释")


if __name__ == "__main__":
    unittest.main()
