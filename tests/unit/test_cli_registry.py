"""Unit tests for the openchatctl command registry, config check and dev trace (T-P0-06)."""

from __future__ import annotations

import contextlib
import io
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import commands, configcmd, devtrace  # noqa: E402
from openchatctl.__main__ import main  # noqa: E402


def _quiet(call):
    with contextlib.redirect_stdout(io.StringIO()):
        with contextlib.redirect_stderr(io.StringIO()):
            return call()


class CommandRegistryTest(unittest.TestCase):
    def test_every_registered_command_is_complete_and_real(self):
        seen = set()
        for name, usage, help_text, refs, runner in commands.COMMANDS:
            self.assertNotIn(name, seen, f"duplicate registration: {name}")
            seen.add(name)
            self.assertTrue(usage.strip(), name)
            self.assertTrue(help_text.strip(), name)
            self.assertTrue(refs.strip(), f"{name} 缺少依据引用（手册 6.10 帮助须含依据）")
            self.assertTrue(callable(runner), name)

    def test_core_command_families_registered(self):
        for name in ("check-deps", "config check", "contract validate",
                     "contract docs", "dev check", "dev test",
                     "dev release-check", "dev trace", "privacy scan"):
            self.assertIn(name, commands.COMMAND_NAMES, name)

    def test_unknown_command_is_refused_with_exit_2(self):
        self.assertEqual(2, _quiet(lambda: main(["definitely-not-registered"])))

    def test_help_for_known_and_unknown_commands(self):
        self.assertEqual(0, _quiet(lambda: main(["help", "dev trace"])))
        self.assertEqual(2, _quiet(lambda: main(["help", "nope"])))

    def test_version_flag(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(0, main(["--version"]))
        self.assertIn("openchatctl", out.getvalue())


class ConfigCheckTest(unittest.TestCase):
    def _write(self, root: Path, name: str, text: str) -> Path:
        path = root / name
        path.write_text(text, encoding="utf-8")
        return path

    def test_dictionary_variables_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(Path(tmp), "good.env",
                               "# comment line\n"
                               "OCH_DATA_DIR=D:/data/openchat\n"
                               "OCH_PAGINATION_DEFAULT_LIMIT=30\n")
            self.assertEqual(0, _quiet(lambda: configcmd.run_check([str(path)])))

    def test_unknown_variable_fails_with_exit_4(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(Path(tmp), "bad.env", "OCH_NOT_IN_DICTIONARY=1\n")
            self.assertEqual(4, _quiet(lambda: configcmd.run_check([str(path)])))

    def test_forbidden_i14_style_variable_is_just_an_unregistered_name(self):
        # I.14 禁止项（如社交行为级发言配额）不在字典内，出现即未登记变量。
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(Path(tmp), "bad.env",
                               "OCH_SPEECH_QUOTA_PER_ACCOUNT=10\n")
            self.assertEqual(4, _quiet(lambda: configcmd.run_check([str(path)])))

    def test_missing_och_prefix_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(Path(tmp), "bad.env", "DATA_DIR=x\n")
            self.assertEqual(4, _quiet(lambda: configcmd.run_check([str(path)])))

    def test_duplicate_declaration_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = self._write(Path(tmp), "dup.env",
                               "OCH_LOG_LEVEL=info\nOCH_LOG_LEVEL=debug\n")
            self.assertEqual(4, _quiet(lambda: configcmd.run_check([str(path)])))

    def test_missing_file_and_no_args_are_usage_errors(self):
        self.assertEqual(2, _quiet(lambda: configcmd.run_check(["no/such/file.env"])))
        self.assertEqual(2, _quiet(lambda: configcmd.run_check([])))

    def test_dictionary_has_all_64_contiguous_entries(self):
        variables = configcmd.load_config_variables()
        self.assertEqual(64, len(variables))
        self.assertEqual([f"CFG-{i:02d}" for i in range(1, 65)],
                         sorted(variables))
        self.assertTrue(all(name.startswith("OCH_") for name in variables.values()))


def _git(root: Path, *args: str) -> None:
    subprocess.run(["git", *args], cwd=root, check=True, capture_output=True)


class DevTraceTest(unittest.TestCase):
    def _init_repo(self, root: Path, message: str, with_changelog: bool,
                   with_progress: bool) -> None:
        (root / "docs").mkdir()
        _git(root, "init", "-q")
        _git(root, "config", "user.email", "t@example.test")
        _git(root, "config", "user.name", "tester")
        if with_changelog:
            (root / "CHANGELOG.md").write_text(
                "## [Unreleased]\n- T-P0-06: 测试条目\n", encoding="utf-8")
        if with_progress:
            (root / "docs" / "01-progress.md").write_text(
                "| 任务 ID | 阶段 | 状态 | 提交标识 | 关联 | 验收结果 | 已知问题 |\n"
                "|---|---|---|---|---|---|---|\n"
                "| T-P0-06 | P0 | 已完成 | abc | CFG-39 | 全过 | — |\n",
                encoding="utf-8")
        _git(root, "add", "-A")
        _git(root, "commit", "-qm", message)

    def test_full_chain_traces_clean(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._init_repo(
                root, "T-P0-06: 测试提交 | CFG-39 / CT-08 / AC-03",
                with_changelog=True, with_progress=True)
            self.assertEqual(0, _quiet(lambda: devtrace.run_trace(["HEAD"], root)))

    def test_commit_without_task_id_is_a_broken_chain(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._init_repo(root, "fix bug", with_changelog=True, with_progress=True)
            self.assertEqual(4, _quiet(lambda: devtrace.run_trace(["HEAD"], root)))

    def test_missing_changelog_entry_is_a_broken_chain(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self._init_repo(root, "T-P0-06: 无 CHANGELOG",
                            with_changelog=False, with_progress=True)
            self.assertEqual(4, _quiet(lambda: devtrace.run_trace(["HEAD"], root)))

    def test_merge_commit_resolves_task_id_from_branch_name(self):
        self.assertEqual("T-P0-05",
                         devtrace.extract_task_id(
                             "Merge branch 'feature/T-P0-05-ck-framework' into develop"))

    def test_ref_extraction_covers_ac_ct_cfg_fr_h(self):
        refs = devtrace.extract_refs("T-P0-06: 说明 | CFG-39 / CT-08 / AC-03 / FR-MSG-020 / H19")
        self.assertEqual(["AC-03", "CFG-39", "CT-08", "FR-MSG-020", "H19"], refs)

    def test_missing_commit_is_usage_error(self):
        self.assertEqual(2, _quiet(lambda: devtrace.run_trace([], REPO_ROOT)))
        self.assertEqual(2, _quiet(lambda: devtrace.run_trace(
            ["ffffffffffffffffffffffffffffffffffffffff"], REPO_ROOT)))


if __name__ == "__main__":
    unittest.main()
