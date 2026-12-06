"""Frontend automation test guard (D-A-546 / BLOCKER-2).

Runs `node --test` over `web/console/tests/*.test.mjs` inside the standard
`openchatctl dev check` unit test stage so that `web/console/public/app/`
(ux pure functions, XSS escaping/rendering, and api.js route allowlist parity)
is mechanically verified on every gate run.
"""

from __future__ import annotations

import shutil
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CONSOLE_DIR = ROOT / "web" / "console"
TESTS_DIR = CONSOLE_DIR / "tests"


def _find_node() -> str | None:
    found = shutil.which("node")
    if found:
        return found
    win_default = Path(r"C:\Program Files\nodejs\node.exe")
    if win_default.is_file():
        return str(win_default)
    return None


class FrontendAutomationGuardTest(unittest.TestCase):
    def test_frontend_test_suite_files_and_e2e_script_exist(self):
        for rel in (
            "ux.test.mjs",
            "xss.test.mjs",
            "api-contract.test.mjs",
            "e2e-desktop-cdp.mjs",
        ):
            self.assertTrue(
                (TESTS_DIR / rel).is_file(),
                f"缺少前端自动化测试文件：web/console/tests/{rel}",
            )

    def test_node_unit_xss_and_contract_tests_pass(self):
        node = _find_node()
        self.assertIsNotNone(node, "未找到 node 可执行文件，无法执行前端自动化测试")
        test_files = sorted(str(p) for p in TESTS_DIR.glob("*.test.mjs"))
        self.assertGreaterEqual(len(test_files), 3, "前端自动化测试文件数量不足")
        proc = subprocess.run(
            [node, "--test", *test_files],
            cwd=CONSOLE_DIR,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        self.assertEqual(
            proc.returncode,
            0,
            f"前端自动化测试失败 (exit={proc.returncode}):\n{proc.stdout}\n{proc.stderr}",
        )


if __name__ == "__main__":
    unittest.main()
