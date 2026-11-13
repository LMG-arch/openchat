"""Machine-readable route registry (snapshot of routes.allowlist.yaml).

Consumed by contract tests, route-skeleton generation and CLI tooling; kept in
contracts/generated/routes/ so the read-only rule applies to it as well.
"""

from __future__ import annotations

from .model import ContractModel


def build_routes_snapshot(model: ContractModel) -> dict:
    routes = []
    for route in model.allowlist_routes():
        routes.append({key: route[key] for key in (
            "method", "path", "surface", "fg", "ct", "cli", "idempotent", "auth",
        )})
        if route.get("notes"):
            routes[-1]["notes"] = route["notes"]
    return {
        "version": 1,
        "contract_version": model.contract_version,
        "event_contract_version": model.event_contract_version,
        "prefixes": sorted(model.allowlist_prefixes()),
        "routes": routes,
        "counts": {
            "routes": len(routes),
            "error_codes": len(model.error_codes()),
            "event_types": len(model.event_types()),
            "schema_defs": len(model.all_defs()),
        },
    }
