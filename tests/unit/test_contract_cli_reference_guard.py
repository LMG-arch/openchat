"""contracts/ 契约源里点名的 openchatctl 命令必须真实注册（D-A-253）。

`test_cli_references_guard.py`（D-A-236）把「文案点名的 CLI 命令必须真实注册」固化为判据，
实测抓到真实缺陷（控制台文案指引 `openchatctl admin storage show`，注册表只有 `admin login`）。
但它的扫描面只有**运维面**：`web/console/src` / `deploy/` / README / 运维文档 ——
**`contracts/` 契约源自己**从未在扫描面内。

而契约源是会点名命令的：`contracts/privacy.yaml` 写「`openchatctl privacy scan`（第二道）」、
`contracts/CHANGELOG.md` 写「`openchatctl contract generate` 后 `contract check` 逐字节复现」、
`contracts/compat.baseline.json` 写「`openchatctl contract diff` 与本文件比对」。
契约是唯一真相源，写错命令名时门禁全绿，照着契约做发布校验的人只拿到退出码 2
（与 D-A-236 抓到的形态完全同源，只是主体从「控制台文案」换成了「契约文档」）。

判据口径（宁窄不宽，同 D-A-236 / 251 / 252）：
- 只扫 `contracts/` **源**（排除 `contracts/generated/`，生成物是派生物）；
- 只认 `` `openchatctl ...` `` 反引号片段（散文里的裸提及不参与 —— 与 D-A-247 的同一取舍：
  不能归因到具体子命令的碎片按它判红等于逼人删掉正确说明）；
- 命令名取反引号内容的前两个词（`privacy scan` / `contract generate`），与注册表逐字比对。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

from openchatctl import commands as registry

REPO_ROOT = Path(__file__).resolve().parents[2]
CONTRACTS = REPO_ROOT / "contracts"
GENERATED = CONTRACTS / "generated"

# 反引号里的 openchatctl 命令片段
INLINE = re.compile(r"`(openchatctl\s+[^`]+)`")

REQUIRED_COMMANDS = {
    "contract generate",   # contracts/CHANGELOG.md（反引号包裹，可归因）
    "contract diff",       # contracts/compat.baseline.json（反引号包裹，可归因）
}
# `privacy scan` 在 contracts/privacy.yaml 里是**裸提及**（无反引号）：
# 「# 预提交钩子（第一道）、openchatctl privacy scan（第二道）、CI 复核（第三道）、」
# 按 D-A-247 的取舍，无法归因到具体子命令的散文片段不参与判定——
# 若强行按它判红，等于逼人删掉正确说明。它在注册表中的存在性由下面的显式断言承担。


def registered_names() -> set[str]:
    return set(registry.COMMAND_NAMES)


def command_of(fragment: str) -> str:
    """`openchatctl contract generate` → `contract generate`（取前两个词）。"""
    words = fragment.split()
    return " ".join(words[1:3])


def contract_sources() -> list[Path]:
    files: list[Path] = []
    for pattern in ("*.yaml", "*.json", "*.md"):
        files.extend(CONTRACTS.rglob(pattern))
    return sorted(p for p in files if GENERATED not in p.parents and p.is_file())


def scan_references() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for path in contract_sources():
        rel = path.relative_to(REPO_ROOT).as_posix()
        for match in INLINE.finditer(path.read_text(encoding="utf-8")):
            found.setdefault(command_of(match.group(1)), set()).add(rel)
    return found


class ContractCliReferenceGuardTest(unittest.TestCase):
    def test_every_referenced_command_is_registered(self):
        names = registered_names()
        unregistered = {
            command: where for command, where in scan_references().items() if command not in names
        }
        rendered = "; ".join(
            f"{command} @ {', '.join(sorted(where)[:2])}"
            for command, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"契约源点名了未注册命令：{rendered}")

    def test_scan_is_not_trivial(self):
        references = scan_references()
        self.assertGreaterEqual(
            len(references), 2, "契约源命令引用扫描面过小：" + str(sorted(references))
        )
        missing = REQUIRED_COMMANDS - set(references)
        self.assertEqual(missing, set(), "扫描未覆盖活体命令引用：" + str(sorted(missing)))
        self.assertGreaterEqual(len(registered_names()), 60, "命令注册表规模异常")
        self.assertTrue(GENERATED.is_dir(), "generated/ 目录不存在，排除理由需复核")

    def test_bare_mention_still_names_a_real_command(self):
        # 裸提及不进判定集，但它点名的命令本身必须真实存在（否则说明散文本身在说谎）
        self.assertIn("privacy scan", registered_names())

    def test_bare_mention_outside_backticks_is_not_judged(self):
        # 散文里的裸提及不参与（与 D-A-247 同一取舍）：routes.allowlist.yaml 的
        # 「openchatctl 命令（CK-11 一一对应）」无法归因到具体子命令，按它判红等于逼人删正确说明
        self.assertEqual(INLINE.findall("由 openchatctl 命令（CK-11 一一对应）承接"), [])
        self.assertEqual(
            INLINE.findall("执行 `openchatctl privacy scan`（第二道）"),
            ["openchatctl privacy scan"],
        )

    def test_fabricated_command_is_reported(self):
        names = registered_names()
        self.assertNotIn("contract fabricated-probe", names)
        self.assertEqual(
            command_of("openchatctl contract fabricated-probe --json"),
            "contract fabricated-probe",
        )
        self.assertEqual(command_of("openchatctl privacy scan"), "privacy scan")


if __name__ == "__main__":
    unittest.main()
