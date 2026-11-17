"""CK-01 contract validation: syntax, required fields, reference integrity,
dictionary rules (errors.yaml / events.yaml), allowlist structure.

Every failure is reported with file + rule; caller maps problems to exit 4.
"""

from __future__ import annotations

from pathlib import Path

from jsonschema import Draft202012Validator

from .model import (
    ALLOWED_AUTH,
    ALLOWED_METHODS,
    ALLOWED_PREFIXES,
    ALLOWLIST_ROUTE_FIELDS,
    ERROR_CLASSES,
    ERROR_CODE_RE,
    EVENT_TYPE_RE,
    contracts_dir,
    FG_RE,
    CT_RE,
    OPENAPI_SURFACES,
    SEMVER_RE,
    ContractModel,
    load_contract_model,
)


def validate_contract_sources(model: ContractModel) -> list[str]:
    problems: list[str] = _validate_version(model)
    problems += _validate_schemas(model)
    problems += _validate_openapi(model)
    problems += _validate_asyncapi(model)
    problems += _validate_errors(model)
    problems += _validate_events(model)
    problems += _validate_allowlist(model)
    return problems


def _fail(problems: list[str], where: str, rule: str) -> None:
    problems.append(f"{where}: {rule}")


def _validate_version(model: ContractModel) -> list[str]:
    problems: list[str] = []
    where = "version.yaml"
    if not SEMVER_RE.match(model.contract_version):
        _fail(problems, where, f"contract_version '{model.contract_version}' is not semver (MAJOR.MINOR.PATCH)")
    if not isinstance(model.event_contract_version, int) or model.event_contract_version < 1:
        _fail(problems, where, "event_contract_version must be a positive integer")
    return problems


def _validate_schemas(model: ContractModel) -> list[str]:
    problems: list[str] = []
    for stem in sorted(model.schemas):
        doc = model.schemas[stem]
        where = f"schemas/{stem}.schema.json"
        if doc.get("$schema") != "https://json-schema.org/draft/2020-12/schema":
            _fail(problems, where, "$schema must be the JSON Schema 2020-12 meta-schema")
        try:
            Draft202012Validator.check_schema(doc)
        except Exception as exc:
            _fail(problems, where, f"not a valid JSON Schema 2020-12 document: {exc}")
            continue
        if not doc.get("$defs"):
            _fail(problems, where, "no $defs: shared schemas must define at least one reusable model")
        for name, definition in doc.get("$defs", {}).items():
            if definition.get("type") == "object" and "properties" in definition:
                for prop, spec in definition["properties"].items():
                    if "enum" in spec:
                        _fail(problems, where, f"property {name}.{prop} uses an inline enum; "
                                               f"move it to a named $defs entry so DTO generation stays total")
            if definition.get("type") == "object":
                for req in definition.get("required", []):
                    if req not in definition.get("properties", {}):
                        _fail(problems, where, f"{name}: required field '{req}' has no property definition")
    problems += _validate_refs(model)
    return problems


def _validate_refs(model: ContractModel) -> list[str]:
    """Every $ref inside schemas/ and every external ref from openapi/asyncapi
    must resolve to an existing file + $defs entry."""
    problems: list[str] = []
    schemas_dir = contracts_dir(model.root) / "schemas"

    def check_ref(ref: str, where: str, base_dir: Path | None) -> None:
        if ref.startswith("#"):
            return  # local refs checked by check_schema
        file_part, _, frag = ref.partition("#")
        if file_part.startswith("schemas/"):
            rel_file = file_part
        elif base_dir is not None:
            joined = (base_dir / file_part).resolve()
            rel_file = "schemas/" + joined.relative_to(schemas_dir).as_posix()
        else:
            _fail(problems, where, f"ref '{ref}' must start with 'schemas/' or resolve against schemas/")
            return
        target = f"{rel_file}{('#' + frag) if frag else ''}"
        resolved = model.resolve_def(target)
        if resolved is None:
            _fail(problems, where, f"unresolvable $ref '{ref}' (expected schemas/<file>.schema.json#/$defs/<Name>)")
            return
        stem, name = resolved
        if model.get_def(stem, name) is None:
            _fail(problems, where, f"$ref '{target}' points to unknown $defs entry")

    for stem in sorted(model.schemas):
        doc = model.schemas[stem]
        where = f"schemas/{stem}.schema.json"
        for ref in _walk_json(doc).get("$refs", []):
            check_ref(ref, where, schemas_dir)
    for surface, filename in OPENAPI_SURFACES.items():
        where = f"openapi/{filename}"
        for ref in _walk_json(model.openapi[surface]).get("$refs", []):
            check_ref(ref, where, contracts_dir(model.root) / "openapi")
    if model.asyncapi:
        for ref in _walk_json(model.asyncapi).get("$refs", []):
            check_ref(ref, "asyncapi/openchat.events.v1.yaml", contracts_dir(model.root) / "asyncapi")
    return problems


