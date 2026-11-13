"""`openchatctl config check` — config validation against the appendix-I dictionary.

The dictionary (CFG-01—CFG-64) lives in config_dict.json, transcribed from
frozen spec appendix I (I.4—I.13). Checks are name-level and structural:

- every variable must be `OCH_`-prefixed (统一前缀);
- every variable must exist in the dictionary — a name outside the
  dictionary is forbidden, which also subsumes the spec I.14
  forbidden-variable list (those capabilities are simply not in the
  dictionary, so any such name surfaces as an unregistered variable);
- no duplicate declarations across the checked files.

Values are intentionally not content-checked here: config files legally
carry absolute paths (OCH_DATA_DIR / OCH_MEDIA_DIR ...), so privacy rules
would false-positive; tracked config files are already covered by the CK-13
scan with the same rule set at commit time.

Exit codes: 0 ok, 2 usage (missing/unreadable file), 4 violation.
"""

from __future__ import annotations

import json
import re
import sys
from functools import lru_cache
from pathlib import Path

from .privacy import EXIT_CHECK_FAILED

EXIT_USAGE = 2

DICT_JSON = Path(__file__).with_name("config_dict.json")

_ENV_LINE_RE = re.compile(r"^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$")


@lru_cache(maxsize=1)
def load_config_variables() -> dict[str, str]:
    """cfg id -> variable name, from the appendix-I transcription."""
    data = json.loads(DICT_JSON.read_text(encoding="utf-8"))
    return {v["cfg"]: v["name"] for v in data["variables"]}


def variable_names() -> set[str]:
    return set(load_config_variables().values())


def parse_env_file(text: str) -> list[tuple[int, str, str]]:
    """(line_no, key, value) for every assignment line; comments/blanks skipped."""
    entries: list[tuple[int, str, str]] = []
    for line_no, raw in enumerate(text.splitlines(), start=1):
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        match = _ENV_LINE_RE.match(raw)
        if match:
            entries.append((line_no, match.group(1), match.group(2)))
    return entries


def check_config_files(paths: list[Path]) -> list[str]:
    """Returns violation strings; empty means all checked files are clean."""
    known = variable_names()
    problems: list[str] = []
    seen: dict[str, str] = {}
    for path in paths:
        try:
            text = path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError) as exc:
            problems.append(f"config check: 无法读取 {path}: {exc}")
            continue
        for line_no, key, _value in parse_env_file(text):
            if not key.startswith("OCH_"):
                problems.append(f"{path}:{line_no}: 变量未使用 OCH_ 前缀: {key}")
            if key not in known:
                problems.append(f"{path}:{line_no}: 未登记变量（不在附录 I 字典，含 I.14 禁止项）: {key}")
            if key in seen:
                problems.append(f"{path}:{line_no}: 重复声明 {key}（首次见 {seen[key]}）")
            else:
                seen[key] = f"{path}:{line_no}"
    return problems


def run_check(argv: list[str], root: Path | None = None) -> int:
    _ = root  # config files are addressed by explicit path, not repo-relative defaults
    files = [a for a in argv if not a.startswith("-")]
    if not files:
        print("usage: openchatctl config check <file.env> [...]", file=sys.stderr)
        print("  校验 env 风格配置文件：变量名必须在附录 I 字典内且带 OCH_ 前缀",
              file=sys.stderr)
        return EXIT_USAGE
    paths = [Path(f) for f in files]
    missing = [p for p in paths if not p.is_file()]
    if missing:
        for p in missing:
            print(f"config check: 文件不存在: {p}", file=sys.stderr)
        return EXIT_USAGE
    problems = check_config_files(paths)
    if problems:
        print(f"config check: FAILED, {len(problems)} problem(s), exit 4")
        for p in problems:
            print(f"  - {p}")
        return EXIT_CHECK_FAILED
    declared = sum(len(parse_env_file(p.read_text(encoding="utf-8"))) for p in paths)
    print(f"config check: OK ({len(paths)} file(s), {declared} declaration(s), "
          f"dictionary CFG-01—CFG-64 with {len(variable_names())} variables)")
    return 0
