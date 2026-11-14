"""Dependency-direction static check (plan v1.0.2 T-P0-02).

Two layers, both real:
1. Gradle layer: every project(':...') dependency must be in the allowed matrix.
2. Kotlin import layer: every `import openchat.*` in a module's sources must
   resolve to the module itself or to an allowed dependency.

Exit code 4 on any violation (CK convention), 0 when clean.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

from .modules import (
    ALLOWED_DEPS,
    MODULE_PACKAGES,
    REPO_ROOT,
    api_exposed_dependencies,
    declared_dependencies,
    declared_modules,
    owner_module_of_package,
)

_IMPORT_RE = re.compile(r"^\s*import\s+(openchat\.[\w.]+)", re.M)


def importable_modules(module: str) -> set[str]:
    """Modules whose Kotlin packages `module` may import: itself, its declared
    project deps (plan 3.3 matrix), and everything those deps transitively
    expose through Gradle api (api deps land on consumers' compile classpath)."""
    allowed = {module} | set(ALLOWED_DEPS.get(module, set()))
    frontier = list(declared_dependencies(module))
    while frontier:
        dep = frontier.pop()
        for exposed in api_exposed_dependencies(dep):
            if exposed not in allowed:
                allowed.add(exposed)
                frontier.append(exposed)
    return allowed


def check_gradle_layer(modules: list[str]) -> list[str]:
    problems: list[str] = []
    known = set(MODULE_PACKAGES)
    for module in modules:
        if module not in ALLOWED_DEPS:
            problems.append(f"{module}: not registered in ALLOWED_DEPS (add it to the plan-3.3 matrix first)")
            continue
        for dep in declared_dependencies(module):
            if dep not in known:
                problems.append(f"{module}: depends on unknown module {dep}")
            elif dep not in ALLOWED_DEPS[module]:
                problems.append(
                    f"{module}: dependency {dep} violates the direction matrix "
                    f"(allowed: {sorted(ALLOWED_DEPS[module]) or 'none'})"
                )
    return problems


def check_kotlin_import_layer(modules: list[str]) -> list[str]:
    problems: list[str] = []
    for module in modules:
        module_dir = REPO_ROOT.joinpath(*[p for p in module.split(":") if p])
        src = module_dir / "src"
        allowed = importable_modules(module)
        if not src.exists():
            continue
        for kt_file in src.rglob("*.kt"):
            text = kt_file.read_text(encoding="utf-8", errors="replace")
            for m in _IMPORT_RE.finditer(text):
                owner = owner_module_of_package(m.group(1))
                if owner is None:
                    problems.append(f"{kt_file.relative_to(REPO_ROOT)}: import {m.group(1)} does not map to any module")
                elif owner not in allowed:
                    problems.append(
                        f"{kt_file.relative_to(REPO_ROOT)}: import {m.group(1)} needs {owner} "
                        f"which is not a dependency of {module}"
                    )
    return problems


def run(argv: list[str]) -> int:
    modules = declared_modules()
    if not modules:
        print("check-deps: no modules declared in settings.gradle.kts")
        return 4
    problems = check_gradle_layer(modules) + check_kotlin_import_layer(modules)
    if problems:
        print(f"check-deps: {len(problems)} violation(s), exit 4")
        for p in problems:
            print(f"  - {p}")
        return 4
    print(f"check-deps: OK ({len(modules)} modules, direction matrix and Kotlin imports clean)")
    return 0


if __name__ == "__main__":
    sys.exit(run(sys.argv[1:]))
