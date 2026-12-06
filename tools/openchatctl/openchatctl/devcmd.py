"""dev command family: `openchatctl dev check` and `openchatctl dev test` (T-P0-05).

`dev check` is the only legitimate pre-commit one-click entry (manual 6.8);
it walks the fixed stage order and appends the CK-13 / CK-14 gates. Any
failing stage stops the run with exit code 4 (CK convention).

`dev test` runs the registered test layers (plan 10.2: unit / integration /
contract / e2e / fault-injection / backup-drill). An empty suite is a pass
at this stage — the DoD explicitly requires the empty test set to be
runnable one-click — and each layer fills in from its T task onwards.

Toolchain injection for the JVM unit layer uses OPENCHATCTL_* tool variables
(not OCH_*: the appendix-I runtime config dictionary is frozen and must not
be extended by toolchain plumbing — see docs/decisions-auto.md D-A-009).
"""

from __future__ import annotations

import os
import subprocess
import sys
import unittest
from pathlib import Path

EXIT_CHECK_FAILED = 4
EXIT_USAGE = 2

PYTHON_SUITES = ("integration", "contract", "e2e", "faults", "security")
ALL_SUITES = ("unit",) + PYTHON_SUITES
# The unit layer is JVM gradle tests plus Python unit tests in tests/unit/.
PYTHON_UNIT_DIR = "unit"


def _gradle_executable() -> str | None:
    home = os.environ.get("OPENCHATCTL_GRADLE_HOME")
    if home:
        for name in ("gradle.bat", "gradle"):
            candidate = Path(home) / "bin" / name
            if candidate.exists():
                return str(candidate)
        return None
    return "gradle"  # resolved from PATH


def run_jvm_unit_tests(root: Path) -> int:
    """JVM unit layer: `gradle test` across all modules, then Python unit tests."""
    gradle = _gradle_executable()
    if gradle is None:
        print("dev test unit: FAILED, exit 4")
        print("  - OPENCHATCTL_GRADLE_HOME 指向的目录中没有 bin/gradle(.bat)")
        print("  - 本机工具链位置见 docs/01-progress.md 环境事实（R25：不自行下载安装）")
        return EXIT_CHECK_FAILED
    env = dict(os.environ)
    env.setdefault("JAVA_HOME", os.environ.get("OPENCHATCTL_JAVA_HOME", ""))
    command = [gradle, "test", "--console=plain", "--no-daemon"]
    completed = subprocess.run(command, cwd=root, env=env)
    if completed.returncode != 0:
        print("dev test unit: FAILED (gradle test exit %d), gate exit 4" % completed.returncode)
        return EXIT_CHECK_FAILED
    print("dev test unit: OK (gradle test across all modules)")
    return run_python_suite(root, PYTHON_UNIT_DIR)


def run_python_suite(root: Path, suite_name: str) -> int:
    tests_dir = root / "tests" / suite_name
    if not tests_dir.is_dir():
        print(f"dev test {suite_name}: FAILED, exit 4 (unregistered suite dir)")
        return EXIT_CHECK_FAILED
    for path in (str(tests_dir), str(root / "tests"), str(root)):
        if path not in sys.path:
            sys.path.insert(0, path)
    loader = unittest.TestLoader()
    suite = loader.discover(str(tests_dir))
    result = unittest.TextTestRunner(verbosity=1).run(suite)
    count = result.testsRun
    failed = len(result.failures) + len(result.errors)
    verdict = "OK" if result.wasSuccessful() else "FAILED, gate exit 4"
    note = "" if count else " (empty suite: layer not yet due, DoD-allowed pass)"
    print(f"dev test {suite_name}: {verdict} ({count} test(s), {failed} failed){note}")
    return 0 if result.wasSuccessful() else EXIT_CHECK_FAILED


def run_test(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    suite = "all"
    for i, arg in enumerate(argv):
        if arg == "--suite" and i + 1 < len(argv):
            suite = argv[i + 1]
    if suite == "all":
        selected = ALL_SUITES
    elif suite in ALL_SUITES:
        selected = (suite,)
    else:
        print(f"dev test: unregistered suite '{suite}' (registered: {', '.join(ALL_SUITES)})",
              file=sys.stderr)
        return EXIT_USAGE
    for name in selected:
        runner = run_jvm_unit_tests if name == "unit" else lambda r, n=name: run_python_suite(r, n)
        code = runner(repo)
        if code != 0:
            return code
    return 0


# Manual 6.8 fixed stage order (CK-13 / CK-14 appended per the 6.8 addendum).
def _stages() -> list[tuple[str, str, object]]:
    from . import ck_registry

    return [
        ("静态检查（依赖方向）", "-", ck_registry.static_check_runner()),
        ("契约 validate", "CK-01", ck_registry.get("CK-01")[2]),
        ("契约 diff（兼容基线）", "CK-12", ck_registry.get("CK-12")[2]),
        ("路由白名单", "CK-03 / CK-04 / CK-11", ck_registry.get("CK-03")[2]),
        ("生成物一致性", "CK-02", ck_registry.get("CK-02")[2]),
        ("文档同步", "CK-07", ck_registry.get("CK-07")[2]),
        ("单元测试（JVM）", "CK-09", run_jvm_unit_tests),
        ("集成测试", "CK-09", lambda root: run_python_suite(root, "integration")),
        ("契约测试 CT-01—CT-21", "CK-05 / CK-06 / CK-09",
         lambda root: run_python_suite(root, "contract")),
        ("能力对等差分（接口完整性）", "CK-10", ck_registry.get("CK-10")[2]),
        ("反模式静态规则（禁止能力）", "CK-08", ck_registry.get("CK-08")[2]),
        ("脱敏全量扫描", "CK-13", ck_registry.get("CK-13")[2]),
        ("版本管理合规", "CK-14", ck_registry.get("CK-14")[2]),
    ]


def run_check(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    stages = _stages()
    total = len(stages)
    print("openchatctl dev check — manual 6.8 fixed order (stop on first failure)")
    for index, (label, ck_ids, runner) in enumerate(stages, start=1):
        print(f"[{index}/{total}] {label} [{ck_ids}] ...")
        try:
            code = runner(repo)
        except Exception as exc:  # noqa: BLE001 - any crash is a failed stage, not a hang
            print(f"  [FAIL] stage crashed: {type(exc).__name__}: {exc}")
            return EXIT_CHECK_FAILED
        if code != 0:
            print(f"  [FAIL] {label} ({ck_ids}) -> exit 4, stopping (R16)")
            return EXIT_CHECK_FAILED
        print("  [PASS]")
    print(f"dev check: ALL {total} STAGES GREEN (CK framework enforced)")
    print("  [覆盖边界声明] 前端自动化覆盖：已含 AST 静态规则（CK-08）与 Node 单测/XSS 安全/API 契约测试（CK-09）；"
          "完整无头浏览器 DOM/视觉 E2E（web/console/tests/e2e-desktop-cdp.mjs）与真机 T-P8-02（B-004）为已知未随 dev check 自动执行项。")
    return 0