def _walk_json(node) -> dict:
    """Collect all $ref strings found anywhere in a JSON/YAML tree."""
    refs: list[str] = []

    def visit(value) -> None:
        if isinstance(value, dict):
            if isinstance(value.get("$ref"), str):
                refs.append(value["$ref"])
            for child in value.values():
                visit(child)
        elif isinstance(value, list):
            for child in value:
                visit(child)

    visit(node)
    return {"$refs": refs}


def _validate_openapi(model: ContractModel) -> list[str]:
    problems: list[str] = []
    for surface in sorted(model.openapi):
        doc = model.openapi[surface]
        filename = OPENAPI_SURFACES[surface]
        where = f"openapi/{filename}"
        if doc.get("openapi") != "3.1.0":
            _fail(problems, where, "openapi must be exactly '3.1.0'")
        info = doc.get("info") or {}
        if not info.get("title"):
            _fail(problems, where, "info.title missing")
        if str(info.get("version", "")) != model.contract_version:
            _fail(problems, where, f"info.version must equal contracts/version.yaml contract_version "
                                   f"({model.contract_version})")
        servers = doc.get("servers") or []
        if not servers or not servers[0].get("url", "").startswith("/api/") and servers[0].get("url") != "/ws/agent/v1":
            _fail(problems, where, "servers[0].url must be a registered prefix (manual 2.1)")
        if not isinstance(doc.get("paths"), dict):
            _fail(problems, where, "paths must be a mapping (empty object allowed until routes are implemented)")
    # CK-03 (forward direction): every allowlisted route must exist in its surface doc
    for route in model.allowlist_routes():
        ops = {(method, path) for surface, method, path, _ in model.openapi_operations()}
        if (route["method"].lower(), route["path"]) not in ops:
            _fail(problems, "routes.allowlist.yaml",
                  f"route {route['method'].upper()} {route['path']} is not defined in "
                  f"openapi/{OPENAPI_SURFACES[route['surface']]} (contract-first, R01)")
    # CK-03 (reverse direction): every OpenAPI operation must be allowlisted
    allowlisted = {(r["method"].lower(), r["path"]) for r in model.allowlist_routes()}
    for surface, method, path, _op in model.openapi_operations():
        if (method, path) not in allowlisted:
            _fail(problems, f"openapi/{OPENAPI_SURFACES[surface]}",
                  f"operation {method.upper()} {path} is not registered in routes.allowlist.yaml (CK-03)")
    return problems


def _validate_asyncapi(model: ContractModel) -> list[str]:
    problems: list[str] = []
    doc = model.asyncapi
    if doc is None:
        return problems
    where = "asyncapi/openchat.events.v1.yaml"
    if doc.get("asyncapi") != "3.0.0":
        _fail(problems, where, "asyncapi must be exactly '3.0.0'")
    if str((doc.get("info") or {}).get("version", "")) != model.contract_version:
        _fail(problems, where, f"info.version must equal contract_version ({model.contract_version})")
    channels = doc.get("channels") or {}
    expected = {"agentWebhook", "agentWebSocket"}
    if expected - set(channels):
        _fail(problems, where, f"missing channels: {sorted(expected - set(channels))} "
                               f"(Webhook and WebSocket must share the envelope, H20)")
    messages = ((doc.get("components") or {}).get("messages") or {})
    if "EventEnvelope" not in messages:
        _fail(problems, where, "components.messages.EventEnvelope missing (dual-channel shared envelope)")
    return problems


def _validate_errors(model: ContractModel) -> list[str]:
    problems: list[str] = []
    doc = model.errors_doc
    if doc is None:
        return ["errors.yaml: missing"]
    where = "errors.yaml"
    if (doc.get("classes") or {}).keys() != ERROR_CLASSES.keys():
        _fail(problems, where, f"classes must be exactly {sorted(ERROR_CLASSES)} (manual 2.5)")
    for class_name, meta in (doc.get("classes") or {}).items():
        if meta.get("segment") != ERROR_CLASSES[class_name]:
            _fail(problems, where, f"class {class_name} segment must be {ERROR_CLASSES[class_name]}")
    codes = doc.get("errors") or []
    seen: set[str] = set()
    for err in codes:
        code = err.get("code", "")
        m = ERROR_CODE_RE.match(code)
        if not m:
            _fail(problems, where, f"error code '{code}' does not match OCH-[1-7]xxx")
            continue
        if code in seen:
            _fail(problems, where, f"duplicate error code {code}")
        seen.add(code)
        class_name = err.get("class")
        if class_name not in ERROR_CLASSES:
            _fail(problems, where, f"{code}: unknown class '{class_name}'")
            continue
        if m.group(1) != ERROR_CLASSES[class_name][0]:
            _fail(problems, where, f"{code}: segment OCH-{m.group(1)}xxx does not match class "
                                   f"{class_name} ({ERROR_CLASSES[class_name]})")
        for field_name in ("summary", "http_status", "retryable"):
            if field_name not in err:
                _fail(problems, where, f"{code}: missing required field '{field_name}'")
        if not isinstance(err.get("retryable"), bool):
            _fail(problems, where, f"{code}: retryable must be boolean")
        if err.get("http_status") not in (400, 401, 403, 404, 409, 410, 413, 415, 422, 429, 503, 504):
            _fail(problems, where, f"{code}: http_status outside the appendix C status set")
    return problems


