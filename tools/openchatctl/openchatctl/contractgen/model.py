"""Contract source loading and validation (manual section 3 / CK-01).

contracts/ is the single source of truth; this module parses it and reports
every violation (missing files, invalid schema, broken $ref, unregistered
error code / event type, allowlist mismatch). Zero third-party assumptions
beyond PyYAML + jsonschema, which live in the toolchain directory.
"""

from __future__ import annotations

import json
import os
import re
from dataclasses import dataclass, field
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator

REPO_ROOT = Path(__file__).resolve().parents[4]


def _resolve_dir(root: Path, env_name: str, default: Path) -> Path:
    """CFG-62 / CFG-63（KI-018 / D-A-232）：目录可由环境变量覆盖，空值取字典默认值。

    相对路径按仓库根解析；绝对路径原样使用。读取点本身只做路径解析，
    配置有效性（源目录必须存在、生成物目录不得与源目录相同）由
    `load_contract_model` 统一前置检查并点名变量。
    """
    raw = os.environ.get(env_name, "").strip()
    path = Path(raw) if raw else default
    return path if path.is_absolute() else Path(root) / path


def contracts_dir(root: Path) -> Path:
    """契约源目录（CFG-62 `OCH_CONTRACTS_DIR`，默认 `contracts/`）。"""
    return _resolve_dir(Path(root), "OCH_CONTRACTS_DIR", Path("contracts"))


def generated_dir(root: Path) -> Path:
    """契约生成物目录（CFG-63 `OCH_CONTRACTS_GENERATED_DIR`，默认 `contracts/generated/`）。"""
    return _resolve_dir(Path(root), "OCH_CONTRACTS_GENERATED_DIR", Path("contracts") / "generated")


OPENAPI_SURFACES = {
    "app": "openchat.app.v1.yaml",
    "agent": "openchat.agent.v1.yaml",
    "admin": "openchat.admin.v1.yaml",
    "server": "openchat.server.v1.yaml",
    "relay": "openchat.relay.v1.yaml",
}
ASYNCAPI_FILE = "openchat.events.v1.yaml"

ALLOWED_PREFIXES = [
    "/api/server/v1",
    "/api/app/v1",
    "/api/agent/v1",
    "/ws/agent/v1",
    "/api/group/v1",
    "/api/relay/v1",
    "/api/admin/v1",
]
ALLOWED_METHODS = {"get", "post", "patch", "delete"}  # PUT not used in v1 (manual 2.2)
ALLOWED_AUTH = {"none", "session", "agent_credential", "admin", "relay_credential"}
ERROR_CLASSES = {
    "input": "1xxx",
    "auth": "2xxx",
    "permission": "3xxx",
    "conflict": "4xxx",
    "capacity": "5xxx",
    "dependency": "6xxx",
    "platform": "7xxx",
}
ERROR_CODE_RE = re.compile(r"^OCH-([1-7])([0-9]{3})$")
EVENT_TYPE_RE = re.compile(r"^([a-z][a-z0-9_]*)\.([a-z][a-z0-9_]*)$")
SEMVER_RE = re.compile(r"^[0-9]+\.[0-9]+\.[0-9]+$")
REF_RE = re.compile(r"^([^#]+\.json)#/\$defs/([A-Za-z][A-Za-z0-9]*)$")

ALLOWLIST_ROUTE_FIELDS = {
    "method", "path", "surface", "fg", "ct", "cli", "idempotent", "auth",
}
FG_RE = re.compile(r"^FG-[0-9]{2}$")
CT_RE = re.compile(r"^CT-[0-9]{2}$")


class ContractError(Exception):
    pass


