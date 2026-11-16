"""CK-03 route/allowlist cross-checks beyond validation.

`contract validate` already proves: every allowlisted route exists in its
OpenAPI surface (contract-first) and every OpenAPI operation is allowlisted.
This command reports the full picture: registered prefixes, route inventory,
dictionary sizes, and per-route CT/FG/CLI wiring — the human-facing view of
the whitelist gate.
"""

from __future__ import annotations

from pathlib import Path

from ..ck_checks import check_cli_wiring
from .model import load_contract_model
from .validate import validate_contract_sources


def run_routes(root: Path | None = None) -> int:
    model = load_contract_model(root)
    problems = validate_contract_sources(model)
    if problems:
        print("contract routes: CK-01/CK-03 validation failed, exit 4")
        for p in problems:
            print(f"  - {p}")
        return 4
    print("contract routes: OK")
    print(f"  registered prefixes : {len(model.allowlist_prefixes())} "
          f"({', '.join(model.allowlist_prefixes())})")
    routes = model.allowlist_routes()
    print(f"  allowlisted routes  : {len(routes)}")
    for route in routes:
        print(f"    - {route['method'].upper():6} {route['path']:50} "
              f"{route['fg']} / {route['ct']} / cli: {route['cli']} / auth: {route['auth']}")
    cli_names = {route["cli"] for route in routes if route.get("cli")}
    pending, cli_problems = check_cli_wiring(cli_names)
    if cli_problems:
        print("contract routes: CK-10 CLI wiring failed, exit 4")
        for problem in cli_problems:
            print(f"  - {problem}")
        return 4
    print(f"  cli names           : {len(cli_names)} "
          f"(registered {len(cli_names) - len(pending)} / pending KI-014 {len(pending)})")
    print(f"  openapi operations  : {len(model.openapi_operations())}")
    print(f"  error codes         : {len(model.error_codes())} (contracts/errors.yaml)")
    print(f"  event types         : {len(model.event_types())} (contracts/events.yaml)")
    print(f"  shared schema defs  : {len(model.all_defs())} (contracts/schemas/)")
    return 0
