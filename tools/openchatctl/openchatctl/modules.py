"""Module graph for openchat: parse Gradle modules and enforce the dependency
direction from plan v1.0.2 section 3.3 / spec appendix B.

Only legal path: client / api-* / web-console -> server-core -> persistence / media / external adapters.
"""

from __future__ import annotations

import re
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]
SETTINGS_FILE = REPO_ROOT / "settings.gradle.kts"

# Gradle module path -> Kotlin root package. Single mapping source for the
# import scanner; new modules must be registered here and in ALLOWED below.
MODULE_PACKAGES: dict[str, str] = {
    ":contracts": "openchat.contracts",
    ":server:core": "openchat.core",
    ":server:registration": "openchat.registration",
    ":server:group": "openchat.group",
    ":server:governance": "openchat.governance",
    ":server:persistence-sqlite": "openchat.persistence",
    ":server:backup": "openchat.backup",
    ":server:jvm": "openchat.server.jvm",
    ":server:android": "openchat.server.android",
    ":api:app": "openchat.api.app",
    ":api:agent": "openchat.api.agent",
    ":api:admin": "openchat.api.admin",
    ":relay:client": "openchat.relay.client",
    ":relay:server": "openchat.relay.server",
    ":adapters:push": "openchat.adapters.push",
    ":adapters:media-asr": "openchat.adapters.mediaasr",
    ":client:android": "openchat.client.android",
    ":app:android": "openchat.app.android",
    ":tools:mock-agent": "openchat.mockagent",
}

# Allowed project() dependencies per module (plan 3.3 matrix).
# Conditional Android modules are listed for completeness; they are only built
# when an Android SDK is present (settings.gradle.kts).
# :server:core -> :adapters:media-asr follows plan 3.3's single legal path
# "server/core -> persistence / media / external adapters" (D-A-064); the adapter
# module itself still depends on contracts only, so the direction stays acyclic.
ALLOWED_DEPS: dict[str, set[str]] = {
    ":contracts": set(),
    ":server:core": {":contracts", ":server:persistence-sqlite", ":adapters:media-asr"},
    ":server:registration": {":contracts", ":server:core"},
    ":server:group": {":contracts", ":server:core"},
    ":server:governance": {":contracts", ":server:core"},
    ":server:persistence-sqlite": {":contracts"},
    ":server:backup": {":contracts", ":server:persistence-sqlite"},
    ":server:jvm": {
        ":contracts", ":server:core", ":server:registration", ":server:group",
        ":server:governance", ":server:persistence-sqlite",
        ":api:app", ":api:agent", ":api:admin",
        ":relay:server", ":adapters:push", ":adapters:media-asr", ":server:backup",
    },
    ":server:android": {":contracts", ":server:core"},
    ":api:app": {":contracts", ":server:core", ":server:registration"},
    ":api:agent": {":contracts", ":server:core", ":server:registration"},
    ":api:admin": {":contracts", ":server:core", ":server:governance"},
    ":relay:client": {":contracts"},
    ":relay:server": {":contracts"},
    ":adapters:push": {":contracts"},
    ":adapters:media-asr": {":contracts"},
    ":client:android": {":contracts"},
    # The packaging module is the only place allowed to assemble the single APK from
    # both sides (spec C34); it contains no business logic of its own (D-A-340).
    ":app:android": {":client:android", ":server:android"},
    ":tools:mock-agent": {":contracts"},
}

_INCLUDE_RE = re.compile(r'include\((?P<args>[^)]*)\)')
_INCLUDE_ARG_RE = re.compile(r'"(?P<path>:[\w:.-]+)"')
_PROJECT_DEP_RE = re.compile(r'project\("(?P<path>:[\w:.-]+)"\)')


def declared_modules() -> list[str]:
    """Module paths declared in settings.gradle.kts include() calls."""
    text = SETTINGS_FILE.read_text(encoding="utf-8")
    modules: list[str] = []
    for m in _INCLUDE_RE.finditer(text):
        for arg in _INCLUDE_ARG_RE.finditer(m.group("args")):
            modules.append(arg.group("path"))
    return modules


def declared_dependencies(module: str) -> list[str]:
    """project(':...') dependencies declared in the module's build.gradle.kts."""
    build_file = REPO_ROOT.joinpath(*[p for p in module.split(":") if p], "build.gradle.kts")
    if not build_file.exists():
        return []
    text = build_file.read_text(encoding="utf-8")
    # Ignore comments to avoid false positives.
    text = re.sub(r"//[^\n]*", "", text)
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return _PROJECT_DEP_RE.findall(text)


_API_DEP_RE = re.compile(r'\bapi\s*\(\s*project\("(?P<path>:[\w:.-]+)"\)\s*\)')


def api_exposed_dependencies(module: str) -> list[str]:
    """project(':...') dependencies the module exposes to its consumers via Gradle api.

    api dependencies land on consumers' compile classpath, so their Kotlin packages
    are importable downstream even though the consumer never declares them directly.
    """
    build_file = REPO_ROOT.joinpath(*[p for p in module.split(":") if p], "build.gradle.kts")
    if not build_file.exists():
        return []
    text = build_file.read_text(encoding="utf-8")
    text = re.sub(r"//[^\n]*", "", text)
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return _API_DEP_RE.findall(text)


def owner_module_of_package(package: str) -> str | None:
    """Map a Kotlin import like openchat.core.account to its owning module."""
    best: tuple[int, str] | None = None
    for module, root in MODULE_PACKAGES.items():
        if package == root or package.startswith(root + "."):
            if best is None or len(root) > best[0]:
                best = (len(root), module)
    return best[1] if best else None
