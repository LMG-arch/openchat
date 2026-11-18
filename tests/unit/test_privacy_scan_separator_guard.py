"""数字分隔符插入不得让 CK-13 整值免检（D-A-312）。

缺口实测：`contracts/privacy.yaml` 的 phone_number 规则按 11 位连续数字书写，
但手机号常被格式化书写——空格、连字符、点、括号、制表符、不断行 / 窄空格、
Word 自动替换出的 en dash。肉眼读出的仍是同一串号码，正则在每个分隔符处失配；
树扫描 / staged 扫描 / 提交信息闸 / 预提交钩子全部 exit 0。与 D-A-308（扩展名）、
D-A-309/310（编码）、D-A-311（全角 / 零宽）同族：换一种常见写法即整值免检，
违反硬约束 3 / R63 / R65。

判据：
  1. 夹具自证落在缺口里：不折叠时分隔形态不被 phone 规则命中；
  2. 八种常见分隔形态在树口径与 staged 口径都命中；
  3. 折叠不增删换行：命中行号与原文行号一致，豁免键不错位；
  4. 同一行同一规则只报一次（去重口径与 (文件, 规则, 行号) 豁免键一致）；
  5. 只折叠**两侧都是数字**的分隔符：日期 / 非 11 位数字组不得误报；
  6. 提交信息闸（`scan_message`）同样覆盖分隔形态；
  7. staged 读 index：工作区已清理也不得放行；
  8. 真实仓零命中；干净的分隔文本照常通过、照常提交；
  9. 钩子端到端：分隔形态泄漏拒绝提交且不产生对象。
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

from openchatctl import privacy  # noqa: E402

SEPARATED_FORMS = {
    "space": (" ", lambda v: f"{v[:3]} {v[3:7]} {v[7:]}"),
    "hyphen": ("-", lambda v: f"{v[:3]}-{v[3:7]}-{v[7:]}"),
    "dot": (".", lambda v: f"{v[:3]}.{v[3:7]}.{v[7:]}"),
    "paren": ("(", lambda v: f"({v[:3]}) {v[3:7]} {v[7:]}"),
    "tab": ("\t", lambda v: f"{v[:3]}\t{v[3:7]}\t{v[7:]}"),
    "nbsp": ("\u00a0", lambda v: f"{v[:3]}\u00a0{v[3:7]}\u00a0{v[7:]}"),
    "thin": ("\u2009", lambda v: f"{v[:3]}\u2009{v[3:7]}\u2009{v[7:]}"),
    "endash": ("\u2013", lambda v: f"{v[:3]}\u2013{v[3:7]}\u2013{v[7:]}"),
}


def _phone() -> str:
    """运行时拼装，避免本文件自身被 CK-13 命中（D-A-295 同型自伤）。"""
    return "1" + "39" + "0000" + "0000"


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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da312-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")

    def write(self, rel: str, data: str | bytes) -> Path:
        path = self.repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(data, bytes):
            path.write_bytes(data)
        else:
            path.write_text(data, encoding="utf-8")
        return path

    def use_real_contracts(self) -> None:
        (self.repo / "contracts").mkdir(exist_ok=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")

    def stage_all(self) -> None:
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)


class SeparatorScanTest(_RepoCase):
    def phone_pattern(self):
        rules = privacy.load_rules(REPO_ROOT)
        matches = [pattern for label, pattern in rules if label == "手机号"]
        self.assertEqual(len(matches), 1, "contracts/privacy.yaml 必须有且只有一条手机号规则")
        return matches[0]

    def test_fixture_is_blind_without_folding(self):
        """自证夹具落在缺口里：不折叠时八种分隔形态都不被 phone 规则命中。"""
        pattern = self.phone_pattern()
        self.assertIsNotNone(pattern.search(_phone()))
        for name, (_sep, build) in SEPARATED_FORMS.items():
            sample = build(_phone())
            self.assertIsNone(pattern.search(sample), f"{name}: {sample!r}")
            self.assertIn(_phone(), privacy._separator_folded_view(sample), name)

    def test_all_separator_forms_hit_in_tree_and_staged(self):
        self.use_real_contracts()
        expected = set()
        for name, (_sep, build) in SEPARATED_FORMS.items():
            rel = f"docs/contact-{name}.txt"
            self.write(rel, f"联系人：{build(_phone())}\n")
            expected.add((rel, "手机号"))
        self.stage_all()
        tree = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        _count, staged = privacy.scan_staged(self.repo)
        staged_keys = {(f, r) for f, r, _n, _s in staged}
        self.assertTrue(expected <= tree, f"树口径漏报: {expected - tree}")
        self.assertTrue(expected <= staged_keys, f"staged 口径漏报: {expected - staged_keys}")

    def test_line_numbers_survive_folding(self):
        """折叠不增删换行：命中行号必须与原文行号一致。"""
        text = ("第一行\n"
                "联系 " + SEPARATED_FORMS["space"][1](_phone()) + " 获取\n"
                "第四行 " + SEPARATED_FORMS["hyphen"][1](_phone()) + "\n")
        self.write("docs/multi.txt", text)
        self.use_real_contracts()
        self.stage_all()
        lines = sorted(n for _f, r, n, _s in privacy.scan_tree(self.repo) if r == "手机号")
        self.assertEqual(lines, [2, 3])

    def test_same_rule_same_line_reported_once(self):
        """同一行同一规则在原始视图与折叠视图都命中时只报一次。"""
        text = f"甲 {_phone()} 乙 {SEPARATED_FORMS['hyphen'][1](_phone())}\n"
        rules = privacy.load_rules(REPO_ROOT)
        hits = [h for h in privacy.scan_text(text, rules) if h[0] == "手机号"]
        self.assertEqual([(r, n) for r, n, _s in hits], [("手机号", 1)])

    def test_non_phone_digit_groups_not_flagged(self):
        """只折叠数字之间的分隔符，且仍要求 11 位：日期与其它数字组不得误报。"""
        samples = [
            "date 2026 11 19\n",
            "code 12345 67890\n",
            "ref 139 0000 0000 0\n",  # 折叠后 12 位，不构成手机号
            "version 1 2 3\n",
            "list 1, 2, 3\n",
        ]
        rules = privacy.load_rules(REPO_ROOT)
        for sample in samples:
            self.assertEqual(privacy.scan_text(sample, rules), [], repr(sample))

    def test_clean_separated_text_passes(self):
        """分隔形态但不是敏感值的文本不得误报。"""
        sample = "说明：全角字母 Ａ Ｂ Ｃ 与日期 2026 11 19 只是排版。\n"
        self.assertEqual(privacy.scan_text(sample, privacy.load_rules(REPO_ROOT)), [])

    def test_message_scan_detects_separated_value(self):
        """提交信息闸与文件闸共用同一折叠口径。"""
        message = self.repo / "msg.txt"
        message.write_text(
            "feat: 联系 " + SEPARATED_FORMS["space"][1](_phone()) + "\n", encoding="utf-8")
        hits = privacy.scan_message(message, REPO_ROOT)
        self.assertEqual([(r, n) for r, n, _s in hits], [("手机号", 1)])

    def test_staged_scan_reads_index_separator_form(self):
        """工作区已清理、index 里仍是分隔形态泄漏时，staged 口径必须暴露。"""
        path = self.write("docs/contact.txt",
                          "联系人：" + SEPARATED_FORMS["dot"][1](_phone()) + "\n")
        self.use_real_contracts()
        self.stage_all()
        path.write_text("联系人：<REDACTED>\n", encoding="utf-8")
        _count, hits = privacy.scan_staged(self.repo)
        self.assertIn(("docs/contact.txt", "手机号", 1),
                      {(f, r, n) for f, r, n, _s in hits})

    def test_real_repo_clean(self):
        """折叠视图不得让真实仓出现误报（全部 tracked 文本逐文件复扫）。"""
        self.assertEqual(privacy.scan_tree(REPO_ROOT), [])

    def test_static_guard_separator_view_stays_wired(self):
        """静态反回归：scan_text 必须扫描折叠视图，不得被删回双视图。"""
        source = (REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "privacy.py"
                  ).read_text(encoding="utf-8")
        self.assertIn("def _separator_folded_view", source)
        self.assertIn("_SEPARATOR_FOLD.sub", source)
        self.assertIn("_separator_folded_view(normalized)", source)


class HookEndToEndTest(_RepoCase):
    def setUp(self):
        super().setUp()
        shutil.copytree(REPO_ROOT / ".githooks", self.repo / ".githooks")
        _git(self.repo, "config", "core.hooksPath", ".githooks")
        self.use_real_contracts()
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        self.stage_all()
        for hook in ("pre-commit", "commit-msg", "pre-merge-commit"):
            _git(self.repo, "update-index", "--chmod=+x", f".githooks/{hook}")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        self.assertEqual(
            _git(self.repo, "checkout", "-q", "-b", "feature/T-P8-08-probe").returncode, 0)
        self.head = _git(self.repo, "rev-parse", "HEAD").stdout.strip()

    def test_hook_rejects_separated_leak_and_creates_no_commit(self):
        self.write("config/legacy.ini",
                   "contact = " + SEPARATED_FORMS["space"][1](_phone()) + "\n")
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe separated leak")
        self.assertNotEqual(result.returncode, 0, "分隔形态命中不得提交成功")
        self.assertIn("config/legacy.ini", result.stderr + result.stdout)
        self.assertEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head,
                         "被拒的提交不得产生对象")

    def test_clean_separated_text_still_commits(self):
        self.write("config/legacy.ini", "说明：日期 2026 11 19 与版本 1 2 3\n")
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe clean separated")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head)


if __name__ == "__main__":
    unittest.main()
