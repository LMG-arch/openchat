"""Contract pipeline tests for T-P0-03 (manual 3 / CK-01 / CK-02 / CK-12).

Run with the toolchain interpreter:
  set PYTHONPATH=D:\\work\\openchat\\tools\\openchatctl;D:\\work\\toolchain\\pylib
  D:\\tools\\python313\\python.exe -m unittest discover -s tests\\contract -v

Covers, per plan 10.1 step 3 (failure-first + guard-failure cases):
- CK-01 source validation is green on the repo and catches broken sources;
- generation is byte-reproducible (deterministic codegen);
- CK-02 detects hand-edited generated files (guard failure);
- unknown optional fields never fail validation (appendix D / manual 2.9);
- CK-12 diff classifies breaking vs additive changes.
"""

from __future__ import annotations

import copy
import json
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))
sys.path.insert(0, os.environ.get("OCH_PYLIB", "D:/work/toolchain/pylib"))

from jsonschema import Draft202012Validator  # noqa: E402
from referencing import Registry, Resource  # noqa: E402

from openchatctl.contractgen import check as contract_check  # noqa: E402
from openchatctl.contractgen import generate as contract_generate  # noqa: E402
from openchatctl.contractgen.diff import diff_fingerprints, write_baseline  # noqa: E402
from openchatctl.contractgen.model import load_contract_model  # noqa: E402
from openchatctl.contractgen.validate import validate_contract_sources  # noqa: E402

PINNED_STAMP = "2026-11-14T00:00:00.000Z"


def temp_contract_root() -> str:
    return tempfile.mkdtemp(prefix="och-contracts-")


def copy_contracts_to(root: Path) -> None:
    shutil.copytree(REPO_ROOT / "contracts", root / "contracts")


def make_temp_copy() -> Path:
    root = Path(temp_contract_root())
    copy_contracts_to(root)
    return root


class ValidateSourcesTest(unittest.TestCase):
    def test_repo_sources_validate_clean(self):
        model = load_contract_model(REPO_ROOT)
        self.assertEqual(validate_contract_sources(model), [])

    def test_guard_envelope_missing_required_field_fails(self):
        root = make_temp_copy()
        schema_path = root / "contracts" / "schemas" / "event-envelope.schema.json"
        doc = json.loads(schema_path.read_text(encoding="utf-8"))
        del doc["$defs"]["EventEnvelope"]["properties"]["server_cursor"]
        schema_path.write_text(json.dumps(doc, ensure_ascii=False, indent=2), encoding="utf-8")
        problems = validate_contract_sources(load_contract_model(root))
        self.assertTrue(any("required field 'server_cursor' has no" in p or "server_cursor" in p
                            for p in problems), problems)

    def test_guard_error_code_wrong_segment_fails(self):
        root = make_temp_copy()
        errors_path = root / "contracts" / "errors.yaml"
        text = errors_path.read_text(encoding="utf-8")
        text = text.replace("  - code: OCH-4001\n    class: conflict",
                            "  - code: OCH-4001\n    class: input")
        errors_path.write_text(text, encoding="utf-8")
        problems = validate_contract_sources(load_contract_model(root))
        self.assertTrue(any("OCH-4001" in p and "segment" in p for p in problems), problems)

    def test_guard_event_type_group_mismatch_fails(self):
        root = make_temp_copy()
        events_path = root / "contracts" / "events.yaml"
        text = events_path.read_text(encoding="utf-8")
        text = text.replace("      - { id: message.recalled,", "      - { id: msg.recalled,")
        events_path.write_text(text, encoding="utf-8")
        problems = validate_contract_sources(load_contract_model(root))
        self.assertTrue(any("msg.recalled" in p for p in problems), problems)

    def test_guard_event_envelope_ref_broken_fails(self):
        root = make_temp_copy()
        events_path = root / "contracts" / "events.yaml"
        text = events_path.read_text(encoding="utf-8")
        text = text.replace(
            "envelope_ref: schemas/event-envelope.schema.json#/$defs/EventEnvelope",
            "envelope_ref: schemas/event-envelope.schema.json#/$defs/Missing")
        events_path.write_text(text, encoding="utf-8")
        problems = validate_contract_sources(load_contract_model(root))
        self.assertTrue(any("envelope_ref" in p for p in problems), problems)


