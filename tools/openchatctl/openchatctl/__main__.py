"""openchatctl entry point.

T-P0-06 moves all dispatch and help rendering onto the single command
registry (`commands.py`, manual 6.7 / 6.10): parsing, usage errors and exit
codes are handled in one place and reused by every command. Unregistered
commands are refused with a clear error and exit code 2.

Exit codes: 0 ok, 2 usage, 4 contract/check failure (CK convention).
"""

from __future__ import annotations

import sys

from . import __version__
from . import commands

USAGE_HEADER = """openchatctl <command> [args]

commands (run `openchatctl help <command>` for details):
"""


def _usage_text() -> str:
    lines = [USAGE_HEADER]
    for name, _usage, help_text, _refs, _runner in commands.COMMANDS:
        lines.append(f"  {name:<20} {help_text}")
    lines.append("  --version            print version")
    return "\n".join(lines) + "\n"


def _command_help(entry: tuple) -> int:
    _name, usage, help_text, refs, _runner = entry
    print(f"openchatctl {usage}")
    print(f"  {help_text}")
    print(f"  依据: {refs}")
    return 0


def _match_command(argv: list[str]) -> tuple[tuple | None, list[str]]:
    """Longest-prefix match: registry names may be multi-word (family + sub).

    Returns (entry, remaining_args)."""
    for width in range(min(len(argv), 3), 0, -1):
        candidate = " ".join(argv[:width])
        entry = commands.find(candidate)
        if entry is not None:
            return entry, argv[width:]
    return None, argv


def main(argv: list[str]) -> int:
    # Windows consoles default to a legacy code page; all openchatctl output is UTF-8.
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")
    if not argv or argv[0] in ("-h", "--help", "help"):
        if len(argv) >= 2 and argv[0] == "help":
            entry, _rest = _match_command(argv[1:])
            if entry is None:
                print(f"openchatctl help: unknown command '{argv[1]}'", file=sys.stderr)
                return 2
            return _command_help(entry)
        print(_usage_text(), end="")
        return 0
    if argv[0] == "--version":
        print(f"openchatctl {__version__}")
        return 0
    entry, rest = _match_command(argv)
    if entry is None:
        print(f"openchatctl: unknown command '{argv[0]}' (exit 2)", file=sys.stderr)
        print("Only registered commands are allowed; see --help.", file=sys.stderr)
        return 2
    _name, _usage, _help, _refs, runner = entry
    return runner(rest, None)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