@dataclass
class ContractModel:
    root: Path
    contract_version: str
    event_contract_version: int
    schemas: dict[str, dict] = field(default_factory=dict)   # file stem -> schema doc
    openapi: dict[str, dict] = field(default_factory=dict)   # surface -> doc
    asyncapi: dict | None = None
    errors_doc: dict | None = None
    events_doc: dict | None = None
    allowlist_doc: dict | None = None

    # ---- loading -----------------------------------------------------------

    def load(self) -> list[str]:
        """Parse every source file; returns problems (non-fatal parse errors)."""
        problems: list[str] = []

        def load_yaml(path: Path) -> dict | None:
            try:
                return yaml.safe_load(path.read_text(encoding="utf-8"))
            except Exception as exc:  # yaml errors are data problems, not crashes
                problems.append(f"{path.name}: YAML parse error: {exc}")
                return None

        def load_json(path: Path) -> dict | None:
            try:
                return json.loads(path.read_text(encoding="utf-8"))
            except Exception as exc:
                problems.append(f"{path.name}: JSON parse error: {exc}")
                return None

        base = contracts_dir(self.root)
        version = load_yaml(base / "version.yaml") or {}
        self.contract_version = str(version.get("contract_version", ""))
        self.event_contract_version = version.get("event_contract_version")

        for path in sorted((base / "schemas").glob("*.schema.json")):
            doc = load_json(path)
            if doc is not None:
                self.schemas[path.name.removesuffix(".schema.json")] = doc

        for surface, filename in OPENAPI_SURFACES.items():
            doc = load_yaml(base / "openapi" / filename)
            if doc is not None:
                self.openapi[surface] = doc

        self.asyncapi = load_yaml(base / "asyncapi" / ASYNCAPI_FILE)
        self.errors_doc = load_yaml(base / "errors.yaml")
        self.events_doc = load_yaml(base / "events.yaml")
        self.allowlist_doc = load_yaml(base / "routes.allowlist.yaml")
        return problems

    # ---- cross-file accessors ----------------------------------------------

    def resolve_def(self, ref: str) -> tuple[str, str] | None:
        """`file.schema.json#/$defs/Name` -> (schema stem, def name)."""
        m = REF_RE.match(ref)
        if not m:
            return None
        stem = Path(m.group(1)).name.removesuffix(".schema.json")
        return (stem, m.group(2))

    def get_def(self, stem: str, name: str) -> dict | None:
        doc = self.schemas.get(stem)
        if doc is None:
            return None
        return doc.get("$defs", {}).get(name)

    def all_defs(self) -> list[tuple[str, str, dict]]:
        out = []
        for stem in sorted(self.schemas):
            for name in sorted(self.schemas[stem].get("$defs", {})):
                out.append((stem, name, self.schemas[stem]["$defs"][name]))
        return out

    def def_kotlin_name(self, stem: str, name: str) -> str:
        return name  # $defs names are globally unique and PascalCase already

    def error_codes(self) -> list[dict]:
        return list((self.errors_doc or {}).get("errors", []))

    def event_types(self) -> list[tuple[str, str, int, str]]:
        """(group, event_id, version, summary) sorted by id."""
        out = []
        groups = (self.events_doc or {}).get("groups", {})
        for group in sorted(groups):
            for ev in groups[group].get("events", []):
                out.append((group, ev["id"], int(ev["version"]), ev.get("summary", "")))
        return sorted(out, key=lambda t: t[1])

    def allowlist_routes(self) -> list[dict]:
        return list((self.allowlist_doc or {}).get("routes", []))

    def allowlist_prefixes(self) -> list[str]:
        return list((self.allowlist_doc or {}).get("prefixes", []))

    def openapi_operations(self) -> list[tuple[str, str, str, dict]]:
        """(surface, method, path, operation) for every registered operation."""
        out = []
        for surface in sorted(self.openapi):
            paths = self.openapi[surface].get("paths") or {}
            for path in sorted(paths):
                item = paths[path]
                for method in sorted(item):
                    if method in ALLOWED_METHODS:
                        out.append((surface, method, path, item[method]))
        return out

    def fingerprint(self) -> dict:
        """Canonical structure snapshot used by contract diff (CK-12)."""
        routes = {}
        for surface, method, path, op in self.openapi_operations():
            routes[f"{method.upper()} {path}"] = sorted(
                self.allowlist_route_meta(method, path)
            )
        schema_defs = {}
        for stem, name, definition in self.all_defs():
            schema_defs[f"{stem}.schema.json#/$defs/{name}"] = self._def_fingerprint(definition)
        error_codes = {}
        for err in self.error_codes():
            error_codes[err["code"]] = {
                "class": err["class"],
                "http_status": err["http_status"],
                "retryable": err["retryable"],
                "summary": err["summary"],
            }
        event_types = {}
        for group, event_id, version, summary in self.event_types():
            event_types[event_id] = {
                "group": group, "version": version, "summary": summary,
            }
        return {
            "contract_version": self.contract_version,
            "event_contract_version": self.event_contract_version,
            "prefixes": sorted(self.allowlist_prefixes()),
            "routes": routes,
            "schema_defs": schema_defs,
            "error_codes": error_codes,
            "event_types": event_types,
        }

    def allowlist_route_meta(self, method: str, path: str) -> list[str]:
        for route in self.allowlist_routes():
            if route["method"].lower() == method and route["path"] == path:
                return [route["fg"], route["ct"], route["cli"]]
        return []

    @staticmethod
    def _def_fingerprint(definition: dict) -> dict:
        kind = definition.get("type") or ("enum" if "enum" in definition else "unknown")
        out: dict = {"kind": kind}
        if "enum" in definition:
            out["enum_values"] = list(definition["enum"])
        if "properties" in definition:
            out["required"] = sorted(definition.get("required", []))
            out["fields"] = {}
            for prop, spec in sorted(definition["properties"].items()):
                out["fields"][prop] = _property_type_expr(spec)
        return out


def _property_type_expr(spec: dict) -> str:
    if "$ref" in spec:
        return spec["$ref"]
    if "anyOf" in spec:
        return "|".join(_property_type_expr(part) for part in spec["anyOf"])
    if "type" in spec:
        base = spec["type"]
        if base == "array":
            return f"array<{_property_type_expr(spec.get('items', {}))}>"
        return base
    return "unknown"


def load_contract_model(root: Path | None = None) -> ContractModel:
    root = Path(root) if root else REPO_ROOT
    source = contracts_dir(root)
    generated = generated_dir(root)
    if not source.is_dir():
        raise ContractError(f"OCH_CONTRACTS_DIR 指向的契约源目录不存在: {source}")
    if source.resolve() == generated.resolve():
        raise ContractError(
            "OCH_CONTRACTS_GENERATED_DIR 不得与 OCH_CONTRACTS_DIR 指向同一目录（生成物目录只读）")
    model = ContractModel(root=root, contract_version="", event_contract_version=None)
    problems = model.load()
    if problems:
        raise ContractError("; ".join(problems))
    return model
