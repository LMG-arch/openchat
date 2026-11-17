"""`docs/api/index.md` 里写出的「方法 + 路径」必须真实登记在 allowlist（D-A-275）。

背景：索引文档的判据此前只有两条，**都不检查索引自己点名的路由**：

- `test_docs_api::test_index_references_every_route_doc`：检查「每个 allowlist 路由的页面文件名
  出现在 index.md 里」（登记 → 索引方向）；
- `test_api_index_link_guard`：检查「每个 `routes/*.md` 链接指向真实文件」（链接完整性）。

于是索引可以在正文里写一个 `GET /api/app/v1/ghost-probe-resource` 这样的**未登记路由**，
或把已登记路由的方法写错（`POST` 写成 `GET`），全部判据照常绿。索引是第三方最先读的页面，
白名单硬门禁要求「未登记即不存在」，索引正文同样不能凭空造出登记表里没有的接口。

实测取证（先测后施工）：在 `docs/api/index.md` 插入
`GET /api/app/v1/ghost-probe-resource` → `test_docs_api` + `test_api_index_link_guard` +
`test_docs_cfg_reference_guard` 共 **17 项全部 OK**。

判据：

1. index.md 里每个「方法 + `/api/...` 路径」二元组必须命中 allowlist 的 (method, path)（幽灵即判红）；
2. 扫描面非平凡 + **活体**：索引二元组数、allowlist 规模都必须达到实际量级，且必须含已知二元组
   （防解析失效后判据恒真）；
3. 纯函数自证：幽灵二元组与方法写错都必须判红，合法二元组必须放行（不依赖改仓库文件）。

口径取舍（宁窄不宽，同 D-A-272 / 274）：只认**同一行内紧邻**的「方法 + 路径」写法；单独出现的
路径片段（如文档站栏目 `/api/admin/v1`、`/api/errors`）不判——实测这类片段 10 处全部是栏目名，
宽口径会全部假阳性。
"""

from __future__ import annotations

import re
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl.contractgen.model import load_contract_model  # noqa: E402

INDEX_DOC = REPO_ROOT / "docs" / "api" / "index.md"

PAIR = re.compile(r"\b(GET|POST|PATCH|PUT|DELETE)\s+(/api/[A-Za-z0-9_{}/\-]+)")
MIN_ALLOWLIST_ROUTES = 100  # 当前 135
MIN_INDEX_PAIRS = 10        # 当前 16


def allowlist_pairs() -> set[tuple[str, str]]:
    return {
        (route["method"].upper(), route["path"].rstrip("/"))
        for route in load_contract_model(REPO_ROOT).allowlist_routes()
    }


def index_pairs(text: str) -> list[tuple[str, str]]:
    """index.md 里写出的 (方法, 路径) 二元组（路径去尾斜杠，与 allowlist 同口径）。"""
    return [(method, path.rstrip("/")) for method, path in PAIR.findall(text)]


def ghost_pairs(pairs: list[tuple[str, str]], registered: set[tuple[str, str]]) -> list[tuple[str, str]]:
    """不在 allowlist 里的二元组（含方法写错的情形）。纯函数，供负向自证复用。"""
    return sorted({pair for pair in pairs if pair not in registered})


class ApiIndexRoutePairGuardTest(unittest.TestCase):
    def setUp(self):
        self.registered = allowlist_pairs()
        self.text = INDEX_DOC.read_text(encoding="utf-8")
        self.pairs = index_pairs(self.text)

    def test_index_route_pairs_are_registered(self):
        self.assertGreaterEqual(
            len(self.registered), MIN_ALLOWLIST_ROUTES, "allowlist 规模异常：" + str(len(self.registered))
        )
        ghosts = ghost_pairs(self.pairs, self.registered)
        self.assertEqual(
            ghosts, [], "index.md 写出的路由未登记在 allowlist（方法写错也算）：" + repr(ghosts)
        )

    def test_scan_surface_is_not_trivial_and_alive(self):
        unique = set(self.pairs)
        self.assertGreaterEqual(
            len(unique), MIN_INDEX_PAIRS, "index.md 解析到的路由二元组过少，判据可能已失效：" + str(len(unique))
        )
        # 活体：索引正文必须真的点名过路由（否则下面断言恒真）
        self.assertTrue(
            any(pair in self.registered for pair in unique),
            "index.md 里没有任何已登记二元组，解析口径可能已失效",
        )

    def test_ghost_pair_detection_is_self_proving(self):
        """纯函数自证：幽灵二元组 / 方法写错必须判红，合法放行。"""
        registered = {("GET", "/api/app/v1/conversations"), ("POST", "/api/app/v1/messages")}
        self.assertEqual(ghost_pairs([("GET", "/api/app/v1/conversations")], registered), [])
        self.assertEqual(
            ghost_pairs([("GET", "/api/app/v1/ghost-probe-resource")], registered),
            [("GET", "/api/app/v1/ghost-probe-resource")],
        )
        # 同一路径换了方法也必须判红
        self.assertEqual(
            ghost_pairs([("POST", "/api/app/v1/conversations")], registered),
            [("POST", "/api/app/v1/conversations")],
        )


if __name__ == "__main__":
    unittest.main()
