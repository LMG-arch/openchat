"""全角 / 零宽插入的值形态不得让 CK-13 整值免检（D-A-311）。

缺口实测：规则按 ASCII 形态书写（`contracts/privacy.yaml` 的 phone_number 为
`1[3-9][0-9]{9}`），而肉眼读出的同一串号码可以写成全角数字（`１３９…`）或在
数字间插入零宽格式符（U+200B / U+200C / U+200D / U+FEFF）。两者都让正则失配，
树扫描 / staged 扫描 / 提交信息闸 / 预提交钩子全部 exit 0——与 D-A-308（扩展名）、
D-A-309/310（编码）同族：换一种写法即整值免检，违反硬约束 3 / R63 / R65。

判据：
  1. 夹具自证落在缺口里：不归一化时 phone 规则对两种变体都不命中；
  2. 全角数字与零宽插入的手机号在树口径与 staged 口径都命中；
  3. NFKC / Cf 剔除不增删换行：命中行号与原文行号一致，豁免键不错位；
  4. 同一行同一规则只报一次（去重口径与 (文件, 规则, 行号) 豁免键一致）；
  5. ASCII 文本的归一化视图与原文完全相同（不做无意义的二次扫描、不漂移）；
  6. 提交信息闸（`scan_message`）同样覆盖全角变体；
  7. 真实仓零命中；干净的全角文本照常通过、照常提交；
  8. 钩子端到端：全角泄漏拒绝提交且不产生对象。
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

_FULLWIDTH = str.maketrans("0123456789", "０１２３４５６７８９")


def _phone() -> str:
    """运行时拼装，避免本文件自身被 CK-13 命中（D-A-295 同型自伤）。"""
    return "1" + "39" + "0000" + "0000"


def _fullwidth(value: str) -> str:
    return value.translate(_FULLWIDTH)


def _format_split(value: str) -> str:
    """在数字间插入零宽格式符（Cf），肉眼仍是同一串号码。"""
    return value[:3] + "\u200b" + value[3:7] + "\u200c" + value[7:]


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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da311-"))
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


class ValueFormScanTest(_RepoCase):
    def phone_pattern(self):
        rules = privacy.load_rules(REPO_ROOT)
        matches = [pattern for label, pattern in rules if label == "手机号"]
        self.assertEqual(len(matches), 1, "contracts/privacy.yaml 必须有且只有一条手机号规则")
        return matches[0]

    def assert_tree_and_staged_hit(self, rel: str) -> None:
        self.use_real_contracts()
        self.stage_all()
        tree = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertIn((rel, "手机号"), tree)
        _count, staged = privacy.scan_staged(self.repo)
        self.assertIn((rel, "手机号"), {(f, r) for f, r, _n, _s in staged})

    def test_fixture_is_blind_without_normalization(self):
        """自证夹具落在缺口里：未归一化时两种变体都不被 phone 规则命中。"""
        pattern = self.phone_pattern()
        self.assertIsNotNone(pattern.search(_phone()))
        for sample in (_fullwidth(_phone()), _format_split(_phone())):
            self.assertIsNone(pattern.search(sample), sample)
        self.assertEqual(privacy._normalized_view(_fullwidth(_phone())), _phone())
        self.assertEqual(privacy._normalized_view(_format_split(_phone())), _phone())

    def test_fullwidth_phone_in_tree_and_staged(self):
        self.write("docs/contact.txt", f"联系人：{_fullwidth(_phone())}\n")
        self.assert_tree_and_staged_hit("docs/contact.txt")

    def test_zero_width_split_phone_in_tree_and_staged(self):
        self.write("docs/contact.txt", f"联系人：{_format_split(_phone())}\n")
        self.assert_tree_and_staged_hit("docs/contact.txt")

    def test_line_numbers_survive_normalization(self):
        """NFKC 与 Cf 剔除不增删换行：命中行号必须与原文行号一致。"""
        text = ("第一行\n第二行\n联系 " + _fullwidth(_phone()) + " 获取\n"
                "第四行 " + _format_split(_phone()) + "\n")
        self.write("docs/multi.txt", text)
        self.use_real_contracts()
        self.stage_all()
        lines = sorted(n for _f, r, n, _s in privacy.scan_tree(self.repo) if r == "手机号")
        self.assertEqual(lines, [3, 4])

    def test_same_rule_same_line_reported_once(self):
        """同一行同一规则在原始视图与归一化视图都命中时只报一次。"""
        text = f"甲 {_phone()} 乙 {_fullwidth(_phone())}\n"
        rules = privacy.load_rules(REPO_ROOT)
        hits = [h for h in privacy.scan_text(text, rules) if h[0] == "手机号"]
        self.assertEqual([(r, n) for r, n, _s in hits], [("手机号", 1)])

    def test_ascii_view_is_identical(self):
        """纯 ASCII 文本不做第二次扫描，视图口径不漂移。"""
        sample = "plain ASCII text; api_key = <REDACTED>\n"
        self.assertEqual(privacy._normalized_view(sample), sample)
        self.assertEqual(privacy.scan_text(sample, privacy.load_rules(REPO_ROOT)), [])

    def test_clean_fullwidth_text_passes(self):
        """全角但不是敏感值的文本不得误报。"""
        sample = "说明：全角字母 ＡＢＣ 与数字 １２３ 只是排版。\n"
        self.assertEqual(privacy.scan_text(sample, privacy.load_rules(REPO_ROOT)), [])

    def test_message_scan_detects_fullwidth_value(self):
        """提交信息闸与文件闸共用同一归一化口径。"""
        message = self.repo / "msg.txt"
        message.write_text(f"feat: 联系 {_fullwidth(_phone())}\n", encoding="utf-8")
        hits = privacy.scan_message(message, REPO_ROOT)
        self.assertEqual([(r, n) for r, n, _s in hits], [("手机号", 1)])

    def test_staged_scan_reads_index_value_form(self):
        """工作区已清理、index 里仍是全角泄漏时，staged 口径必须暴露。"""
        path = self.write("docs/contact.txt", f"联系人：{_fullwidth(_phone())}\n")
        self.use_real_contracts()
        self.stage_all()
        path.write_text("联系人：<REDACTED>\n", encoding="utf-8")
        _count, hits = privacy.scan_staged(self.repo)
        self.assertIn(("docs/contact.txt", "手机号", 1),
                      {(f, r, n) for f, r, n, _s in hits})

    def test_real_repo_clean(self):
        """归一化不得让真实仓出现误报（815 个 tracked 文本逐文件复扫）。"""
        self.assertEqual(privacy.scan_tree(REPO_ROOT), [])

    def test_static_guard_normalization_stays_wired(self):
        """静态反回归：scan_text 必须同时扫描归一化视图，不得被删回单视图。"""
        source = (REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "privacy.py"
                  ).read_text(encoding="utf-8")
        self.assertIn("def _normalized_view", source)
        self.assertIn('unicodedata.normalize("NFKC"', source)
        self.assertIn("_normalized_view(text)", source)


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

    def test_hook_rejects_fullwidth_leak_and_creates_no_commit(self):
        self.write("config/legacy.ini", f"contact = {_fullwidth(_phone())}\n")
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe fullwidth leak")
        self.assertNotEqual(result.returncode, 0, "全角值形态命中不得提交成功")
        self.assertIn("config/legacy.ini", result.stderr + result.stdout)
        self.assertEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head,
                         "被拒的提交不得产生对象")

    def test_clean_fullwidth_text_still_commits(self):
        self.write("config/legacy.ini", "说明：全角字母 ＡＢＣ 与数字 １２３\n")
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe clean fullwidth")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head)


if __name__ == "__main__":
    unittest.main()
