"""CK-13 扫描面内「读不了」的文件不得静默退出扫描（D-A-314）。

缺口实测：`privacy.read_scannable_texts()` 对 `OSError` 一律 `return None`，
把「读取失败」和「二进制资产」混为一谈。被其它进程独占 / 权限拒绝的文件
（Windows 上运行中的日志、SQLite 数据库很常见）会静默掉出 CK-13 扫描面，
`dev scan` / `dev check` / `publish check` 照常判绿——扫描实现自身的失败
被当成了排除条件。与 D-A-308（扩展名）、D-A-309/310（编码）、D-A-311（值形态）、
D-A-312（分隔符）、D-A-313（未跟踪）同族：**门禁的盲区必须让门禁变红**。

判据：
  1. 非 `FileNotFoundError` 的 `OSError` 必须抛 `ScanReadError`，不得返回 None；
  2. `FileNotFoundError`（扫描期间被删除的竞态）仍返回 None，不误报；
  3. 二进制 / 非文本仍返回 None（与读取失败区分，防回归）；
  4. `scan_tree` 遇到不可读文件必须向上抛，不得静默跳过；
  5. `run_scan` 必须打印原因并以 exit 4 结束；
  6. `run_publish_check` 同样以 exit 4 结束（stale 检查读文件时也不例外）；
  7. staged 闸只读 index：工作区文件不可读不影响干净的暂存提交；
  8. 真实仓树扫描零命中、`run_scan` 退出码 0（正常路径不被新异常打红）；
  9. 静态反回归：源码保留 `except FileNotFoundError` 与 `raise ScanReadError`。
"""

from __future__ import annotations

import contextlib
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy  # noqa: E402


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


@contextlib.contextmanager
def unreadable(target: Path, exc_type=PermissionError):
    """只让 `target` 的读取失败，其余文件照常（模拟独占 / 权限拒绝）。"""
    original = Path.read_bytes

    def fake(self: Path) -> bytes:
        if self.resolve() == target.resolve():
            raise exc_type(13, "Permission denied (simulated)")
        return original(self)

    with mock.patch.object(Path, "read_bytes", new=fake):
        yield


class _RepoCase(unittest.TestCase):
    def setUp(self):
        self.repo = Path(tempfile.mkdtemp(prefix="och-da314-"))
        self.addCleanup(lambda: shutil.rmtree(self.repo, ignore_errors=True))
        self.assertEqual(_git(self.repo, "init", "-q").returncode, 0)
        _git(self.repo, "config", "user.email", "probe@example.invalid")
        _git(self.repo, "config", "user.name", "probe")
        (self.repo / "contracts").mkdir(exist_ok=True)
        shutil.copy(REPO_ROOT / "contracts" / "privacy.yaml",
                    self.repo / "contracts" / "privacy.yaml")
        _git(self.repo, "add", "contracts/privacy.yaml")
        _git(self.repo, "commit", "-q", "-m", "fixture")

    def write(self, rel: str, data: str | bytes) -> Path:
        path = self.repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(data, bytes):
            path.write_bytes(data)
        else:
            path.write_text(data, encoding="utf-8")
        return path

    def commit_all(self, message: str = "fixture") -> None:
        _git(self.repo, "add", "-A")
        _git(self.repo, "commit", "-q", "-m", message)

    def captured(self, func, *args, **kwargs) -> tuple[int, str]:
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = func(*args, **kwargs)
        return code, buf.getvalue()


class ReadFailureTest(_RepoCase):
    def test_oserror_raises_scan_read_error(self):
        """缺口本体：读取失败必须抛 ScanReadError，不得返回 None。"""
        path = self.write("logs/live.log", "ok\n")
        with unreadable(path):
            with self.assertRaises(privacy.ScanReadError) as ctx:
                privacy.read_scannable_texts(path)
        self.assertIn("live.log", str(ctx.exception))

    def test_file_not_found_still_none(self):
        """扫描期间被删除的竞态仍返回 None，不做误报。"""
        path = self.write("logs/raced.log", "ok\n")
        with unreadable(path, FileNotFoundError):
            self.assertIsNone(privacy.read_scannable_texts(path))

    def test_binary_still_none(self):
        """二进制资产仍返回 None（内容判定，不因新异常而改口径）。"""
        path = self.write("assets/blob.bin", b"\x00\x01" * 64)
        self.assertIsNone(privacy.read_scannable_texts(path))

    def test_scan_tree_propagates(self):
        """树扫描不得把不可读文件当作二进制跳过。"""
        self.write("notes/clean.txt", "ok\n")
        self.commit_all()
        target = self.write("notes/locked.txt", "ok\n")
        with unreadable(target):
            with self.assertRaises(privacy.ScanReadError):
                privacy.scan_tree(self.repo)

    def test_run_scan_exits_4(self):
        """CLI 树扫描：不可读文件让门禁以 exit 4 结束并说明原因。"""
        self.write("notes/clean.txt", "ok\n")
        target = self.write("notes/locked.txt", "ok\n")
        with unreadable(target):
            code, out = self.captured(privacy.run_scan, [], root=self.repo)
        self.assertEqual(code, privacy.EXIT_CHECK_FAILED)
        self.assertIn("exit 4", out)
        self.assertIn("locked.txt", out)

    def test_publish_check_exits_4(self):
        """publish check 同样变红：stale 枚举读文件时也不得静默。"""
        self.write("notes/clean.txt", "ok\n")
        self.commit_all()
        target = self.write("notes/locked.txt", "ok\n")
        with unreadable(target):
            code, out = self.captured(privacy.run_publish_check, [], root=self.repo)
        self.assertEqual(code, privacy.EXIT_CHECK_FAILED)
        self.assertIn("exit 4", out)
        self.assertIn("locked.txt", out)

    def test_staged_gate_reads_index_only(self):
        """staged 闸只读 index：工作区不可读不影响干净的暂存提交。"""
        self.write("notes/clean.txt", "ok\n")
        self.commit_all()
        target = self.write("notes/locked.txt", "ok\n")
        _git(self.repo, "add", "notes/locked.txt")
        with unreadable(target):
            code, _out = self.captured(
                privacy.run_scan, ["--staged"], root=self.repo)
        self.assertEqual(code, 0)

    def test_clean_repo_stays_green(self):
        """正常路径不被新异常打红。"""
        self.write("notes/todo.txt", "TODO: 完成文档校对\n")
        self.assertEqual(privacy.scan_tree(self.repo), [])
        self.assertEqual(privacy.run_scan([], root=self.repo), 0)

    def test_real_repo_zero_hits(self):
        """真实仓：扫描面完整可读，树扫描零命中、退出码 0。"""
        self.assertEqual(privacy.scan_tree(REPO_ROOT), [])
        code, _out = self.captured(privacy.run_scan, [], root=REPO_ROOT)
        self.assertEqual(code, 0)

    def test_source_guard_static(self):
        """静态反回归：删除竞态与新异常必须同时留在源码里。"""
        source = (REPO_ROOT / "tools" / "openchatctl" / "openchatctl"
                  / "privacy.py").read_text(encoding="utf-8")
        self.assertIn("class ScanReadError", source)
        self.assertIn("raise ScanReadError", source)
        self.assertIn("except FileNotFoundError", source)


if __name__ == "__main__":
    unittest.main()
