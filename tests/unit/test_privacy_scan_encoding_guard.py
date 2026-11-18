"""UTF-16 / UTF-32 文本不得被 CK-13 当作二进制整文件跳过（D-A-309）。

缺口实测：D-A-308 把扫描面改为「无 NUL 即文本」，但 UTF-16 / UTF-32 正是
以 NUL 填充的合法文本载体——ASCII 字符的高字节恒为 0x00。于是一个
UTF-16LE 编码、含合成手机号的 `.txt` 文件 `is_text_blob() == False`，
`scan_tree()` / `scan_staged()` 都返回零命中、`privacy scan` exit 0，
提交钩子照常放行。这与 D-A-308 修掉的扩展名白名单同族：换一种编码即可
让整个文件免检，而硬约束 3 禁止未脱密内容进入任何提交及历史。

判据：
  1. 带 BOM 的 UTF-16LE / UTF-16BE / UTF-32LE 文本必须进入扫描面并命中；
  2. **无 BOM** 的 UTF-16LE 文本也必须命中（不能删掉 BOM 就绕过）；
  3. 真正的二进制（NUL 布局不符 / 解码后不可打印）仍排除，不假装覆盖；
  4. staged 口径读 index 的 UTF-16 内容，工作区清干净也拦得住；
  5. 钩子端到端：UTF-16 命中必须拒绝提交且不产生对象；
  6. 干净 UTF-16 提交照常通过（防过度修复）；
  7. 真实仓零命中，且既有 UTF-8 扫描口径不漂移。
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


def _sample_hit() -> str:
    """运行时拼装，避免本文件自身被 CK-13 命中（D-A-295 同型自伤）。"""
    return "1" + "39" + "0000" + "0000"


def _leaky(encoding: str, bom: bool) -> bytes:
    text = "contact phone: " + _sample_hit() + "\n"
    if bom:
        text = "\ufeff" + text
    return text.encode(encoding)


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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da309-"))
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


class EncodingScanTest(_RepoCase):
    def assert_tree_and_staged_hit(self, rel: str) -> None:
        self.use_real_contracts()
        self.stage_all()
        tree = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertIn((rel, "手机号"), tree)
        _count, staged = privacy.scan_staged(self.repo)
        self.assertIn((rel, "手机号"), {(f, r) for f, r, _n, _s in staged})

    def test_utf16le_with_bom_is_scanned(self):
        self.write("leak.txt", _leaky("utf-16-le", bom=True))
        self.assertTrue(privacy.is_text_blob((self.repo / "leak.txt").read_bytes()))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_utf16be_with_bom_is_scanned(self):
        self.write("leak.txt", _leaky("utf-16-be", bom=True))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_utf32le_with_bom_is_scanned(self):
        self.write("leak.txt", _leaky("utf-32-le", bom=True))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_bomless_utf16le_is_scanned(self):
        """删掉 BOM 不能成为免检通道（D-A-308 的编码版绕过面）。"""
        self.write("leak.txt", _leaky("utf-16-le", bom=False))
        self.assertTrue(privacy.is_text_blob((self.repo / "leak.txt").read_bytes()))
        self.assert_tree_and_staged_hit("leak.txt")

    def test_bom_declaration_cannot_hide_ascii_bytes(self):
        """BOM 只是声明：UTF-16LE BOM 后接原始 ASCII 的畸形文件仍须命中。

        实测发现的绕过面：按 BOM 解码时，相邻 ASCII 字节会被两两拼成 CJK
        字符，手机号在解码视图里消失；只扫单一解码视图就整文件免检。
        """
        raw = (b"\xff\xfe" + "legacy contact: ".encode("ascii")
               + _sample_hit().encode("ascii") + b"\n")
        self.write("legacy.vue", raw)
        self.use_real_contracts()
        self.stage_all()
        tree = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertIn(("legacy.vue", "手机号"), tree)
        _count, staged = privacy.scan_staged(self.repo)
        self.assertIn(("legacy.vue", "手机号"), {(f, r) for f, r, _n, _s in staged})

    def test_true_binary_stays_out(self):
        """PNG 与 NUL 布局不符的二进制仍排除；解码后不可打印的也排除。"""
        png = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x10"
        self.write("assets/logo.png", png)
        # 奇偶位 NUL 比例像 UTF-16，但解码结果是控制字符 → 不是文本。
        self.write("assets/blob.bin", b"\x00\x01" * 64)
        self.write("notes.md", "ok\n")
        self.use_real_contracts()
        self.stage_all()
        self.assertFalse(privacy.is_text_blob(png))
        self.assertFalse(privacy.is_text_blob((self.repo / "assets/blob.bin").read_bytes()))
        scanned = {p.relative_to(self.repo).as_posix()
                   for p in privacy.iter_scannable_files(self.repo)}
        self.assertNotIn("assets/logo.png", scanned)
        self.assertNotIn("assets/blob.bin", scanned)
        self.assertIn("notes.md", scanned)
        self.assertEqual(privacy.scan_tree(self.repo), [])

    def test_staged_scan_reads_index_utf16_text(self):
        """工作区已改为干净 UTF-8，index 里的 UTF-16 泄漏仍必须暴露。"""
        path = self.write("leak.txt", _leaky("utf-16-le", bom=True))
        self.use_real_contracts()
        self.stage_all()
        path.write_text("contact phone: <REDACTED>\n", encoding="utf-8")
        count, hits = privacy.scan_staged(self.repo)
        self.assertGreater(count, 0)
        self.assertEqual([(h[0], h[1], h[2]) for h in hits], [("leak.txt", "手机号", 1)])

    def test_real_repo_stays_clean_and_utf8_unchanged(self):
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

    def test_hook_rejects_utf16_leak_and_creates_no_commit(self):
        self.write("config/legacy.ini", _leaky("utf-16-le", bom=True))
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe utf16 leak")
        self.assertNotEqual(result.returncode, 0, "UTF-16 文件里的命中不得提交成功")
        self.assertIn("config/legacy.ini", result.stderr + result.stdout)
        self.assertEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head,
                         "被拒的提交不得产生对象")

    def test_clean_utf16_still_commits(self):
        clean = "\ufeffcontact phone: <REDACTED>\n".encode("utf-16-le")
        self.write("config/legacy.ini", clean)
        self.stage_all()
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe clean utf16")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head)


if __name__ == "__main__":
    unittest.main()
