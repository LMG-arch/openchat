"""CK-14 夹具共用的 seed SHA 卫生（D-A-393）。

历史内容闸（D-A-317）扫描 baseline 之后提交的每个 `+` 行；每个夹具都会把 seed
SHA 写进 `docs/privacy-history-content-baseline.json`，再在下一个提交里提交它。
随机 40 位十六进制 SHA 约 0.25%/次含手机号形态片段（实测 `privacy.scan_text`
2000 次命中 5 次），会让「干净夹具应判绿」的对照判据随机假红。

这里在写基线之前先把 seed 提交 amend 到「基线文档零命中」：换 committer date
即换 SHA。上限内找不到干净 SHA 直接抛错（fail-closed，绝不把脏 SHA 写进夹具）。
CK-13 生产判据本身不改——SHA 豁免会削弱真实泄漏扫描面。
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy  # noqa: E402

_MAX_ATTEMPTS = 20


def baseline_document(sha: str) -> str:
    """与各夹具一致的基线文档形态（键顺序固定，便于判据复算）。"""
    return json.dumps({
        "baseline_commit": sha,
        "recorded_at": "2026-11-19",
        "known_pre_baseline_hits": 0,
    })


def _head_sha(repo: Path) -> str:
    done = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=repo,
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    if done.returncode != 0:
        raise AssertionError(f"rev-parse HEAD 失败: {done.stderr}")
    return done.stdout.strip()


def _amend(repo: Path, attempt: int) -> None:
    env = dict(os.environ)
    env["GIT_COMMITTER_DATE"] = f"2026-11-19T00:00:{attempt:02d}+0800"
    done = subprocess.run(
        ["git", "commit", "-q", "--amend", "--no-edit", "--no-verify"], cwd=repo,
        env=env, capture_output=True, text=True, encoding="utf-8", errors="replace",
    )
    if done.returncode != 0:
        raise AssertionError(f"seed amend 失败: {done.stderr}")


def clean_seed_sha(repo: Path) -> str:
    """返回一个基线文档不触发任何 CK-13 规则的 seed SHA。"""
    try:
        rules = privacy.load_rules(repo)
    except FileNotFoundError:
        rules = privacy.load_rules(REPO_ROOT)
    for attempt in range(_MAX_ATTEMPTS):
        sha = _head_sha(repo)
        if not privacy.scan_text(baseline_document(sha), rules):
            return sha
        _amend(repo, attempt)
    raise AssertionError(
        f"{_MAX_ATTEMPTS} 次修正 seed SHA 仍撞隐私规则（D-A-393）；"
        "不得把脏 SHA 写进夹具")
