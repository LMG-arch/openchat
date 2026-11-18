"""无 BOM UTF-16 / UTF-32 的 CJK 混排文本不得被 CK-13 跳过（D-A-310）。

缺口实测：D-A-309 的无 BOM UTF-16 判定要求「单奇偶位 NUL ≥ 40%」，该比例
只在 ASCII 为主时成立。CJK 码元的高字节非 NUL，所以以中文为主、只夹少量
ASCII 的 UTF-16 / UTF-32 文件几乎看不到 NUL 布局（实测 oddNUL 0.002 /
evenNUL 0.0），`is_text_blob()` 判为二进制，树扫描 / staged 扫描 / 钩子全部
静默跳过，内嵌的合成手机号零命中。这与 D-A-308（扩展名）、D-A-309（编码）
同族：换一种「NUL 布局不像文本」的编码即可整文件免检。

判据：
  1. 夹具确实落在比例启发式的盲区（NUL 比例低于既有阈值）——防止未来把
     阈值放宽后测试因错误原因变绿；
  2. CJK 为主的 UTF-16LE / UTF-16BE / UTF-32LE / UTF-32BE（均无 BOM）
     必须进入扫描面，树口径与 staged 口径都命中；
  3. 真二进制仍排除：随机字节 / PNG / 全零 / `\\x00\\x01` 重复模式；
  4. 把干净文件写回工作区后，index 里的混排编码泄漏仍暴露；
  5. 钩子端到端：混排编码命中拒绝提交且不产生对象，干净文件照常提交。
"""

from __future__ import annotations

import os
import random
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy  # noqa: E402


def _sample_hit() -> str:
    """运行时拼装，避免本文件自身被 CK-13 命中（D-A-295 同型自伤）。"""
    return "1" + "39" + "0000" + "0000"


def _cjk_text() -> str:
    """以中文为主、ASCII 占比很低——比例启发式看不到 NUL 布局。"""
    return ("星语项目说明文档内容。" * 300 + "联系 " + _sample_hit()
            + " 获取资料 " + "更多中文说明内容。" * 300)


def _leaky(encoding: str) -> bytes:
    return _cjk_text().encode(encoding)


def _nul_ratios(data: bytes) -> tuple[float, float]:
    pairs = len(data) // 2
    return data[0::2].count(0) / pairs, data[1::2].count(0) / pairs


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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da310-"))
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


class MixedEncodingScanTest(_RepoCase):
    def assert_tree_and_staged_hit(self, rel: str) -> None:
        self.use_real_contracts()
        self.stage_all()
        tree = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertIn((rel, "手机号"), tree)
        _count, staged = privacy.scan_staged(self.repo)
        self.assertIn((rel, "手机号"), {(f, r) for f, r, _n, _s in staged})

    def test_fixture_is_inside_ratio_heuristic_blind_spot(self):
        """自证夹具落在缺口里：比例启发式无法为它选出编码。

        启发式要求「一侧 ≥40% 且另一侧 ≤5%」。UTF-16 混排是两侧都接近 0
        （CJK 高位非 NUL），UTF-32 是两侧都约 50%，两种都不满足。
        """
        for encoding in ("utf-16-le", "utf-16-be", "utf-32-le", "utf-32-be"):
            even_nul, odd_nul = _nul_ratios(_leaky(encoding))
            picks_le = odd_nul >= privacy._UTF16_NUL_RATIO and \
                even_nul <= privacy._UTF16_OTHER_NUL_RATIO
            picks_be = even_nul >= privacy._UTF16_NUL_RATIO and \
                odd_nul <= privacy._UTF16_OTHER_NUL_RATIO
            self.assertFalse(picks_le or picks_be, encoding)

    def test_cjk_dominant_utf16le_is_scanned(self):
        self.write("leak.txt", _leaky("utf-16-le"))
        self.assertTrue(privacy.is_text_blob((self.repo / "leak.txt").read_bytes()))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_cjk_dominant_utf16be_is_scanned(self):
        self.write("leak.txt", _leaky("utf-16-be"))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_cjk_dominant_utf32le_is_scanned(self):
        self.write("leak.txt", _leaky("utf-32-le"))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_cjk_dominant_utf32be_is_scanned(self):
        self.write("leak.txt", _leaky("utf-32-be"))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_true_binary_stays_out(self):
        """兜底不得把二进制误读为文本（防过度修复）。"""
        rng = random.Random(310)
        samples = {
            "assets/random.bin": rng.randbytes(20000),
            "assets/logo.png": b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x10",
            "assets/zeros.bin": b"\x00" * 4096,
            # UTF-16 高位 NUL 布局、UTF-32BE 可解成增补平面码位的构造。
            "assets/pattern.bin": b"\x00\x01" * 64,
        }
        for rel, data in samples.items():
            self.write(rel, data)
            self.assertFalse(privacy.is_text_blob(data), rel)
        self.use_real_contracts()
        self.stage_all()
        scanned = {p.relative_to(self.repo).as_posix()
                   for p in privacy.iter_scannable_files(self.repo)}
        self.assertFalse(scanned & set(samples), scanned)
        self.assertEqual(privacy.scan_tree(self.repo), [])

    def test_staged_scan_reads_index_mixed_encoding(self):
        """工作区已改为干净 UTF-8，index 里的混排编码泄漏仍必须暴露。"""
        path = self.write("leak.txt", _leaky("utf-16-le"))
        self.use_real_contracts()
        self.stage_all()
        path.write_text("联系 <REDACTED>\n", encoding="utf-8")
        count, hits = privacy.scan_staged(self.repo)
        self.assertGreater(count, 0)
        self.assertEqual([(h[0], h[1], h[2]) for h in hits],
                         [("leak.txt", "手机号", 1)])

    def test_real_repo_clean_and_utf8_view_unchanged(self):
        self.assertEqual(privacy.scan_tree(REPO_ROOT), [])
        sample = "普通 UTF-8 文本\n".encode("utf-8")
        self.assertTrue(privacy.is_text_blob(sample))
        self.assertEqual(privacy.decode_text(sample), "普通 UTF-8 文本\n")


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

    def test_hook_rejects_mixed_utf16_leak_and_creates_no_commit(self):
        self.write("config/legacy.ini", _leaky("utf-16-le"))
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe mixed utf16 leak")
        self.assertNotEqual(result.returncode, 0, "混排编码命中不得提交成功")
        self.assertIn("config/legacy.ini", result.stderr + result.stdout)
        self.assertEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head,
                         "被拒的提交不得产生对象")

    def test_clean_mixed_encoding_still_commits(self):
        clean = ("星语项目说明文档内容。" * 300 + "联系 <REDACTED>\n").encode("utf-16-le")
        self.write("config/legacy.ini", clean)
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe clean mixed utf16")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head)


if __name__ == "__main__":
    unittest.main()
