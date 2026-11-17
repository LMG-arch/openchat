"""CK-02 generated-artifact check: byte reproduction + manifest hash audit.

1. Regenerate everything with generated_at pinned to the committed manifest's
   value and compare all files byte-for-byte against contracts/generated/.
2. Verify every on-disk generated file matches the sha256 recorded in the
   manifest (belt and braces: catches edits even if regeneration diverges for
   an unrelated reason).

Exit 4 on any mismatch (manual 3.4: hand edits are CK-02 failures).
"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path

from .generate import build_generation, generated_dir
from .model import load_contract_model
from .validate import validate_contract_sources


def run_check(root: Path | None = None) -> int:
    root = Path(root) if root else None
    model = load_contract_model(root)
    problems = validate_contract_sources(model)
    if problems:
        print("contract check: CK-01 validation failed (exit 4)")
        for p in problems:
            print(f"  - {p}")
        return 4

    gen_dir = generated_dir(model.root)
    manifest_path = gen_dir / "manifest.json"
    if not gen_dir.is_dir():
        # CFG-63 可覆盖生成物目录：目录不存在时必须点名**实际**路径与变量，
        # 否则运维只会看到「144 个文件全部缺失」这类无法定位的噪声（D-A-233）。
        print(f"contract check: generated dir does not exist: {gen_dir}"
              f"{_override_hint()} ; run `openchatctl contract generate` first")
        return 4
    if not manifest_path.exists():
        print(f"contract check: {manifest_path} missing; run `openchatctl contract generate` first")
        return 4
    # strip the leading '#' comment block before parsing the JSON body
    text = manifest_path.read_text(encoding="utf-8")
    manifest = json.loads(text.split("#\n", 1)[-1]) if text.startswith("#") else json.loads(text)

    generated_at = manifest.get("generated_at")
    import os
    os.environ["SOURCE_DATE_EPOCH"] = _epoch_from_utc(generated_at)
    expected = build_generation(model, generated_at)

    mismatches: list[str] = []
    on_disk = {}
    for path in sorted(gen_dir.rglob("*")):
        if path.is_file():
            rel = path.relative_to(gen_dir).as_posix()
            on_disk[rel] = path.read_bytes()

    for rel, data in sorted(expected.items()):
        if rel not in on_disk:
            mismatches.append(f"missing generated file: {rel}")
        elif on_disk[rel] != data:
            mismatches.append(f"content differs from regeneration: {rel}")
    for rel in sorted(on_disk):
        if rel not in expected:
            mismatches.append(f"unexpected file not produced by generator: {rel}")

    recorded: dict = manifest.get("files", {})
    for rel, data in sorted(on_disk.items()):
        digest = hashlib.sha256(data).hexdigest()
        if rel in recorded and recorded[rel] != digest:
            mismatches.append(f"manifest sha256 mismatch (file modified by hand?): {rel}")
    for rel in sorted(recorded):
        if rel not in on_disk:
            mismatches.append(f"manifest lists missing file: {rel}")

    if mismatches:
        print(f"contract check: CK-02 FAILED, {len(mismatches)} problem(s), exit 4")
        for m in mismatches:
            print(f"  - {m}")
        print(f"{gen_dir} is read-only (manual 3.4). Change the contract sources "
              f"or the generator, then re-run `openchatctl contract generate`.")
        return 4
    print(f"contract check: OK ({len(on_disk)} generated files reproduce byte-identically; "
          f"manifest hashes verified)")
    return 0


def _override_hint() -> str:
    import os
    if os.environ.get("OCH_CONTRACTS_GENERATED_DIR", "").strip():
        return " (from OCH_CONTRACTS_GENERATED_DIR)"
    return ""


def _epoch_from_utc(stamp: str) -> str:
    import calendar
    import time as _time
    # manifest stamps look like 2026-11-14T12:34:56.000Z
    clean = stamp.replace("Z", "").split(".")[0]
    struct = _time.strptime(clean, "%Y-%m-%dT%H:%M:%S")
    return str(calendar.timegm(struct))
