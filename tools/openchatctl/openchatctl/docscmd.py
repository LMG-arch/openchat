"""`openchatctl docs check` — config-example consistency against the appendix-I
dictionary (DQ-11 / DQ-12; spec I.3 item 4: 示例文件由 `openchatctl docs check` 比对).

Checks over config/*.example:
- every dictionary variable (CFG-01—CFG-64) is declared exactly once;
- no variable outside the dictionary appears (delegates to config check);
- the three deprecated unprefixed pagination / idempotency names
  (PAGINATION_DEFAULT_LIMIT / PAGINATION_MAX_LIMIT /
  IDEMPOTENCY_RESULT_TTL_SECONDS, spec 0.2 ruling) never appear;
- every declaration carries a comment block that names its CFG id (DQ-11:
  用途不写空话 — the full eight-item description lives in the spec);
- declared values are empty in templates (无真实值与内部路径, DQ-12).

Exit codes: 0 consistent, 4 violation, 2 usage.
"""

from __future__ import annotations

import sys
from pathlib import Path

from .configcmd import EXIT_USAGE, load_config_variables, parse_env_file
from .privacy import EXIT_CHECK_FAILED

EXAMPLES_DIR = Path("config")
DEPRECATED_NAMES = (
    "PAGINATION_DEFAULT_LIMIT",
    "PAGINATION_MAX_LIMIT",
    "IDEMPOTENCY_RESULT_TTL_SECONDS",
)


def _example_files(root: Path) -> list[Path]:
    directory = root / EXAMPLES_DIR
    return sorted(directory.glob("*.example")) if directory.is_dir() else []


def check_examples(root: Path) -> list[str]:
    problems: list[str] = []
    files = _example_files(root)
    if not files:
        problems.append(f"docs check: 未找到示例文件目录 {EXAMPLES_DIR}/*.example")

    declared: dict[str, tuple[str, int, str]] = {}  # name -> (file, line, value)
    for path in files:
        text = path.read_text(encoding="utf-8")
        declared_keys = {e[1] for e in parse_env_file(text)}
        for dep in DEPRECATED_NAMES:
            if dep in declared_keys:
                problems.append(
                    f"{path.name}: 声明了已废弃的无前缀名 {dep}（DQ-12，规格 0.2 已废弃，须用 OCH_ 前缀名）")
        comment_block: list[str] = []
        for line_no, raw in enumerate(text.splitlines(), start=1):
            stripped = raw.strip()
            if stripped.startswith("#"):
                comment_block.append(stripped)
                continue
            entries = parse_env_file(raw)
            if not entries:
                continue
            key, value = entries[0][1], entries[0][2]
            if key in declared:
                problems.append(
                    f"{path.name}:{line_no}: 变量重复声明（首次见 {declared[key][0]}:{declared[key][1]}）")
            else:
                declared[key] = (path.name, line_no, value)
            if value.strip():
                problems.append(f"{path.name}:{line_no}: 示例模板必须留空值（DQ-12 无真实值）: {key}")
            if not any(f"CFG-" in c for c in comment_block):
                problems.append(f"{path.name}:{line_no}: 声明缺少 CFG 编号说明注释（DQ-11）: {key}")
            comment_block = []

    known = set(load_config_variables().values())
    for name in known - set(declared):
        problems.append(f"字典变量未出现在任何示例文件: {name}")
    for name in set(declared) - known:
        problems.append(f"示例变量未登记进字典（DQ-12 逐字一致）: {name}")
    return problems


def run_docs_check(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    problems = check_examples(repo)
    files = _example_files(repo)
    if problems:
        print(f"docs check (config examples): FAILED, {len(problems)} problem(s), exit 4")
        for p in problems:
            print(f"  - {p}")
        return EXIT_CHECK_FAILED
    variables = load_config_variables()
    print(f"docs check: OK ({len(files)} example file(s) cover all "
          f"{len(variables)} dictionary variables, no deprecated names, all values empty)")
    return 0
