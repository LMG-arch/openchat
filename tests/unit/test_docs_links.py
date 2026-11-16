"""Relative Markdown link integrity guard (T-P8-08 maintenance).

Every relative link in docs/ and the root policy files must resolve to an
existing file. External URLs, mail links and pure anchors are ignored.
Repo-root-relative links written from docs/ (``](server/...)``) are broken by
definition and are rejected here; use ``](../server/...)`` instead.
"""

from __future__ import annotations

import re
import unittest
import urllib.parse
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
ROOT_FILES = ("README.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md", "NOTICE")
LINK_PATTERN = re.compile(r"\[[^\]]*\]\(([^)]+)\)")


def _markdown_files() -> list[Path]:
    files = sorted(REPO_ROOT.glob("docs/**/*.md"))
    files.extend(REPO_ROOT / name for name in ROOT_FILES if (REPO_ROOT / name).exists())
    return files


def _relative_targets(path: Path) -> list[str]:
    targets: list[str] = []
    text = path.read_text(encoding="utf-8", errors="ignore")
    for raw in LINK_PATTERN.findall(text):
        target = raw.strip()
        if target.startswith(("http://", "https://", "mailto:", "#")):
            continue
        target = urllib.parse.unquote(target.split("#", 1)[0]).strip()
        if target:
            targets.append(target)
    return targets


class DocsRelativeLinkTest(unittest.TestCase):
    def test_all_relative_links_resolve(self) -> None:
        broken: list[str] = []
        for path in _markdown_files():
            for target in _relative_targets(path):
                resolved = (path.parent / target).resolve()
                if not resolved.exists():
                    broken.append(f"{path.relative_to(REPO_ROOT)} -> {target}")
        self.assertEqual(broken, [], "broken relative Markdown links: " + ", ".join(broken))

    def test_docs_do_not_use_repo_root_paths(self) -> None:
        offenders: list[str] = []
        for path in _markdown_files():
            if path.parent.name != "docs" and path.parent == REPO_ROOT:
                continue
            if path.parent != REPO_ROOT / "docs":
                continue
            for target in _relative_targets(path):
                first = target.split("/", 1)[0]
                if not target.startswith("..") and (REPO_ROOT / first).exists() and not (path.parent / first).exists():
                    offenders.append(f"{path.relative_to(REPO_ROOT)} -> {target}")
        self.assertEqual(
            offenders,
            [],
            "docs/ links must not be written repo-root-relative: " + ", ".join(offenders),
        )


if __name__ == "__main__":
    unittest.main()