class DeterminismTest(unittest.TestCase):
    def test_generation_is_byte_reproducible(self):
        root_a, root_b = make_temp_copy(), make_temp_copy()
        files_a = contract_generate.build_generation(
            load_contract_model(root_a), PINNED_STAMP)
        files_b = contract_generate.build_generation(
            load_contract_model(root_b), PINNED_STAMP)
        self.assertEqual(sorted(files_a), sorted(files_b))
        for rel in files_a:
            self.assertEqual(files_a[rel], files_b[rel], f"non-deterministic output: {rel}")
        self.assertIn("manifest.json", files_a)
        self.assertIn("kotlin/openchat/contracts/model/EventEnvelope.kt", files_a)

    def test_two_pinned_runs_write_identical_trees(self):
        root_a, root_b = make_temp_copy(), make_temp_copy()
        for root in (root_a, root_b):
            model = load_contract_model(root)
            contract_generate.write_generation(
                model, contract_generate.build_generation(model, PINNED_STAMP))
        a = {p.relative_to(Path(root_a)).as_posix(): p.read_bytes()
             for p in Path(root_a).rglob("*") if p.is_file()}
        b = {p.relative_to(Path(root_b)).as_posix(): p.read_bytes()
             for p in Path(root_b).rglob("*") if p.is_file()}
        self.assertEqual(a, b)


class GeneratedCheckGuardTest(unittest.TestCase):
    def test_check_green_after_generate(self):
        root = make_temp_copy()
        model = load_contract_model(root)
        contract_generate.write_generation(
            model, contract_generate.build_generation(model, PINNED_STAMP))
        self.assertEqual(contract_check.run_check(root), 0)

    def test_guard_hand_edited_generated_file_is_detected(self):
        root = make_temp_copy()
        model = load_contract_model(root)
        contract_generate.write_generation(
            model, contract_generate.build_generation(model, PINNED_STAMP))
        target = root / "contracts" / "generated" / "kotlin" / "openchat" / "contracts" \
            / "ApiVersions.kt"
        target.write_bytes(target.read_bytes().replace(b"CONTRACT_VERSION", b"HACKED_VERSION"))
        self.assertEqual(contract_check.run_check(root), 4)

    def test_guard_deleted_generated_file_is_detected(self):
        root = make_temp_copy()
        model = load_contract_model(root)
        contract_generate.write_generation(
            model, contract_generate.build_generation(model, PINNED_STAMP))
        (root / "contracts" / "generated" / "routes" / "routes.json").unlink()
        self.assertEqual(contract_check.run_check(root), 4)


class UnknownOptionalFieldsTest(unittest.TestCase):
    """附录 D / 手册 2.9：未知可选字段不报错（payload / meta 层）；
    信封与响应外壳顶层仍拒绝未知字段（结构受控）。"""

    @classmethod
    def setUpClass(cls):
        model = load_contract_model(REPO_ROOT)
        registry = Registry().with_resources([
            (doc["$id"], Resource.from_contents(doc))
            for doc in model.schemas.values()
        ])
        def validator_for(stem: str, def_name: str) -> Draft202012Validator:
            doc = model.schemas[stem]
            # wrapper carries the file's $id so relative cross-file refs resolve
            return Draft202012Validator(
                {"$ref": f"{doc['$id']}#/$defs/{def_name}"}, registry=registry)

        cls.envelope_validator = validator_for("event-envelope", "EventEnvelope")
        cls.meta_validator = validator_for("envelope", "Meta")

    def valid_envelope(self) -> dict:
        return {
            "event_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4e",
            "event_type": "message.recalled",
            "event_version": 1,
            "server_id": "srv-local-01",
            "occurred_at": "2026-11-14T08:30:00.123Z",
            "server_cursor": 4212,
            "recipient_account_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d4f",
            "actor_account_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d50",
            "source": "agent",
            "resource_type": "message",
            "resource_id": "01948a2b-7c3d-7f21-9d4e-8f0a1b2c3d51",
            "signature": "sig-1f2e3d",
            "trace_id": "req-9c8b7a",
            "payload": {"known_field": 1, "field_added_in_later_version": {"nested": True}},
        }

    def test_unknown_optional_payload_fields_do_not_error(self):
        envelope = self.valid_envelope()
        envelope["payload"]["brand_new_unknown_field"] = [1, 2, 3]
        envelope["payload"]["another_future_field"] = {"a": None}
        errors = list(self.envelope_validator.iter_errors(envelope))
        self.assertEqual(errors, [])

    def test_optional_payload_omitted_is_accepted(self):
        envelope = self.valid_envelope()
        del envelope["payload"]
        errors = list(self.envelope_validator.iter_errors(envelope))
        self.assertEqual(errors, [])

    def test_meta_unknown_field_does_not_error(self):
        meta = {"request_id": "req-1", "api_version": "v1",
                "meta_field_added_in_later_version": True}
        errors = list(self.meta_validator.iter_errors(meta))
        self.assertEqual(errors, [])

    def test_guard_envelope_unknown_top_level_field_is_rejected(self):
        envelope = self.valid_envelope()
        envelope["unknown_top_level_field"] = 1
        errors = list(self.envelope_validator.iter_errors(envelope))
        self.assertTrue(any("Additional properties" in e.message for e in errors), errors)

    def test_guard_envelope_missing_required_field_is_rejected(self):
        envelope = self.valid_envelope()
        del envelope["server_cursor"]
        errors = list(self.envelope_validator.iter_errors(envelope))
        self.assertTrue(any("server_cursor" in e.message for e in errors), errors)

    def test_guard_bad_source_enum_is_rejected(self):
        envelope = self.valid_envelope()
        envelope["source"] = "hacker"
        errors = list(self.envelope_validator.iter_errors(envelope))
        self.assertTrue(errors)


class DiffTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fingerprint = load_contract_model(REPO_ROOT).fingerprint()

    def test_identical_fingerprint_has_no_changes(self):
        self.assertEqual(diff_fingerprints(self.fingerprint, copy.deepcopy(self.fingerprint)), [])

    def test_guard_removed_event_type_is_breaking(self):
        after = copy.deepcopy(self.fingerprint)
        after["event_types"].pop("message.recalled")
        changes = diff_fingerprints(self.fingerprint, after)
        self.assertTrue(any(kind == "breaking" and "message.recalled" in msg
                            for kind, msg in changes), changes)

    def test_guard_renamed_schema_field_is_breaking(self):
        after = copy.deepcopy(self.fingerprint)
        envelope_key = "event-envelope.schema.json#/$defs/EventEnvelope"
        fields = after["schema_defs"][envelope_key]["fields"]
        fields["renamed_cursor"] = fields.pop("server_cursor")
        changes = diff_fingerprints(self.fingerprint, after)
        self.assertTrue(any(kind == "breaking" and "server_cursor" in msg
                            for kind, msg in changes), changes)

    def test_guard_new_required_field_is_breaking(self):
        after = copy.deepcopy(self.fingerprint)
        meta_key = "envelope.schema.json#/$defs/Meta"
        after["schema_defs"][meta_key]["required"].append("brand_new_required")
        after["schema_defs"][meta_key]["fields"]["brand_new_required"] = "string"
        changes = diff_fingerprints(self.fingerprint, after)
        self.assertTrue(any(kind == "breaking" and "brand_new_required" in msg
                            for kind, msg in changes), changes)

    def test_guard_removed_error_code_is_breaking(self):
        after = copy.deepcopy(self.fingerprint)
        after["error_codes"].pop("OCH-4002")
        changes = diff_fingerprints(self.fingerprint, after)
        self.assertTrue(any(kind == "breaking" and "OCH-4002" in msg
                            for kind, msg in changes), changes)

    def test_added_event_type_is_additive(self):
        after = copy.deepcopy(self.fingerprint)
        after["event_types"]["account.future_event"] = {"group": "account", "version": 1,
                                                        "summary": "新增可选事件"}
        changes = diff_fingerprints(self.fingerprint, after)
        self.assertTrue(changes)
        self.assertFalse(any(kind == "breaking" for kind, _ in changes), changes)

    def test_baseline_snapshot_roundtrip(self):
        root = make_temp_copy()
        model = load_contract_model(root)
        write_baseline(model)
        baseline = json.loads((root / "contracts" / "compat.baseline.json")
                              .read_text(encoding="utf-8"))
        baseline.pop("comment", None)
        baseline.pop("generated_from_contract_version", None)
        self.assertEqual(diff_fingerprints(baseline, model.fingerprint()), [])


if __name__ == "__main__":
    unittest.main()
