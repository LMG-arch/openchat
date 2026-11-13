"""openchatctl entry point.

T-P0-02 registered the dependency-direction check; T-P0-03 registers the
contract command family (contract validate / generate / check / routes /
diff / baseline). Later P0 tasks register privacy / dev command families.

Exit codes: 0 ok, 2 usage, 4 contract/check failure (CK convention).
"""

from __future__ import annotations

import sys

from . import __version__
from . import check_deps
from .contractgen import check as contract_check
from .contractgen import diff as contract_diff
from .contractgen import generate as contract_generate
from .contractgen import routes as contract_routes
from .contractgen.validate import run_validate

USAGE = """openchatctl <command> [args]

commands:
  check-deps           static dependency-direction check (plan 3.3 matrix + Kotlin imports)
  contract validate    CK-01: validate contract sources (syntax / refs / dictionaries / allowlist)
  contract generate    write contracts/generated/ from contract sources (read-only, reproducible)
  contract check       CK-02: regenerate + byte-compare + manifest hash audit
  contract routes      CK-03: route allowlist <-> OpenAPI cross-check report
  contract diff        CK-12: fingerprint diff vs contracts/compat.baseline.json
  contract baseline    write contracts/compat.baseline.json (generator-owned)
  --version            print version
"""

EXIT_CHECK_FAILED = 4
EXIT_USAGE = 2

_CONTRACT_SUBCOMMANDS = {
    "validate": run_validate,
    "generate": contract_generate.run_generate,
    "check": contract_check.run_check,
    "routes": contract_routes.run_routes,
    "diff": contract_diff.run_diff,
    "baseline": contract_diff.run_baseline,
}


def main(argv: list[str]) -> int:
    if not argv or argv[0] in ("-h", "--help", "help"):
        print(USAGE, end="")
        return 0
    if argv[0] == "--version":
        print(f"openchatctl {__version__}")
        return 0
    if argv[0] == "check-deps":
        return check_deps.run(argv[1:])
    if argv[0] == "contract":
        if len(argv) < 2 or argv[1] not in _CONTRACT_SUBCOMMANDS:
            known = ", ".join(sorted(_CONTRACT_SUBCOMMANDS))
            print(f"openchatctl contract: unknown or missing subcommand "
                  f"(registered: {known})", file=sys.stderr)
            return EXIT_USAGE
        return _CONTRACT_SUBCOMMANDS[argv[1]]()
    print(f"openchatctl: unknown command '{argv[0]}' (exit 2)", file=sys.stderr)
    print("Only registered commands are allowed; see --help.", file=sys.stderr)
    return EXIT_USAGE


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
