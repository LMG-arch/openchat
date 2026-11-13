"""CK-14 release / version-management compliance check (R69-R74, 12.5-12.7).

Real checks over the repository state:
- current branch matches the simplified Git Flow (main / develop /
  feature/T-P<phase>-<nn>-<slug> / release/v<semver> / hotfix/v<semver>-<slug>);
- every non-merge commit carries its T task ID (R70 commit format);
- every tag is a semantic version (R72);
- PR template with mandatory R71 fields exists.

Exit code 4 on any violation (CK-14 hard gate).
"""

from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

EXIT_CHECK_FAILED = 4

PR_TEMPLATE_PATH = Path(".github/PULL_REQUEST_TEMPLATE.md")
PR_TEMPLATE_REQUIRED_FIELDS = [
    "变更影响声明",
    "脱敏四道记录",
    "dev check",
    "回滚步骤",
    "评审人",
]

BRANCH_PATTERNS = [
    re.compile(r"^main$"),
    re.compile(r"^develop$"),
    re.compile(r"^feature/T-P[0-8]-\d{2}-[a-z0-9-]+$"),
    re.compile(r"^release/v\d+\.\d+\.\d+$"),
    re.compile(r"^hotfix/v\d+\.\d+\.\d+-[a-z0-9-]+$"),
]
COMMIT_MESSAGE_RE = re.compile(r"^(T-P[0-8]-\d{2}: .+|init:.+)")
TAG_RE = re.compile(r"^v\d+\.\d+\.\d+$")


def check_branch_name(branch: str) -> str | None:
    if any(p.match(branch) for p in BRANCH_PATTERNS):
        return None
    return f"分支名不符合简化 Git Flow（R69）: '{branch}'"


def check_commit_message(first_line: str) -> str | None:
    if COMMIT_MESSAGE_RE.match(first_line):
        return None
    return f"提交备注缺少 T 任务编号或格式不符（R70）: '{first_line[:80]}'"


def check_tag(tag: str) -> str | None:
    if TAG_RE.match(tag):
        return None
    return f"tag 非语义化版本（R72）: '{tag}'"


def git_output(root: Path, *args: str) -> str:
    return subprocess.run(
        ["git", *args], cwd=root, check=True, capture_output=True,
    ).stdout.decode("utf-8", "replace")


def run_release_check(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    as_json = "--json" in argv
    problems: list[str] = []

    branch = git_output(repo, "rev-parse", "--abbrev-ref", "HEAD").strip()
    failure = check_branch_name(branch)
    if failure:
        problems.append(failure)

    # R70: one commit = one T task, message carries its T ID. Merge commits are
    # exempt (the feature branch name carries the T ID).
    log = git_output(repo, "log", "--no-merges", "--pretty=%H%x00%s").strip("\0\n")
    for record in log.splitlines():
        if not record:
            continue
        sha, subject = record.split("\0", 1)
        failure = check_commit_message(subject)
        if failure:
            problems.append(f"{sha[:12]}: {failure}")

    tags = [t for t in git_output(repo, "tag").splitlines() if t]
    for tag in tags:
        failure = check_tag(tag)
        if failure:
            problems.append(failure)

    template = repo / PR_TEMPLATE_PATH
    if not template.exists():
        problems.append(f"缺少 PR 模板（R71）: {PR_TEMPLATE_PATH}")
    else:
        body = template.read_text(encoding="utf-8")
        for field in PR_TEMPLATE_REQUIRED_FIELDS:
            if field not in body:
                problems.append(f"PR 模板缺少必填字段（R71）: {field}")

    if as_json:
        import json
        print(json.dumps({
            "ck": "CK-14",
            "branch": branch,
            "tags": tags,
            "problems": problems,
        }, ensure_ascii=False, indent=2))
    else:
        print(f"release check (CK-14): branch '{branch}', {len(tags)} tag(s)")
        if problems:
            print(f"release check: FAILED, {len(problems)} problem(s), exit 4")
            for p in problems:
                print(f"  - {p}")
        else:
            print("release check: OK")
    return EXIT_CHECK_FAILED if problems else 0


def main(argv: list[str]) -> int:  # pragma: no cover - wiring helper
    return run_release_check(argv)


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main(sys.argv[1:]))
