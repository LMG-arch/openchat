"""`openchatctl dev trace <commit>` — traceability chain query (R73, manual 12.6).

Chain: commit → T 任务 → AC / CT / CFG / FR 引用 → 进度表 → CHANGELOG → tag
→ 发布产物. Every link is resolved from real repository state:

- T 任务编号 from the commit subject (`T-P<n>-<nn>: ...`) or, for merge
  commits, from the merged branch name (`feature/T-P<n>-<nn>-...`);
- AC / CT / CFG / FR references from the full commit message (R70 requires
  them in the body);
- progress-table row for that T id in docs/01-progress.md (status + AC
  column + acceptance evidence);
- CHANGELOG entry mentioning the T id (CHANGELOG.md, contracts/CHANGELOG.md
  when present);
- tags pointing at or containing the commit; the 发布产物 link exists only
  from the first release onwards, so at P0 an unreached tag link is
  reported as 「未发布」, not a break.

A broken link (no T id, no progress row, no CHANGELOG entry) is a CK-14
failure: exit 4. --json prints the resolved chain as data.

Exit codes: 0 chain intact, 2 usage, 4 broken chain.
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
from pathlib import Path

from .privacy import EXIT_CHECK_FAILED

EXIT_USAGE = 2
T_ID_RE = re.compile(r"T-P[0-8]-\d{2}")
REF_RE = re.compile(r"\b(?:AC-\d{1,2}A?|CT-\d{1,2}|CFG-\d{1,2}|FR-[A-Z]+(?:-\d{3})?|H\d{1,2})\b")
CHANGELOG_FILES = ("CHANGELOG.md", "contracts/CHANGELOG.md")


def _git(root: Path, *args: str) -> str:
    return subprocess.run(
        ["git", *args], cwd=root, check=True, capture_output=True,
    ).stdout.decode("utf-8", "replace")


def extract_task_id(subject: str) -> str | None:
    match = T_ID_RE.search(subject)
    return match.group(0) if match else None


def extract_refs(message: str) -> list[str]:
    return sorted(set(REF_RE.findall(message)))


def progress_row(root: Path, task_id: str) -> dict | None:
    path = root / "docs" / "01-progress.md"
    if not path.exists():
        return None
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.startswith(f"| {task_id} "):
            continue
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if len(cells) < 6:
            return None
        return {"状态": cells[2], "关联": cells[4], "验收结果": cells[5]}
    return None


def changelog_entry(root: Path, task_id: str) -> list[str]:
    hits: list[str] = []
    for rel in CHANGELOG_FILES:
        path = root / rel
        if not path.exists():
            continue
        text = path.read_text(encoding="utf-8")
        for line in text.splitlines():
            if task_id in line:
                hits.append(f"{rel}: {line.strip()[:100]}")
    return hits


def trace_commit(commit: str, root: Path) -> tuple[dict, list[str]]:
    """Returns (chain, broken_links). Broken links empty = chain intact."""
    subject = _git(root, "log", "-1", "--pretty=%s", commit).strip()
    body = _git(root, "log", "-1", "--pretty=%b", commit)
    task_id = extract_task_id(subject)
    chain: dict = {"commit": _git(root, "rev-parse", commit).strip()[:12],
                   "subject": subject}
    broken: list[str] = []
    if task_id is None:
        broken.append(f"提交备注无可回溯 T 任务编号（R70/R73）: '{subject[:80]}'")
        chain.update({"T 任务": None, "编号引用": [], "进度表": None,
                      "CHANGELOG": [], "tag": [],
                      "发布产物": "未追溯（首链已断）"})
        return chain, broken
    chain["T 任务"] = task_id
    chain["编号引用"] = extract_refs(subject + "\n" + body)

    row = progress_row(root, task_id)
    chain["进度表"] = row
    if row is None:
        broken.append(f"进度表无 {task_id} 行（docs/01-progress.md 断链）")

    entries = changelog_entry(root, task_id)
    chain["CHANGELOG"] = entries
    if not entries:
        broken.append(f"CHANGELOG 无 {task_id} 条目（R74 断链）")

    tags = [t for t in _git(root, "tag", "--contains", commit).splitlines() if t]
    chain["tag"] = tags
    chain["发布产物"] = tags or "未发布（P0 无 tag，链到此为止，非断链）"
    return chain, broken


def run_trace(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    positional = [a for a in argv if not a.startswith("-")]
    if not positional:
        print("usage: openchatctl dev trace <commit> [--json]", file=sys.stderr)
        return EXIT_USAGE
    commit = positional[0]
    try:
        chain, broken = trace_commit(commit, repo)
    except subprocess.CalledProcessError:
        print(f"dev trace: 无法解析提交 '{commit}'（不存在或仓库不可用）", file=sys.stderr)
        return EXIT_USAGE
    if "--json" in argv:
        print(json.dumps({"chain": chain, "broken": broken},
                         ensure_ascii=False, indent=2))
    else:
        print(f"dev trace {chain['commit']}: {chain['subject']}")
        print(f"  T 任务  : {chain.get('T 任务')}")
        print(f"  编号引用: {', '.join(chain.get('编号引用') or []) or '（无）'}")
        row = chain.get("进度表")
        if row:
            print(f"  进度表  : {row['状态']} | 关联 {row['关联']} | 验收: {row['验收结果'][:60]}")
        entries = chain.get("CHANGELOG") or []
        for e in entries:
            print(f"  CHANGELOG: {e}")
        print(f"  tag     : {', '.join(chain['tag']) or '（无）'}")
        print(f"  发布产物: {chain['发布产物']}")
    if broken:
        print(f"dev trace: 断链 {len(broken)} 处, exit 4（R73: 断链即 CK-14 失败）")
        for b in broken:
            print(f"  - {b}")
        return EXIT_CHECK_FAILED
    print("dev trace: 链完整（commit → T → 编号 → 进度表 → CHANGELOG → tag）")
    return 0
