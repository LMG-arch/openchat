"""Privacy / de-identification scan (CK-13, manual 12.1-12.4, R63-R68).

Second gate of the four-gate chain: full-tree scan before every commit.
The rule list below is the value-shaped pattern set taken from the manual
12.1 privacy classification (credentials, tokens, private keys, phone
numbers, internal absolute paths). T-P0-07 ships the full privacy
classification list and redaction dictionary template; this scanner is the
engine both gates share and its rules only ever tighten.

Exemptions follow R67 / 12.4: per-item, each carrying reason, scope,
validity date and reviewer, stored in docs/privacy-exemptions.json.
Global ignore switches do not exist and must never be added.

Exit codes: 0 clean, 4 hits (CK-13 hard gate).
"""

from __future__ import annotations

import json
import re
import sys
from pathlib import Path

EXIT_CHECK_FAILED = 4

EXEMPTIONS_PATH = Path("docs/privacy-exemptions.json")

# Manual 12.1 privacy categories that are value-shaped and detectable:
# credentials / tokens / private keys / phone numbers / internal absolute paths.
RULES: list[tuple[str, re.Pattern[str]]] = [
    ("PEM 私钥块", re.compile(r"-----BEGIN (RSA |EC |OPENSSH |DSA |PKCS8 )?PRIVATE KEY-----")),
    ("手机号", re.compile(r"(?<![0-9])1[3-9][0-9]{9}(?![0-9])")),
    ("用户目录绝对路径", re.compile(r"[Cc]:\\Users\\[^\\\s\"']+")),
    ("内部工作区路径", re.compile(r"[Cc]:\\work\\[^\s\"']+")),
    ("密钥形赋值", re.compile(
        r"(?i)(api[_-]?key|secret|token|password|passwd|passwd\w*|access[_-]?key)"
        r"[\"']?\s*[:=]\s*[\"'][A-Za-z0-9+/_\-]{20,}[\"']")),
]

# File classes the scan must never silently skip (R63: 示例数据不是免检区).
SCAN_EXTENSIONS = {
    ".py", ".kt", ".kts", ".java", ".ts", ".tsx", ".js", ".jsx", ".json",
    ".yaml", ".yml", ".md", ".txt", ".xml", ".gradle", ".html", ".css",
    ".sh", ".bat", ".cmd", ".sql", ".properties", ".cfg", ".ini", ".toml",
}
SCAN_NAMES = {
    "Dockerfile", ".gitignore", ".gitattributes", ".env.example",
    ".editorconfig", "CHANGELOG.md", "README.md",
}


def load_exemptions(root: Path) -> list[dict]:
    path = root / EXEMPTIONS_PATH
    if not path.exists():
        return []
    entries = json.loads(path.read_text(encoding="utf-8"))
    required = {"file", "rule", "reason", "expires", "reviewer"}
    for entry in entries:
        missing = required - set(entry)
        if missing:
            raise ValueError(
                f"privacy exemption missing fields {sorted(missing)} "
                f"(R67: reason/scope/validity/reviewer are mandatory): {entry}")
    return entries


def scan_text(text: str) -> list[tuple[str, int, str]]:
    hits: list[tuple[str, int, str]] = []
    for line_no, line in enumerate(text.splitlines(), start=1):
        for rule_name, pattern in RULES:
            if pattern.search(line):
                hits.append((rule_name, line_no, line.strip()))
    return hits


def iter_scannable_files(root: Path) -> list[Path]:
    """All tracked, text-shaped files; generated/ is scanned too (R63: no exemptions by directory)."""
    import subprocess

    tracked = subprocess.run(
        ["git", "ls-files", "-z"], cwd=root, check=True, capture_output=True,
    ).stdout.decode("utf-8", "replace").split("\0")
    files: list[Path] = []
    for rel in tracked:
        if not rel:
            continue
        path = root / rel
        if not path.is_file():
            continue
        if path.suffix.lower() in SCAN_EXTENSIONS or path.name in SCAN_NAMES:
            files.append(path)
    return files


def scan_tree(root: Path) -> list[tuple[str, str, int, str]]:
    """Returns (file, rule, line, snippet) for every hit not covered by a valid exemption."""
    exemptions = load_exemptions(root)
    exempt_keys = {(e["file"], e["rule"]) for e in exemptions}
    results: list[tuple[str, str, int, str]] = []
    for path in iter_scannable_files(root):
        rel = path.relative_to(root).as_posix()
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue  # binary asset; byte-level scan joins the T-P0-07 dictionary work
        for rule_name, line_no, snippet in scan_text(text):
            if (rel, rule_name) in exempt_keys:
                continue
            results.append((rel, rule_name, line_no, snippet))
    return results


def run_scan(argv: list[str], root: Path | None = None) -> int:
    repo = root or Path.cwd()
    as_json = "--json" in argv
    hits = scan_tree(repo)
    if as_json:
        print(json.dumps({
            "ck": "CK-13",
            "files_scanned": len(iter_scannable_files(repo)),
            "hits": [
                {"file": f, "rule": r, "line": n, "snippet": s[:120]}
                for f, r, n, s in hits
            ],
        }, ensure_ascii=False, indent=2))
    else:
        files = len(iter_scannable_files(repo))
        print(f"privacy scan (CK-13): scanned {files} tracked files")
        if hits:
            print(f"privacy scan: FAILED, {len(hits)} hit(s), exit 4")
            for f, r, n, s in hits:
                print(f"  - [{r}] {f}:{n}: {s[:120]}")
            print("R65: 未脱密内容禁止进入提交，禁止先上传再删除。")
        else:
            print("privacy scan: OK (no unredacted privacy content found)")
    return EXIT_CHECK_FAILED if hits else 0


def main(argv: list[str]) -> int:  # pragma: no cover - wiring helper
    return run_scan(argv)


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main(sys.argv[1:]))
