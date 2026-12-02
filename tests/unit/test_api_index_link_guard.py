"""`docs/api/index.md` 的**链接完整性**判据：索引里不得出现指向不存在页面的坏链（D-A-273）。

背景：`tests/unit/test_docs_api.py::test_index_references_every_route_doc` 只做**单向**检查——
「每个 allowlist 路由的页面文件名都出现在 index.md 文本里」。它不检查反方向：index.md 里
写出的每个链接是否指向**真实存在**的文件。

于是页面被删除、改名，或有人手工在索引里补一行时写错文件名，`test_docs_api` 仍全绿，
而第三方点进去就是 404。文档站入口的坏链是最容易被外部发现的缺陷——它不在任何门禁里。

实测取证（先测后施工）：在 `docs/api/index.md` 里插入一个指向
`routes/delete-api-app-v1-ghost-page.md` 的链接 → `test_docs_api` **10 项全部 OK**。

本判据只补**反向**（正向由既有 `test_index_references_every_route_doc` 承担），并保留
扫描面非平凡与活体断言，防止把索引删空后判据恒真。

判据：

1. index.md 里每个 `routes/*.md` 链接都必须指向真实存在的文件（坏链即判红并点名）；
2. 索引链接数必须达到页面规模量级，且必须包含一条已知在场链接（活体，防解析失效）；
3. 索引不得有空链接 / 纯锚点伪装的页面链接（`routes/` 后为空）；
4. 纯函数自证：坏链必须被判出、合法链必须放行（不依赖改仓库文件）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX_DOC = REPO_ROOT / "docs" / "api" / "index.md"
ROUTES_DIR = REPO_ROOT / "docs" / "api" / "routes"

# Markdown 链接与行内代码两种写法都会被文档站渲染，统一按这两类抽取
MD_LINK = re.compile(r"\]\((routes/[^)\s]+\.md)\)")
CODE_LINK = re.compile(r"`(routes/[^`\s]+\.md)`")

MIN_INDEX_LINKS = 100  # 当前 135 页；留余量但能识别「索引被删空 / 解析失效」


def index_targets(text: str) -> list[str]:
    """index.md 里引用到的 routes 相对路径（去重前，保留顺序）。"""
    return MD_LINK.findall(text) + CODE_LINK.findall(text)


def broken_links(targets: list[str], api_root: Path) -> list[str]:
    """指向不存在文件的链接。"""
    return sorted({t for t in targets if not (api_root / t).is_file()})


def dangling_dir_links(targets: list[str]) -> list[str]:
    """形如 `routes/` 或 `routes/.md` 的空链接（会渲染成 404 目录）。"""
    return sorted({t for t in targets if t in {"routes/", "routes/.md"} or t.endswith("/.md")})


CONTRACT_SOURCE_DECLARATION = re.compile(r"^.*契约唯一真相源.*`contracts/`.*$", re.MULTILINE)


def contract_source_problems(index_text: str) -> list[str]:
    """index.md 必须在同一行声明「契约唯一真相源 … `contracts/`」（D-A-504）。

    旧断言只要求全文出现 `contracts/`，普通链接即可满足；本函数把观察面收窄到
    第 4 类声明句，声明被删除或拆行时响亮失败。
    """
    if CONTRACT_SOURCE_DECLARATION.search(index_text):
        return []
    return ["index.md 未在同一行声明「契约唯一真相源 … `contracts/`」"]


class ApiIndexLinkGuardTest(unittest.TestCase):
    def setUp(self):
        self.text = INDEX_DOC.read_text(encoding="utf-8")
        self.targets = index_targets(self.text)

    def test_every_index_link_points_to_existing_page(self):
        self.assertEqual(
            contract_source_problems(self.text), [],
            "index.md 已不再声明「契约唯一真相源始终是 `contracts/`」",
        )
        broken = broken_links(self.targets, INDEX_DOC.parent)
        self.assertEqual(broken, [], "index.md 存在指向不存在页面的坏链（第三方点击即 404）：" + repr(broken))

    def test_contract_source_declaration_negative_selfcheck(self):
        live = "**契约唯一真相源始终是 `contracts/`**；本目录手工文档"
        self.assertEqual(contract_source_problems(live), [])
        bare = "更多契约见 contracts/ 目录"
        self.assertEqual(len(contract_source_problems(bare)), 1)
        no_code = "契约唯一真相源始终是 contracts/"
        self.assertEqual(len(contract_source_problems(no_code)), 1)
        split = "契约唯一真相源\n始终是 `contracts/`"
        self.assertEqual(len(contract_source_problems(split)), 1)

    def test_index_surface_is_not_trivial_and_alive(self):
        unique = set(self.targets)
        self.assertGreaterEqual(
            len(unique), MIN_INDEX_LINKS, "index.md 解析到的页面链接过少，判据可能已失效：" + str(len(unique))
        )
        live = "routes/get-api-app-v1-conversations.md"
        self.assertIn(live, unique, "活体链接已不在索引：" + live)
        self.assertTrue((INDEX_DOC.parent / live).is_file(), "活体链接指向的页面已不存在：" + live)
        # 索引覆盖的页面数不应明显少于磁盘页面数（漏索引由 test_docs_api 正向判据承担，
        # 这里只防「索引大面积损坏」这种恒真失效）
        on_disk = {f"routes/{p.name}" for p in ROUTES_DIR.glob("*.md")}
        self.assertGreaterEqual(len(unique), len(on_disk) * 0.9,
                                "索引覆盖页面数远少于磁盘页面数：" + f"{len(unique)} vs {len(on_disk)}")

    def test_no_empty_or_directory_links(self):
        empty = [t for t in self.targets if not t.startswith("routes/") or len(t) <= len("routes/")]
        self.assertEqual(dangling_dir_links(self.targets) + empty, [],
                         "index.md 出现空链接 / 目录链接")

    def test_broken_link_detection_is_self_proving(self):
        """纯函数自证：坏链必须被判出，合法链必须放行。"""
        api_root = INDEX_DOC.parent
        good = "routes/get-api-app-v1-conversations.md"
        bad = "routes/delete-api-app-v1-ghost-page.md"
        self.assertEqual(broken_links([good], api_root), [])
        self.assertEqual(broken_links([good, bad], api_root), [bad])
        self.assertEqual(dangling_dir_links(["routes/.md"]), ["routes/.md"])
        self.assertEqual(dangling_dir_links([good]), [])


if __name__ == "__main__":
    unittest.main()
