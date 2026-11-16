#!/usr/bin/env python3
"""Generate or verify SHA-256 checksums for openchat release artifacts.

Only the Python standard library is used. The tool never reads secrets and
never touches the network: it hashes the files it is pointed at and writes a
``sha256sum``-compatible listing.

Usage::

    python tools/release/checksums.py server/jvm/build/libs/openchat-server.jar
    python tools/release/checksums.py --output SHA256SUMS <file> [<file> ...]
    python tools/release/checksums.py --verify SHA256SUMS

Exit codes: 0 success, 1 verification failure, 2 usage / missing input.
"""

from __future__ import annotations

import argparse
import hashlib
import sys
from pathlib import Path
from typing import Iterable

CHUNK_BYTES = 1024 * 1024


def sha256_of(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(CHUNK_BYTES)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def display_path(path: Path, base: Path) -> str:
    """Return a forward-slash relative path when the file lives under ``base``."""
    resolved = path.resolve()
    try:
        return resolved.relative_to(base.resolve()).as_posix()
    except ValueError:
        return resolved.as_posix()


def build_entries(files: Iterable[str], base: Path) -> list[tuple[str, str]]:
    entries: list[tuple[str, str]] = []
    for raw in files:
        path = Path(raw)
        if not path.is_file():
            raise FileNotFoundError(f"not a regular file: {raw}")
        entries.append((display_path(path, base), sha256_of(path)))
    entries.sort(key=lambda item: item[0])
    return entries


def render(entries: Iterable[tuple[str, str]]) -> str:
    return "".join(f"{digest}  {name}\n" for name, digest in entries)


def verify(sums_file: Path) -> list[str]:
    problems: list[str] = []
    base = sums_file.resolve().parent
    for line in sums_file.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        parts = stripped.split("  ", 1)
        if len(parts) != 2 or len(parts[0]) != 64:
            problems.append(f"malformed line: {line!r}")
            continue
        expected, name = parts
        target = base / name
        if not target.is_file():
            problems.append(f"missing file: {name}")
            continue
        actual = sha256_of(target)
        if actual != expected.lower():
            problems.append(f"checksum mismatch: {name}")
    return problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Generate or verify SHA-256 release checksums")
    parser.add_argument("files", nargs="*", help="files to hash (generate mode)")
    parser.add_argument("--output", help="write the listing to this file instead of stdout")
    parser.add_argument("--input-dir", default=".", help="base directory for relative paths")
    parser.add_argument("--verify", metavar="SHA256SUMS", help="verify an existing checksum file")
    args = parser.parse_args(argv)

    if args.verify:
        sums_file = Path(args.verify)
        if not sums_file.is_file():
            print(f"error: checksum file not found: {args.verify}", file=sys.stderr)
            return 2
        problems = verify(sums_file)
        if problems:
            for problem in problems:
                print(problem, file=sys.stderr)
            return 1
        print(f"OK: {args.verify} verified")
        return 0

    if not args.files:
        print("error: no input files (use --verify for verification)", file=sys.stderr)
        return 2

    try:
        entries = build_entries(args.files, Path(args.input_dir))
    except FileNotFoundError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    text = render(entries)
    if args.output:
        Path(args.output).write_text(text, encoding="utf-8", newline="\n")
        print(f"wrote {len(entries)} checksum(s) to {args.output}")
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