def _validate_events(model: ContractModel) -> list[str]:
    problems: list[str] = []
    doc = model.events_doc
    if doc is None:
        return ["events.yaml: missing"]
    where = "events.yaml"
    envelope_ref = doc.get("envelope_ref")
    resolved = model.resolve_def(envelope_ref or "")
    if resolved is None or model.get_def(*resolved) is None:
        _fail(problems, where, f"envelope_ref '{envelope_ref}' must point to the EventEnvelope $defs entry")
    groups = doc.get("groups") or {}
    seen: set[str] = set()
    for group_name, group in groups.items():
        for ev in group.get("events", []):
            event_id = ev.get("id", "")
            m = EVENT_TYPE_RE.match(event_id)
            if not m:
                _fail(problems, where, f"event id '{event_id}' must be '<group>.<event>' snake_case")
                continue
            if m.group(1) != group_name:
                _fail(problems, where, f"event '{event_id}' first segment must equal its group '{group_name}'")
            if event_id in seen:
                _fail(problems, where, f"duplicate event type {event_id}")
            seen.add(event_id)
            if not isinstance(ev.get("version"), int) or ev["version"] < 1:
                _fail(problems, where, f"event '{event_id}': version must be a positive integer")
            payload_ref = ev.get("payload_ref")
            if payload_ref is not None:
                resolved = model.resolve_def(payload_ref)
                if resolved is None or model.get_def(*resolved) is None:
                    _fail(problems, where, f"event '{event_id}': payload_ref '{payload_ref}' unresolvable")
    return problems


def _validate_allowlist(model: ContractModel) -> list[str]:
    problems: list[str] = []
    doc = model.allowlist_doc
    if doc is None:
        return ["routes.allowlist.yaml: missing"]
    where = "routes.allowlist.yaml"
    if doc.get("version") != 1:
        _fail(problems, where, "version must be 1")
    for prefix in model.allowlist_prefixes():
        if prefix not in ALLOWED_PREFIXES:
            _fail(problems, where, f"prefix '{prefix}' is not one of the appendix C prefixes {ALLOWED_PREFIXES}")
    valid_prefixes = set(model.allowlist_prefixes()) | set(ALLOWED_PREFIXES)
    surfaces = set(OPENAPI_SURFACES)
    for route in model.allowlist_routes():
        missing = ALLOWLIST_ROUTE_FIELDS - set(route)
        if missing:
            _fail(problems, where, f"route {route.get('path', '?')}: missing fields {sorted(missing)}")
            continue
        method = route["method"].lower()
        if method not in ALLOWED_METHODS:
            _fail(problems, where, f"route {route['path']}: method '{route['method']}' not allowed (PUT excluded, manual 2.2)")
        if not route["path"].startswith(tuple(valid_prefixes)):
            _fail(problems, where, f"route {route['path']}: path must start with a registered prefix")
        if route["surface"] not in surfaces:
            _fail(problems, where, f"route {route['path']}: unknown surface '{route['surface']}'")
        if not FG_RE.match(route["fg"]):
            _fail(problems, where, f"route {route['path']}: fg must be FG-01..FG-21")
        if not CT_RE.match(route["ct"]):
            _fail(problems, where, f"route {route['path']}: ct must be CT-01..CT-21")
        if not route["cli"].strip():
            _fail(problems, where, f"route {route['path']}: cli command required (CK-11)")
        if route["auth"] not in ALLOWED_AUTH:
            _fail(problems, where, f"route {route['path']}: auth '{route['auth']}' not registered")
        if method in ("post", "patch", "delete") and route["idempotent"] is not True:
            _fail(problems, where, f"route {route['path']}: write methods must be idempotent=true (manual 2.2)")
    return problems


def run_validate(root: Path | None = None) -> int:
    """CLI entry: `openchatctl contract validate` (CK-01)."""
    model = load_contract_model(root)
    problems = validate_contract_sources(model)
    if problems:
        print(f"contract validate: CK-01 FAILED, {len(problems)} problem(s), exit 4")
        for p in problems:
            print(f"  - {p}")
        return 4
    print("contract validate: OK (CK-01)")
    print(f"  contract {model.contract_version}, event contract v{model.event_contract_version}")
    print(f"  surfaces: {', '.join(sorted(model.openapi))}")
    print(f"  shared schema defs: {len(model.all_defs())}, error codes: {len(model.error_codes())}, "
          f"event types: {len(model.event_types())}, allowlisted routes: {len(model.allowlist_routes())}")
    return 0
