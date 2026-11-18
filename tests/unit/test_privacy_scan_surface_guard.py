"""CK-13 扫描面必须由内容判定，不得按扩展名白名单整类跳过（D-A-308）。

缺口实测：`iter_scannable_files()` / `staged_files()` 原先只认
`SCAN_EXTENSIONS` ∪ `SCAN_NAMES`，而仓库里 812 个 tracked 文件中**全部**都是
UTF-8 文本、无一个二进制；白名单之外有 **54 个文本文件**从未进过 CK-13 扫描面：
    7 个前端 `.vue`、1 个 `.ps1`、1 个 `.service`、10 个 `*.example` 示例配置、
    35 个无扩展名文件（含 `.githooks/*` 三个钩子脚本自身）。
`contracts/privacy.yaml` 第 7 类 `metadata_carrier` 明列「示例配置」「代码注释」
`allowed: redacted_only`，R63 亦禁止「按目录 / 类型免检」——扩展名白名单正是
一类静默免检：把合成号写进 `App.vue` 后旧实现扫描 758 文件、零命中、exit 0。

判据：
  1. 旧白名单里的每一类（.vue / .ps1 / .service / .example / 无扩展名）都必须被扫；
  2. 含 NUL 的二进制资产仍排除（不假装覆盖字节级扫描）；
  3. 非 UTF-8 文本**不得**被当作二进制跳过（改编码即免检是绕过面）；
  4. 命中在 `scan_tree` / `scan_staged` 两口径下都要暴露；
  5. 钩子端到端：`.vue` 里的命中必须让 commit 被拒且不产生对象；
  6. 干净 `.vue` 提交照常通过（防过度修复）；
  7. 真实仓扫描面 == 全部 tracked 文本文件，且当前零命中。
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
        self.repo = Path(tempfile.mkdtemp(prefix="och-da308-"))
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

    def rels(self) -> set[str]:
        return {p.relative_to(self.repo).as_posix()
                for p in privacy.iter_scannable_files(self.repo)}


class ScanSurfaceTest(_RepoCase):
    def test_every_former_blind_spot_class_is_scanned(self):
        """旧白名单的每一类都必须进入扫描面（D-A-308 缺口本体）。"""
        self.write("web/App.vue", "<template><p>ok</p></template>\n")
        self.write("deploy/install.ps1", "Write-Host ok\n")
        self.write("deploy/openchat.service", "[Unit]\nDescription=ok\n")
        self.write("config/app.example", "OCH_MODE=dev\n")
        self.write("Makefile", "all:\n\techo ok\n")
        self.write("contracts/privacy.yaml", "classification: []\nrules: []\nredaction: {}\n")
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)

        scanned = self.rels()
        for rel in ("web/App.vue", "deploy/install.ps1", "deploy/openchat.service",
                    "config/app.example", "Makefile", "contracts/privacy.yaml"):
            self.assertIn(rel, scanned, f"{rel} 未进入 CK-13 扫描面")

    def test_binary_blob_with_nul_stays_out(self):
        self.write("assets/logo.png", b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR")
        self.write("notes.md", "ok\n")
        self.use_real_contracts()
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)
        scanned = self.rels()
        self.assertIn("notes.md", scanned)
        self.assertNotIn("assets/logo.png", scanned)
        self.assertEqual(privacy.scan_tree(self.repo), [])

    def test_non_utf8_text_is_not_treated_as_binary(self):
        """非 UTF-8 文本仍须扫描：改个编码不能让整个文件免检。"""
        raw = b"\xff\xfe legacy encoding\n" + _sample_hit().encode("ascii") + b"\n"
        self.write("legacy.vue", raw)
        self.use_real_contracts()
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)
        self.assertIn("legacy.vue", self.rels())
        hits = privacy.scan_tree(self.repo)
        self.assertEqual([(h[0], h[1]) for h in hits], [("legacy.vue", "手机号")])

    def test_tree_scan_exposes_hits_in_vue_and_extensionless_files(self):
        self.write("web/App.vue", "<!-- " + _sample_hit() + " -->\n")
        self.write("Makefile", "TOKEN=" + _sample_hit() + "\n")
        self.use_real_contracts()
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)
        found = {(f, r) for f, r, _n, _s in privacy.scan_tree(self.repo)}
        self.assertEqual(found, {("web/App.vue", "手机号"),
                                 ("Makefile", "手机号")})

    def test_staged_scan_reads_index_text_of_extensionless_file(self):
        """提交前闸同样按 index 内容判定：工作区清干净也拦得住。"""
        path = self.write("Makefile", "HOST=" + _sample_hit() + "\n")
        self.use_real_contracts()
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)
        path.write_text("HOST=<REDACTED>\n", encoding="utf-8")  # 工作区已清，index 仍泄漏
        _files, hits = privacy.scan_staged(self.repo)
        self.assertEqual([(h[0], h[1], h[2]) for h in hits], [("Makefile", "手机号", 1)])

    def test_real_repo_surface_equals_all_tracked_text_files(self):
        tracked = [r for r in subprocess.run(
            ["git", "ls-files", "-z"], cwd=REPO_ROOT, check=True,
            capture_output=True).stdout.decode("utf-8", "replace").split("\0") if r]
        expected, binaries = set(), set()
        for rel in tracked:
            path = REPO_ROOT / rel
            if path.is_file() and privacy.is_text_blob(path.read_bytes()):
                expected.add(rel)
            else:
                binaries.add(rel)
        scanned = {p.relative_to(REPO_ROOT).as_posix()
                   for p in privacy.iter_scannable_files(REPO_ROOT)}
        self.assertEqual(scanned, expected)
        self.assertEqual(binaries, set(), "仓库内出现二进制资产时须复核扫描面口径")
        # 活体：五类旧盲区各取一条真实路径
        for rel in (".githooks/pre-commit", "web/console/src/App.vue",
                    "config/backup-logging.example", "deploy/windows/install-service.ps1",
                    "deploy/linux/openchat.service"):
            self.assertIn(rel, scanned)
        self.assertEqual(privacy.scan_tree(REPO_ROOT), [])

    def test_extension_allowlist_does_not_come_back(self):
        """静态反回归：扫描面不得再退回扩展名白名单。"""
        src = (REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "privacy.py"
               ).read_text(encoding="utf-8")
        self.assertNotIn("SCAN_EXTENSIONS", src)
        self.assertNotIn("SCAN_NAMES", src)
        self.assertIn("is_text_blob", src)
        self.assertIn("errors=\"replace\"", src)


class HookEndToEndTest(_RepoCase):
    def setUp(self):
        super().setUp()
        shutil.copytree(REPO_ROOT / ".githooks", self.repo / ".githooks")
        _git(self.repo, "config", "core.hooksPath", ".githooks")
        self.use_real_contracts()
        (self.repo / "README.md").write_text("ok\n", encoding="utf-8")
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)
        for hook in ("pre-commit", "commit-msg", "pre-merge-commit"):
            _git(self.repo, "update-index", "--chmod=+x", f".githooks/{hook}")
        seeded = _git(self.repo, "commit", "-q", "-m", "T-P8-08: seed probe")
        self.assertEqual(seeded.returncode, 0, f"seed 提交失败: {seeded.stderr}")
        _git(self.repo, "branch", "-m", "develop")
        self.assertEqual(
            _git(self.repo, "checkout", "-q", "-b", "feature/T-P8-08-probe").returncode, 0)
        self.head = _git(self.repo, "rev-parse", "HEAD").stdout.strip()

    def test_pre_commit_rejects_leak_in_vue(self):
        self.write("web/App.vue", "<script>const who='" + _sample_hit() + "'</script>\n")
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe vue leak")
        self.assertNotEqual(result.returncode, 0, "含命中的 .vue 不得提交成功")
        self.assertIn("web/App.vue", result.stderr + result.stdout)
        self.assertEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head,
                         "被拒的提交不得产生对象")

    def test_clean_vue_still_commits(self):
        self.write("web/App.vue", "<template><p>placeholder only</p></template>\n")
        self.assertEqual(_git(self.repo, "add", "-A").returncode, 0)
        result = _git(self.repo, "commit", "-q", "-m", "T-P8-08: probe clean vue")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotEqual(_git(self.repo, "rev-parse", "HEAD").stdout.strip(), self.head)


if __name__ == "__main__":
    unittest.main()
