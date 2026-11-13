"""openchatctl entry point.

T-P0-02 registers the dependency-direction check; later P0 tasks register the
full command families (contract / privacy / dev) through this dispatcher.
"""

from __future__ import annotations

import sys

from . import __version__
from . import check_deps

USAGE = """openchatctl <command> [args]

commands:
  check-deps        static dependency-direction check (plan 3.3 matrix + Kotlin imports)
  --version         print version
"""

EXIT_CHECK_FAILED = 4
EXIT_USAGE = 2


def main(argv: list[str]) -> int:
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(USAGE, end="")
        return 0
    if argv[0] == "--version":
        print(f"openchatctl {__version__}")
        return 0
    if argv[0] == "check-deps":
        return check_deps.run(argv[1:])
    print(f"openchatctl: unknown command '{argv[0]}' (exit 2)", file=sys.stderr)
    print("Only registered commands are allowed; see --help.", file=sys.stderr)
    return EXIT_USAGE


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
