"""docs/ 里可运行的 `openchatctl ...` 命令行，其**旗标**必须已在 CLI 注册（D-A-247）。

D-A-236 守住「文档点名的 CLI **命令**必须真实注册」（真实缺陷：文案指引
`openchatctl admin storage show`，注册表只有 `admin login`，照做必然退出码 2）。
同一族的另一半仍然敞开：**旗标**。`docs/deployment.md` 里的
`openchatctl server info --server <base_url> --json` 是运维唯一的实测依据，若把 `--json`
写成 `--jsno`、或写一个从未注册过的 `--verify`，门禁全绿而运维只会拿到用法错误（退出码 2），
且第一反应是怀疑服务端而不是文档。

判据口径：
- 扫描面 `docs/*.md`，排除四份纯过程日志（记载历史轮次与探针，属过程证据不是使用说明）；
- **只认「可运行命令行」**：反引号片段必须以 `openchatctl` 开头，片段内的 `--flag` 才算引用。
  裸写 `` `--status` ``（选项表 / 历史叙述里逐个列旗标）不算命令行证据——那类片段无法安全
  归因到具体子命令，按它判红会逼人删掉正确的说明（D-A-237 / D-A-245 同口径：宁窄不宽）；
- 注册面：`tools/openchatctl/openchatctl/*.py` 的 `_OPTIONS` 键与 `add_argument("--x")`；
- **不反向要求**「每个已注册旗标都要在文档出现」：完整旗标表由 `openchatctl help` 承担。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DOCS = REPO_ROOT / "docs"
CLI_DIR = REPO_ROOT / "tools" / "openchatctl" / "openchatctl"
# 纯过程日志：记载历史轮次与虚构探针，属过程证据而非使用说明（新增条目必须写明理由）
PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
}
FLAG = re.compile(r"(?<![\w-])(--[a-z][a-z0-9-]*)")
# 反引号片段；只取以 `openchatctl` 开头的「可运行命令行」
CODE_SPAN = re.compile(r"`([^`\n]+)`")
# 扫描面必须覆盖到的活体旗标（deployment.md 的真实实测命令，防判据退化为恒真）
REQUIRED_FLAGS = {"--server", "--json"}


def registered_flags() -> set[str]:
    flags: set[str] = set()
    for path in sorted(CLI_DIR.glob("*.py")):
        text = path.read_text(encoding="utf-8")
        # _OPTIONS 表键：`"--server": ("server", "value")`
        flags |= set(re.findall(r'^\s*"(--[a-z][a-z0-9-]*)"\s*:\s*\(', text, re.M))
        # argparse 注册（若有）
        flags |= set(re.findall(r'add_argument\(\s*[\'"](--[a-z][a-z0-9-]*)[\'"]', text))
    return flags


def invocation_spans() -> list[tuple[str, str]]:
    """返回 (文档名, 命令行片段) 列表，仅限以 openchatctl 开头的反引号片段。"""
    spans: list[tuple[str, str]] = []
    for path in sorted(DOCS.glob("*.md")):
        if path.name in PROCESS_LOGS:
            continue
        for match in CODE_SPAN.finditer(path.read_text(encoding="utf-8")):
            span = match.group(1).strip()
            if span.startswith("openchatctl"):
                spans.append((path.name, span))
    return spans


def documented_flags() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for doc, span in invocation_spans():
        for flag in FLAG.findall(span):
            found.setdefault(flag, set()).add(doc)
    return found


class DocsCliFlagsGuardTest(unittest.TestCase):
    def test_every_documented_flag_is_registered(self):
        known = registered_flags()
        unregistered = {
            flag: where for flag, where in documented_flags().items() if flag not in known
        }
        rendered = "; ".join(
            f"{flag} @ {', '.join(sorted(where)[:3])}"
            for flag, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"文档命令行用了未注册的旗标：{rendered}")

    def test_scan_is_not_trivial(self):
        spans = invocation_spans()
        flags = documented_flags()
        known = registered_flags()
        self.assertGreaterEqual(len(spans), 3, "openchatctl 命令行样本过少，判据可能恒真")
        self.assertGreaterEqual(len(known), 60, "CLI 旗标注册面异常，口径需复核")
        self.assertEqual(
            REQUIRED_FLAGS - set(flags),
            set(),
            "扫描未覆盖 deployment.md 的活体旗标：" + ", ".join(sorted(REQUIRED_FLAGS - set(flags))),
        )
        for name in PROCESS_LOGS:
            self.assertTrue((DOCS / name).exists(), f"排除项 {name} 不存在，排除理由需复核")

    def test_bare_flag_mentions_are_not_treated_as_invocations(self):
        # 选项表 / 历史叙述里逐个列旗标（`--status`、`--token`）不是可运行命令行，不参与判定
        spans = invocation_spans()
        for _doc, span in spans:
            self.assertTrue(span.startswith("openchatctl"))
        # known-issues.md 里 `--token` 是「已按规格移除」的历史说明，不带 openchatctl 前缀
        self.assertNotIn(
            "known-issues.md",
            {doc for _flag, where in documented_flags().items() for doc in where},
        )

    def test_fabricated_flag_is_detectable(self):
        known = registered_flags()
        self.assertNotIn("--jsno", known)
        self.assertNotIn("--fabricated-probe", known)
        # 片段解析：只取 openchatctl 开头的片段，旗标逐字取出
        sample = "openchatctl server info --server <base_url> --json"
        self.assertEqual(FLAG.findall(sample), ["--server", "--json"])
        self.assertEqual(FLAG.findall("openchatctl server health ..."), [])


if __name__ == "__main__":
    unittest.main()
