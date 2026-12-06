"""Unit tests for the CK-01-CK-14 quality-gate framework (T-P0-05)."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path
from unittest import mock

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import ck_checks, ck_registry, devcmd  # noqa: E402


class CkRegistryTest(unittest.TestCase):
    def test_all_fourteen_checks_registered_with_contiguous_ids(self):
        ids = ck_registry.iter_ck_ids()
        self.assertEqual(
            [f"CK-{i:02d}" for i in range(1, 15)],
            ids,
            "manual section 7 registers CK-01 through CK-14 exactly",
        )

    def test_every_check_has_title_and_gate_command(self):
        for ck_id in ck_registry.iter_ck_ids():
            title, gate, _runner = ck_registry.get(ck_id)
            self.assertTrue(title.strip(), f"{ck_id} title empty")
            self.assertTrue(gate.strip(), f"{ck_id} gate command empty")

    def test_dev_check_stage_order_covers_every_ck(self):
        covered: set[str] = set()
        for _label, ck_ids, _runner in devcmd._stages():
            for part in ck_ids.split("/"):
                part = part.strip()
                if part.startswith("CK-"):
                    covered.add(part)
        self.assertEqual(set(ck_registry.iter_ck_ids()), covered,
                         "manual 6.8 stage order must enforce every CK")

    def test_dev_check_returns_exit_4_on_first_failing_stage(self):
        import contextlib
        import io

        def failing(_root):
            return 4

        with contextlib.redirect_stdout(io.StringIO()):
            with mock.patch.object(devcmd, "_stages",
                                   return_value=[("假 stage", "CK-00", failing)]):
                code = devcmd.run_check([], root=REPO_ROOT)
        self.assertEqual(4, code)

    def test_dev_check_survives_stage_crash_as_failure(self):
        import contextlib
        import io

        def crashing(_root):
            raise RuntimeError("boom")

        with contextlib.redirect_stdout(io.StringIO()):
            with mock.patch.object(devcmd, "_stages",
                                   return_value=[("崩溃 stage", "CK-00", crashing)]):
                code = devcmd.run_check([], root=REPO_ROOT)
        self.assertEqual(4, code)


class Ck08AntiPatternScanTest(unittest.TestCase):
    def test_forbidden_capability_in_code_is_detected(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / "server" / "sample"
            target.mkdir(parents=True)
            (target / "Bad.kt").write_text(
                "// platform feature\nval x = \"cross-server federation enabled\"\n",
                encoding="utf-8")
            code = ck_checks.run_antipattern_scan(root)
            self.assertEqual(4, code)

    def test_clean_code_tree_passes(self):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            target = root / "server" / "sample"
            target.mkdir(parents=True)
            (target / "Ok.kt").write_text(
                "// manual moderation queue (FG-14, human resolution) is allowed\n"
                "val y = 1\n",
                encoding="utf-8")
            code = ck_checks.run_antipattern_scan(root)
            self.assertEqual(0, code)

    def test_rule_table_is_loaded_from_data_file(self):
        rules = ck_checks.load_forbidden_capability_rules()
        self.assertTrue(any("自动内容识别" in label for label, _ in rules))
        self.assertTrue(len(rules) >= 10)

    def test_ck08_runs_frontend_static_lint_and_catches_unsafe_js(self):
        import contextlib
        import io
        import shutil
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app_dir = root / "web" / "console" / "public" / "app"
            scripts_dir = root / "web" / "console" / "scripts"
            app_dir.mkdir(parents=True)
            scripts_dir.mkdir(parents=True)
            linter_src = REPO_ROOT / "web" / "console" / "scripts" / "lint-public-app.mjs"
            self.assertTrue(linter_src.is_file(), "缺少前端静态检查脚本 web/console/scripts/lint-public-app.mjs")
            shutil.copy2(linter_src, scripts_dir / "lint-public-app.mjs")
            (app_dir / "bad.js").write_text(
                "export function boom(x) { return eval(x) }\n",
                encoding="utf-8",
            )
            buf = io.StringIO()
            with contextlib.redirect_stdout(buf):
                code = ck_checks.run_antipattern_scan(root)
            self.assertEqual(4, code, f"CK-08 未拦截不安全前端 JS：\n{buf.getvalue()}")

    def test_ck08_real_repo_passes_and_discloses_frontend_coverage_gap(self):
        import contextlib
        import io
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = ck_checks.run_antipattern_scan(REPO_ROOT)
        out = buf.getvalue()
        self.assertEqual(0, code, f"CK-08 真实仓失败：\n{out}")
        self.assertIn("frontend AST lint", out)
        self.assertIn("覆盖边界", out)


class DevTestSuiteSelectionTest(unittest.TestCase):
    def test_unregistered_suite_is_usage_error(self):
        self.assertEqual(2, devcmd.run_test(["--suite", "nope"], root=REPO_ROOT))

    def test_all_suites_cover_the_registered_layers(self):
        # plan 10.2: unit/integration/contract/e2e/faults (backup-drill joins at P7)
        for name in ("unit", "integration", "contract", "e2e", "faults", "security"):
            self.assertIn(name, devcmd.ALL_SUITES)


if __name__ == "__main__":
    unittest.main()
