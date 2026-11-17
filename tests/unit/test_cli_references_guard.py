"""运维文案 / 控制台里点名的 CLI 命令必须真实注册（D-A-236）。

CK-10 守「allowlist 接口 ↔ CLI 命令」，但它只看注册表本身；**文案里写的命令**没有任何判据。
实测缺陷：控制台「服务器设置」页曾指引运维执行 `openchatctl admin storage show`，该命令从未注册
（注册表里只有 `admin login`），照做只会得到退出码 2——用户界面把不存在的入口当成现有能力。

判据：
1. 运维面（控制台源码 / `deploy/` / README / 升级备份、备份恢复、发布文档）出现的
   `openchatctl <命令>` 必须命中 `commands.COMMAND_NAMES`；
2. 扫描面非平凡（条数下界 + 必含 `server health` / `dev check`）；
3. 虚构命令必须被判未注册（自证），内置入口 `help` 单列放行。

排除面：`docs/worklog.md` / `docs/working-notes.md` / `docs/decisions-auto.md` /
`docs/01-progress.md` 是只追加的过程日志（记录当时做过什么，不回改历史），不在运维面扫描范围内；
它们即使出现旧命令名也不构成「运维照做会失败」的指引。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

from openchatctl import commands as registry

REPO_ROOT = Path(__file__).resolve().parents[2]

CONSOLE_SRC = REPO_ROOT / "web" / "console" / "src"
DEPLOY_DIR = REPO_ROOT / "deploy"
OPERATOR_DOCS = (
    REPO_ROOT / "README.md",
    REPO_ROOT / "docs" / "upgrade-and-backup-guide.md",
    REPO_ROOT / "docs" / "backup-restore.md",
    REPO_ROOT / "docs" / "release.md",
)

# `openchatctl` 后最多接三个 ASCII 词（命令行名以空格分词），中文散文不会被匹配
REFERENCE = re.compile(r"openchatctl\s+([A-Za-z][\w.:/-]*(?:\s+[A-Za-z][\w.:/-]*){0,3})")
# 调度器内置入口（不经注册表，`openchatctl help <cmd>`）
BUILTINS = {"help"}
TRAILING = ".,;:!'\"`）)，。"


def registered_names() -> set[str]:
    return set(registry.COMMAND_NAMES)


def unregistered_refs(text: str, names: set[str]) -> list[str]:
    """返回文本里无法命中注册表的 `openchatctl <命令>` 引用（原样片段）。"""
    bad: list[str] = []
    for match in REFERENCE.finditer(text):
        tokens = [token.strip(TRAILING) for token in match.group(1).split()]
        tokens = [token for token in tokens if token]
        if not tokens or tokens[0] in BUILTINS:
            continue
        matched = False
        for size in range(min(3, len(tokens)), 0, -1):
            if " ".join(tokens[:size]) in names:
                matched = True
                break
        if not matched:
            bad.append(" ".join(tokens))
    return bad


def operator_surfaces() -> dict[str, str]:
    surfaces: dict[str, str] = {}
    for path in sorted(CONSOLE_SRC.rglob("*")):
        if path.is_file() and path.suffix in {".js", ".vue", ".html"}:
            surfaces[str(path.relative_to(REPO_ROOT))] = path.read_text(encoding="utf-8")
    if DEPLOY_DIR.is_dir():
        for path in sorted(DEPLOY_DIR.rglob("*")):
            if path.is_file() and path.suffix in {".sh", ".ps1", ".service", ".yaml", ".yml", ".md", ".env"}:
                surfaces[str(path.relative_to(REPO_ROOT))] = path.read_text(encoding="utf-8")
    for path in OPERATOR_DOCS:
        if path.is_file():
            surfaces[str(path.relative_to(REPO_ROOT))] = path.read_text(encoding="utf-8")
    return surfaces


class CliReferencesGuardTest(unittest.TestCase):
    def test_every_referenced_command_is_registered(self):
        names = registered_names()
        self.assertGreaterEqual(len(names), 70, "命令注册表规模异常偏小，守卫口径可疑")
        offenders = {}
        for where, text in operator_surfaces().items():
            bad = unregistered_refs(text, names)
            if bad:
                offenders[where] = bad
        self.assertEqual(
            offenders,
            {},
            "运维面点名了未注册的 CLI 命令（照做只会退出码 2）："
            + "; ".join(f"{where}: {', '.join(bad)}" for where, bad in sorted(offenders.items())),
        )

    def test_scan_is_not_trivial(self):
        names = registered_names()
        seen: set[str] = set()
        for text in operator_surfaces().values():
            for match in REFERENCE.finditer(text):
                seen.add(match.group(1).split()[0])
        self.assertGreaterEqual(len(seen), 3, "运维面命令引用过少，扫描可能写坏")
        for expected in ("server", "dev"):
            self.assertIn(expected, seen, f"扫描面漏掉了真实存在的 `openchatctl {expected} …` 引用")

    def test_fabricated_command_is_reported(self):
        names = registered_names()
        self.assertEqual(
            unregistered_refs("请执行 openchatctl admin storage show --json", names),
            ["admin storage show"],
        )
        self.assertEqual(unregistered_refs("openchatctl server health --json", names), [])

    def test_builtin_help_is_allowed(self):
        self.assertEqual(unregistered_refs("openchatctl help <cmd>", registered_names()), [])

    def test_chinese_prose_is_not_treated_as_a_command(self):
        self.assertEqual(unregistered_refs("openchatctl 业务命令注册表见下", registered_names()), [])


if __name__ == "__main__":
    unittest.main()
