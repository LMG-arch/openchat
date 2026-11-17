"""临时探测：docs/ 下的 /api/... 字面量有多少未登记（用于判断是否需要守卫）。"""
from __future__ import annotations

import re
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
data = yaml.safe_load((ROOT / "contracts" / "routes.allowlist.yaml").read_text(encoding="utf-8"))


def norm(p: str) -> str:
    p = re.sub(r"\{[^}]*\}", "{}", p)
    p = p.split("?")[0]
    return re.sub(r"/+", "/", p).rstrip("/") or "/"


registered = {norm(str(r["path"])) for r in data["routes"]}
LIT = re.compile(r"/api/(?:server|app|agent|group|relay|admin)/v1[A-Za-z0-9_\-./{}]*")
EXCLUDE = {"01-progress.md", "working-notes.md", "decisions-auto.md", "worklog.md", "blockers.md"}
found: dict[str, set[str]] = {}
for path in sorted((ROOT / "docs").glob("*.md")):
    if path.name in EXCLUDE:
        continue
    for m in LIT.finditer(path.read_text(encoding="utf-8")):
        p = norm(m.group(0))
        if p.count("/") < 4:
            continue
        found.setdefault(p, set()).add(path.name)
bad = {p: w for p, w in found.items() if p not in registered}
print("total distinct:", len(found), "unregistered:", len(bad))
for p, w in sorted(bad.items()):
    print(" -", p, "@", ", ".join(sorted(w)))
