"""CK-12 compatibility diff against contracts/compat.baseline.json.

The baseline snapshot is generator-owned (manual 3.6); `contract diff` never
edits it. Breaking changes (manual 7.1 destructive-change list) exit 4 and
require: version bump + contracts/CHANGELOG.md entry + new baseline via
`openchatctl contract baseline`.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

from .model import contracts_dir, ContractModel, load_contract_model

BASELINE_NAME = "compat.baseline.json"  # 所在目录由 CFG-62 `OCH_CONTRACTS_DIR` 决定


def _diff_route(before: dict | None, after: dict | None, key: str) -> list[tuple[str, str]]:
    out = []
    if before is None and after is not None:
        out.append(("additive", f"route added: {key}"))
    elif before is not None and after is None:
        out.append(("breaking", f"route removed: {key} (manual 7.1)"))
    elif before != after:
        out.append(("breaking", f"route changed: {key}: {before} -> {after}"))
    return out


def _diff_schema(before: dict | None, after: dict | None, key: str) -> list[tuple[str, str]]:
    out = []
    if before is None and after is not None:
        out.append(("additive", f"schema def added: {key}"))
        return out
    if before is not None and after is None:
        out.append(("breaking", f"schema def removed: {key} (manual 7.1)"))
        return out
    if before.get("kind") != after.get("kind"):
        out.append(("breaking", f"schema def kind changed: {key}: {before.get('kind')} -> {after.get('kind')}"))
        return out
    if "enum_values" in before or "enum_values" in after:
        removed = set(before.get("enum_values", [])) - set(after.get("enum_values", []))
        added = set(after.get("enum_values", [])) - set(before.get("enum_values", []))
        if removed:
            out.append(("breaking", f"enum values removed in {key}: {sorted(removed)} (manual 7.1)"))
        if added:
            out.append(("additive", f"enum values added in {key}: {sorted(added)}"))
        return out
    fields_before = before.get("fields", {})
    fields_after = after.get("fields", {})
    for field_name in sorted(set(fields_before) - set(fields_after)):
        out.append(("breaking", f"field removed: {key}.{field_name} (manual 7.1)"))
    for field_name in sorted(set(fields_after) - set(fields_before)):
        out.append(("additive", f"field added: {key}.{field_name}"))
    for field_name in sorted(set(fields_before) & set(fields_after)):
        if fields_before[field_name] != fields_after[field_name]:
            out.append(("breaking",
                        f"field type changed: {key}.{field_name}: "
                        f"{fields_before[field_name]} -> {fields_after[field_name]} (manual 7.1)"))
    req_added = set(after.get("required", [])) - set(before.get("required", []))
    req_removed = set(before.get("required", [])) - set(after.get("required", []))
    if req_added:
        out.append(("breaking", f"required fields added in {key}: {sorted(req_added)} (manual 7.1)"))
    if req_removed:
        out.append(("additive", f"required fields relaxed in {key}: {sorted(req_removed)}"))
    return out


def _diff_errors(before: dict | None, after: dict | None, key: str) -> list[tuple[str, str]]:
    out = []
    if before is None and after is not None:
        out.append(("additive", f"error code added: {key}"))
        return out
    if before is not None and after is None:
        out.append(("breaking", f"error code removed: {key} (manual 7.1)"))
        return out
    if before != after:
        changed = {k for k in set(before) | set(after) if before.get(k) != after.get(k)}
        out.append(("breaking", f"error code semantics changed: {key}: fields {sorted(changed)} (manual 7.1)"))
    return out


def _diff_events(before: dict | None, after: dict | None, key: str) -> list[tuple[str, str]]:
    out = []
    if before is None and after is not None:
        out.append(("additive", f"event type added: {key}"))
        return out
    if before is not None and after is None:
        out.append(("breaking", f"event type removed: {key} (manual 7.1)"))
        return out
    for field_name in ("group", "version"):
        if before.get(field_name) != after.get(field_name):
            out.append(("breaking",
                        f"event {field_name} changed: {key}: {before.get(field_name)} -> "
                        f"{after.get(field_name)} (manual 7.1)"))
    if before.get("summary") != after.get("summary"):
        out.append(("additive", f"event summary changed: {key} (text only)"))
    return out


def diff_fingerprints(before: dict, after: dict) -> list[tuple[str, str]]:
    out: list[tuple[str, str]] = []
    for key in sorted(set(before["routes"]) | set(after["routes"])):
        out += _diff_route(before["routes"].get(key), after["routes"].get(key), key)
    for key in sorted(set(before["schema_defs"]) | set(after["schema_defs"])):
        out += _diff_schema(before["schema_defs"].get(key), after["schema_defs"].get(key), key)
    for key in sorted(set(before["error_codes"]) | set(after["error_codes"])):
        out += _diff_errors(before["error_codes"].get(key), after["error_codes"].get(key), key)
    for key in sorted(set(before["event_types"]) | set(after["event_types"])):
        out += _diff_events(before["event_types"].get(key), after["event_types"].get(key), key)
    if sorted(before["prefixes"]) != sorted(after["prefixes"]):
        out.append(("breaking", "registered prefixes changed (manual 2.1 forbids new prefixes)"))
    if before["event_contract_version"] != after["event_contract_version"]:
        out.append(("breaking", "event contract version changed; envelope semantics must be re-reviewed"))
    return out


def baseline_path(root: Path) -> Path:
    """兼容性基线所在路径（随 CFG-62 `OCH_CONTRACTS_DIR` 定位契约源目录）。"""
    return contracts_dir(Path(root)) / BASELINE_NAME


def load_baseline(root: Path) -> dict | None:
    path = baseline_path(root)
    if not path.exists():
        return None
    return json.loads(path.read_text(encoding="utf-8"))


def write_baseline(model: ContractModel) -> dict:
    fingerprint = model.fingerprint()
    payload = {
        "comment": "已发布兼容性基线快照（手册 3.6）。仅生成器更新，禁止人工编辑；"
                   "`openchatctl contract diff` 与本文件比对，破坏性变更需登记 contracts/CHANGELOG.md "
                   "并升主版本。",
        "generated_from_contract_version": model.contract_version,
        **fingerprint,
    }
    path = baseline_path(model.root)
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
                    encoding="utf-8")
    return payload


def run_diff(root: Path | None = None) -> int:
    model = load_contract_model(root)
    baseline = load_baseline(model.root)
    if baseline is None:
        print(f"contract diff: {baseline_path(model.root)} missing; "
              f"run `openchatctl contract baseline` once")
        return 4
    current = model.fingerprint()
    for key in ("generated_from_contract_version", "comment"):
        baseline.pop(key, None)
    changes = diff_fingerprints(baseline, current)
    breaking = [msg for kind, msg in changes if kind == "breaking"]
    additive = [msg for kind, msg in changes if kind == "additive"]
    for msg in additive:
        print(f"  ~ additive: {msg}")
    if breaking:
        print(f"contract diff: CK-12 FAILED, {len(breaking)} breaking change(s), exit 4")
        for msg in breaking:
            print(f"  - breaking: {msg}")
        print("Required: version bump + contracts/CHANGELOG.md entry + new baseline via "
              "`openchatctl contract baseline` (manual 7.1 / R15).")
        return 4
    print(f"contract diff: OK (no unregistered breaking changes vs baseline; "
          f"{len(additive)} additive change(s) logged above)")
    return 0


def run_baseline(root: Path | None = None) -> int:
    model = load_contract_model(root)
    payload = write_baseline(model)
    print(f"contract baseline: wrote {baseline_path(model.root)} "
          f"from contract {payload['generated_from_contract_version']} "
          f"({len(payload['routes'])} routes, {len(payload['schema_defs'])} schema defs, "
          f"{len(payload['error_codes'])} error codes, {len(payload['event_types'])} event types)")
    return 0


if __name__ == "__main__":
    sys.exit(run_diff())
