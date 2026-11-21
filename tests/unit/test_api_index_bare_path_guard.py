"""`docs/api/index.md` 里的裸路径字符串不得是幽灵路由（D-A-344）。

背景：D-A-275 的 `test_api_index_route_pair_guard` 只认**同一行内紧邻**的
「方法 + 路径」二元组，口径明确跳过了单独出现的路径片段（当时实测 10 处全是文档站栏目名）。
这留下一块盲区：索引正文把一条未登记路由**不带方法**地写出来（例如列在说明文字、表格的
「路径」列、或行内代码里），既不构成二元组、也没有任何判据检查它，白名单硬门禁要求的
「未登记即不存在」在文档面仍然可被绕过。索引是第三方最先读的页面，裸路径同样会把人
指向不存在的接口。

判据：

1. index.md 里每个 `/api/...` 或 `/ws/...` 路径字符串，必须属于以下之一：
   - allowlist 中已登记的路由路径；
   - 七个入口前缀（附录 C 白名单）；
   - 文档站自身的栏目路径（`/api/errors` / `/api/events` / `/api/schemas` / `/api/routes`）。
   其余一律判红并实名点名。
2. 扫描面非平凡 + **活体**：路径 token 数、精确命中登记路由数、前缀数都必须达到实际量级，
   且 allowlist 规模正常——防正则失效后判据恒真。
3. 纯函数自证：幽灵裸路径判红、前缀与栏目路径放行、已登记路径放行（不依赖改仓库文件）。

口径取舍（宁窄不宽，同 D-A-272 / 274 / 275）：只判「路径字符串是否可解析为已登记对象」，
不判它在该上下文里是否用对；方法维度的正确性由 D-A-275 的二元组判据守。不扫其它文档，
避免把大量叙述性路径片段纳入导致假阳性。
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

# 前后不能紧贴标识符字符，避免从更长的单词里截出路径。
PATH_TOKEN = re.compile(r"(?<![A-Za-z0-9_])(/api/[A-Za-z0-9_{}/\-]+|/ws/[A-Za-z0-9_{}/\-]+)")

# 附录 C 的七个入口前缀（白名单）。
ENTRY_PREFIXES = {
    "/api/server/v1",
    "/api/app/v1",
    "/api/agent/v1",
    "/ws/agent/v1",
    "/api/group/v1",
    "/api/relay/v1",
    "/api/admin/v1",
}

# 文档站栏目路径，不是 API 路由。
DOC_SECTIONS = {
    "/api/errors",
    "/api/events",
    "/api/schemas",
    "/api/routes",
}

MIN_REGISTERED_ROUTES = 100  # 当前 101（allowlist_routes）
MIN_PATH_TOKENS = 20         # 当前 23（唯一路径 token）
MIN_EXACT_ROUTE_HITS = 10    # 当前 16
MIN_PREFIX_HITS = 5          # 当前 7


def registered_paths() -> set[str]:
    return {route["path"].rstrip("/") for route in load_contract_model(REPO_ROOT).allowlist_routes()}


def normalize(path: str) -> str:
    return path.rstrip("/")


def path_tokens(text: str) -> list[str]:
    return [normalize(token) for token in PATH_TOKEN.findall(text)]


def ghost_paths(tokens: list[str], registered: set[str]) -> list[str]:
    """既不是已登记路由、也不是入口前缀 / 文档栏目的路径。纯函数，供负向自证复用。"""
    allowed = registered | ENTRY_PREFIXES | DOC_SECTIONS
    return sorted({normalize(token) for token in tokens if normalize(token) not in allowed})


class ApiIndexBarePathGuardTest(unittest.TestCase):
    def setUp(self):
        self.registered = registered_paths()
        self.text = INDEX_DOC.read_text(encoding="utf-8")
        self.tokens = path_tokens(self.text)

    def test_bare_paths_are_registered_or_known_non_routes(self):
        self.assertGreaterEqual(
            len(self.registered),
            MIN_REGISTERED_ROUTES,
            "allowlist 规模异常：" + str(len(self.registered)),
        )
        ghosts = ghost_paths(self.tokens, self.registered)
        self.assertEqual(ghosts, [], "index.md 写出的裸路径未登记（幽灵路由）：" + repr(ghosts))

    def test_scan_surface_is_not_trivial_and_alive(self):
        unique = set(self.tokens)
        self.assertGreaterEqual(
            len(unique), MIN_PATH_TOKENS, "index.md 解析到的路径过少，判据可能已失效：" + str(len(unique))
        )
        exact_hits = unique & self.registered
        self.assertGreaterEqual(
            len(exact_hits),
            MIN_EXACT_ROUTE_HITS,
            "index.md 里精确命中登记路由的路径过少，解析口径可能已失效：" + repr(sorted(exact_hits)),
        )
        prefix_hits = unique & ENTRY_PREFIXES
        self.assertGreaterEqual(
            len(prefix_hits),
            MIN_PREFIX_HITS,
            "index.md 里入口前缀过少，解析口径可能已失效：" + repr(sorted(prefix_hits)),
        )

    def test_ghost_path_detection_is_self_proving(self):
        registered = {"/api/app/v1/conversations", "/api/agent/v1/usage"}
        self.assertEqual(ghost_paths(["/api/app/v1/conversations"], registered), [])
        self.assertEqual(ghost_paths(["/api/app/v1"], registered), [])          # 入口前缀放行
        self.assertEqual(ghost_paths(["/api/errors"], registered), [])          # 文档栏目放行
        self.assertEqual(
            ghost_paths(["/api/app/v1/ghost-probe-resource"], registered),
            ["/api/app/v1/ghost-probe-resource"],
        )
        # 尾斜杠归一化后仍必须判红，不能被拼写变体绕过
        self.assertEqual(
            ghost_paths(["/api/app/v1/ghost-probe-resource/"], registered),
            ["/api/app/v1/ghost-probe-resource"],
        )


if __name__ == "__main__":
    unittest.main()
