"""Standalone CK runners for the quality-gate framework (T-P0-05).

- CK-07  docs sync      : docs/api route entries <-> routes.allowlist.yaml
- CK-08  anti-patterns  : static forbidden-capability keyword scan (manual R11, P46+)
- CK-10  completeness   : every allowlisted route has docs entry + CLI command + CT id

All runners are real checks over the repo state; an empty allowlist yields a
zero-report pass, which is legitimate at P0 because no interface is
implemented yet (R75: unimplemented capabilities must never be registered).
"""

from __future__ import annotations

import json
import re
from functools import lru_cache
from pathlib import Path

from .contractgen.model import load_contract_model
from .contractgen.validate import validate_contract_sources

EXIT_CHECK_FAILED = 4

RULES_JSON = Path(__file__).with_name("forbidden_capabilities.json")
CODE_EXTENSIONS = {".py", ".kt", ".kts", ".java", ".ts", ".tsx", ".js", ".jsx"}


@lru_cache(maxsize=1)
def load_forbidden_capability_rules() -> list[tuple[str, re.Pattern[str]]]:
    """Manual R11 forbidden-capability keyword table (data file, not code,
    so the scanner never matches its own rule definitions)."""
    data = json.loads(RULES_JSON.read_text(encoding="utf-8"))
    return [(p["label"], re.compile(p["regex"], re.I)) for p in data["patterns"]]


def route_doc_rel(route: dict) -> str:
    slug = route["path"].strip("/").replace("/", "-").replace("{", "").replace("}", "")
    return f"docs/api/routes/{route['method'].lower()}-{slug}.md"


def run_docs_sync(root: Path | None = None) -> int:
    """CK-07: docs/api route entries and the allowlist must describe the same set."""
    repo = root or Path.cwd()
    model = load_contract_model(repo)
    problems = validate_contract_sources(model)
    routes = model.allowlist_routes()
    routes_dir = repo / "docs" / "api" / "routes"
    existing = sorted(p.relative_to(repo).as_posix() for p in routes_dir.glob("*.md"))
    required = sorted(route_doc_rel(r) for r in routes)
    missing = [p for p in required if p not in existing]
    orphan = [p for p in existing if p not in required]
    if problems:
        problems = [f"CK-07 前置契约校验失败: {p}" for p in problems]
    if missing:
        problems += [f"CK-07 已登记接口缺少文档条目: {p}" for p in missing]
    if orphan:
        problems += [f"CK-07 文档条目未登记进白名单: {p}" for p in orphan]
    if problems:
        print("docs sync (CK-07): FAILED, exit 4")
        for p in problems:
            print(f"  - {p}")
        return EXIT_CHECK_FAILED
    print(f"docs sync (CK-07): OK ({len(routes)} route entries required, {len(existing)} present)")
    return 0


def run_antipattern_scan(root: Path | None = None) -> int:
    """CK-08: static forbidden-capability scan over code files (R11 / P46+)."""
    repo = root or Path.cwd()
    hits: list[tuple[str, int, str]] = []
    scanned = 0
    for ext_dir in ("server", "app", "web", "tools"):
        base = repo / ext_dir
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if path.suffix not in CODE_EXTENSIONS or not path.is_file():
                continue
            scanned += 1
            try:
                text = path.read_text(encoding="utf-8")
            except UnicodeDecodeError:
                continue
            for line_no, line in enumerate(text.splitlines(), start=1):
                for _label, pattern in load_forbidden_capability_rules():
                    if pattern.search(line):
                        hits.append((path.relative_to(repo).as_posix(), line_no, line.strip()))
    if hits:
        print("anti-pattern scan (CK-08): FAILED, exit 4")
        for f, n, s in hits:
            print(f"  - {f}:{n}: {s[:120]}")
        return EXIT_CHECK_FAILED
    print(f"anti-pattern scan (CK-08): OK ({scanned} code files, no forbidden capability)")
    return 0


def run_route_completeness(root: Path | None = None) -> int:
    """CK-10: every allowlisted route needs docs entry + CLI command + CT id."""
    repo = root or Path.cwd()
    model = load_contract_model(repo)
    problems = validate_contract_sources(model)
    routes = model.allowlist_routes()
    routes_dir = repo / "docs" / "api" / "routes"
    for route in routes:
        rel = route_doc_rel(route)
        if not (repo / rel).exists():
            problems.append(f"CK-10 接口缺文档条目: {route['method'].upper()} {route['path']} -> {rel}")
        if not route.get("cli"):
            problems.append(f"CK-10 接口缺 CLI 命令登记: {route['method'].upper()} {route['path']}")
        if not route.get("ct"):
            problems.append(f"CK-10 接口缺 CT 编号: {route['method'].upper()} {route['path']}")
    if problems:
        print("route completeness (CK-10): FAILED, exit 4")
        for p in problems:
            print(f"  - {p}")
        return EXIT_CHECK_FAILED
    print(f"route completeness (CK-10): OK ({len(routes)} allowlisted route(s) all documented / CLI-mapped / CT-tagged)")
    return 0
