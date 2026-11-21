"""`docs/api/index.md` §1「文档地图」里的目标路径必须真实存在（D-A-355）。

`docs/api/index.md` 是 `docs/api/` 的入口导览，§1「文档地图」逐行告诉第三方要读哪些页面与
机器可读文件（`docs/events-guide.md`、`docs/error-codes.md`、`docs/version-migration.md`、
`docs/self-registration-guide.md`、`contracts/generated/docs/api/*.md`、`contracts/CHANGELOG.md` 等）。

既有 `tests/unit/test_api_index_link_guard.py` **只解析 `routes/*.md`**：其余手写链接
（`../events-guide.md` 等）与反引号里的仓库相对路径没有任何存在性判据。页面改名 / 删除后
既有门禁仍全绿，第三方点进去就是 404——入口页坏链是最容易被外部发现的缺陷。

判据口径（宁窄不宽）：
1. 只解析 `## 1.` 至 `## 2.` 之间的内容（文档地图）；
2. 相对 markdown 链接 `](...)`（排除 `http` / `#` 锚点）按 `docs/api/` 解析，必须存在；
3. 反引号路径形如 `contracts/…` / `docs/…` 且以 `.md` / `.yaml` / `.yml` / `.json` 结尾、
   不含 `*` 通配符，按仓库根解析，必须存在；
4. 活体：手写链接 ≥3、仓库相对路径 ≥6，且 `docs/events-guide.md` / `docs/error-codes.md` /
   `contracts/CHANGELOG.md` / `contracts/events.yaml` / `contracts/generated/docs/api/events.md`
   五个锚点两侧均在场，防句式改名后判据恒真；
5. 纯函数自证：幽灵路径必判红、合法路径放行。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX_DOC = REPO_ROOT / "docs" / "api" / "index.md"

SECTION_START = "## 1."
SECTION_END = "## 2."
MD_LINK = re.compile(r"\]\(([^)\s]+)\)")
CODE_PATH = re.compile(r"`((?:contracts|docs)/[^`\s]+\.(?:md|yaml|yml|json))`")

MIN_MD_LINKS = 3
MIN_CODE_PATHS = 6
LIVE_MD_ANCHORS = ("docs/events-guide.md", "docs/error-codes.md")
LIVE_CODE_ANCHORS = (
    "contracts/CHANGELOG.md",
    "contracts/events.yaml",
    "contracts/generated/docs/api/events.md",
)


def doc_map_section(text: str) -> str:
    """截取 §1 文档地图段落；段落边界缺失时抛断言（防解析失效后恒真）。"""
    start = text.find(SECTION_START)
    end = text.find(SECTION_END)
    if start < 0 or end <= start:
        raise AssertionError(f"index.md 缺少 §1/§2 段落边界：start={start}, end={end}")
    return text[start:end]


def markdown_targets(section: str) -> list[str]:
    """§1 里指向仓库内文件的相对 markdown 链接（排除外链与纯锚点）。"""
    targets: list[str] = []
    for raw in MD_LINK.findall(section):
        if raw.startswith(("http://", "https://", "#", "mailto:")):
            continue
        targets.append(raw.split("#", 1)[0])
    return [t for t in targets if t]


def code_paths(section: str) -> list[str]:
    """§1 反引号里以仓库为根的契约 / 文档路径（排除通配符写法）。"""
    return [p for p in CODE_PATH.findall(section) if "*" not in p]


def resolve_targets(md_targets: list[str], repo_paths: list[str]) -> dict[str, Path]:
    """把两类目标统一解析成绝对路径（markdown 相对 docs/api/，反引号相对仓库根）。"""
    resolved: dict[str, Path] = {}
    for target in md_targets:
        resolved[f"md:{target}"] = (INDEX_DOC.parent / target).resolve()
    for target in repo_paths:
        resolved[f"code:{target}"] = (REPO_ROOT / target).resolve()
    return resolved


def missing_targets(resolved: dict[str, Path]) -> list[str]:
    """纯函数：返回不存在的目标（保持稳定排序）。"""
    return sorted(key for key, path in resolved.items() if not path.is_file())


class ApiIndexDocMapLinksGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.text = INDEX_DOC.read_text(encoding="utf-8")
        self.section = doc_map_section(self.text)
        self.md_targets = markdown_targets(self.section)
        self.repo_paths = code_paths(self.section)

    def test_every_doc_map_target_exists(self) -> None:
        resolved = resolve_targets(self.md_targets, self.repo_paths)
        self.assertNotEqual({}, resolved, "§1 文档地图未解析到任何目标，判据可能已失效")
        self.assertEqual(
            [],
            missing_targets(resolved),
            "docs/api/index.md §1 文档地图存在指向不存在文件的路径（第三方点击即 404）",
        )

    def test_scan_surface_is_live_and_non_trivial(self) -> None:
        self.assertGreaterEqual(len(self.md_targets), MIN_MD_LINKS, "§1 相对 markdown 链接异常偏少")
        self.assertGreaterEqual(len(self.repo_paths), MIN_CODE_PATHS, "§1 仓库相对路径异常偏少")
        self.assertEqual(len(self.repo_paths), len(set(self.repo_paths)), "§1 仓库相对路径存在重复")

        joined_md = " ".join(self.md_targets)
        for anchor in LIVE_MD_ANCHORS:
            relative = "../" + anchor.split("/", 1)[1]
            self.assertIn(relative, joined_md, f"活体链接已不在 §1：{anchor}")
            self.assertTrue((REPO_ROOT / anchor).is_file(), f"活体链接指向的页面已不存在：{anchor}")
        for anchor in LIVE_CODE_ANCHORS:
            self.assertIn(anchor, self.repo_paths, f"活体路径已不在 §1：{anchor}")
            self.assertTrue((REPO_ROOT / anchor).is_file(), f"活体路径已不存在：{anchor}")

    def test_guard_detects_fabricated_paths(self) -> None:
        """纯函数自证：幽灵路径必判红，合法路径放行。"""
        good_md = ["../events-guide.md"]
        good_code = ["contracts/CHANGELOG.md"]
        resolved_good = resolve_targets(good_md, good_code)
        self.assertEqual([], missing_targets(resolved_good))

        ghost_md = ["../version-migration-ghost.md"]
        ghost_code = ["contracts/ghost-changelog.md"]
        resolved_bad = resolve_targets(ghost_md, ghost_code)
        missing = missing_targets(resolved_bad)
        self.assertIn("md:../version-migration-ghost.md", missing)
        self.assertIn("code:contracts/ghost-changelog.md", missing)
        self.assertEqual(2, len(missing))


if __name__ == "__main__":
    unittest.main()
