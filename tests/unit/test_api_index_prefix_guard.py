"""`docs/api/index.md` 点名的每个入口前缀必须在契约白名单里登记（D-A-286）。

背景：`docs/api/index.md` 第 2 节「入口前缀」行是**全仓最基础的一条全局承诺**：

    只用附录 C 七类：`/api/server/v1`、`/api/app/v1`、`/api/agent/v1`、`/ws/agent/v1`、
    `/api/group/v1`（可选）、`/api/relay/v1`、`/api/admin/v1`；禁止新增前缀与无版本接口

既有判据对这个方向的覆盖**全是反向的**：

- `CK-03` / `test_docs_api`：**契约里的每条路由**都要在文档里出现（契约 → 文档）；
- `test_api_index_route_pair_guard`（D-A-275）：index.md 的「方法 + 路径」二元组是否合法；
- `test_api_index_link_guard`（D-A-273）：索引链接是否指向存在的页面；
- `test_docs_api_paths_guard`（D-A-244）：文档里出现的前缀是否属于七类之一。

实测取证（先测后施工）：在第 2 节「入口前缀」行插入 `` `/api/ghost/v1` `` →
`test_docs_api` + `test_api_index_link_guard` + `test_api_index_route_pair_guard` +
`test_api_index_header_name_guard` + `test_api_index_meta_field_guard` +
`test_api_index_cfg_resource_pair_guard` + `test_docs_config_name_guard`
共 **31 项全部 OK**。

后果具体：速览自述「只用附录 C 七类」，自己却列了一个不存在的第八类。第三方会照它
拼请求（`/api/ghost/v1/...` 全部 404，且无法从错误码判断是「前缀不存在」还是「路由不存
在」）；更糟的是它给「契约未登记即不存在」（R75 / CK-10 白名单硬门禁）开了个反例——
速览自己就在教人用一个未登记的入口。

判据：

1. `docs/api/index.md` 全文出现的每个 `/api/<x>/v<n>` 或 `/ws/<x>/v<n>` 形态**前缀**，
   必须命中 `contracts/routes.allowlist.yaml` 的 `prefixes`；幽灵前缀实名点名；
2. 扫描面非平凡 + **活体**：速览 ≥7 个不同前缀、契约 prefixes ≥7、且两侧同时在场
   （`/api/app/v1` / `/api/agent/v1` / `/ws/agent/v1`）；
3. 纯函数负向自证：幽灵判红 / 合法放行 / 非前缀形态（更长路径）必须跳过 /
   **空登记表时任何前缀都判红**。

口径取舍（宁窄不宽，同 D-A-272 … 285）：

- 只判**主版本段后的第一段**（`/api/<x>/v<n>`），即真正的「入口前缀」。更长路径
  （`/api/app/v1/auth/registrations`）先归约到前缀再判，不给每条路由单独判据——
  那是 `test_docs_api` 与 `test_api_index_route_pair_guard` 的职责；
- 不判 `/api/group/v1`（可选）之类的前缀是否「真的被启用」——白名单里登记即为合法，
  启用与否是 `contracts/routes.allowlist.yaml` 的路由条目决定的，速览写「（可选）」
  与契约登记不矛盾；
- 不判路径里的大小写 / 尾斜杠：本判据只认前缀字符串在契约 `prefixes` 里逐字存在。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
INDEX = REPO_ROOT / "docs" / "api" / "index.md"
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

PREFIX = re.compile(r"(?<![\w/-])((?:/api|/ws)/[A-Za-z0-9-]+/v\d+)(?![\w-])")

MIN_DISTINCT_PREFIXES = 7
MIN_REGISTERED_PREFIXES = 7

LIVE_PREFIXES = ("/api/app/v1", "/api/agent/v1", "/ws/agent/v1")


def registered_prefixes(path: Path = ALLOWLIST) -> set[str]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    return {str(p) for p in data.get("prefixes", [])}


def index_prefixes(index_path: Path = INDEX) -> list[str]:
    """index.md 全文出现的前缀（保序去重）。"""
    text = index_path.read_text(encoding="utf-8")
    found: list[str] = []
    for match in PREFIX.finditer(text):
        prefix = match.group(1)
        if prefix not in found:
            found.append(prefix)
    return found


def prefix_problems(prefixes: list[str], registered: set[str]) -> list[str]:
    """幽灵前缀判红；纯函数便于自证。"""
    return [f"docs/api/index.md 点名前缀 `{name}`，契约 routes.allowlist.yaml 的 prefixes 里没有"
            for name in prefixes if name not in registered]


class ApiIndexPrefixGuardTest(unittest.TestCase):
    def test_index_prefixes_registered_in_allowlist(self):
        prefixes = index_prefixes()
        registered = registered_prefixes()
        problems = prefix_problems(prefixes, registered)
        self.assertEqual(
            problems, [],
            "docs/api/index.md 点名的入口前缀必须命中 contracts/routes.allowlist.yaml 的 "
            "prefixes（附录 C 七类）；已登记：" + ", ".join(sorted(registered)),
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        prefixes = index_prefixes()
        registered = registered_prefixes()
        self.assertGreaterEqual(len(prefixes), MIN_DISTINCT_PREFIXES,
                                f"index.md 只解析到 {len(prefixes)} 个前缀，疑似解析失效")
        self.assertGreaterEqual(len(registered), MIN_REGISTERED_PREFIXES,
                                f"契约 prefixes 只读到 {len(registered)} 个，疑似读空")
        for name in LIVE_PREFIXES:
            self.assertIn(name, prefixes, f"活体前缀 {name} 未从 index.md 解析到，判据可能空转")
            self.assertIn(name, registered, f"活体前缀 {name} 不在契约 prefixes 里，守卫基准已漂移")

    def test_pure_function_negative_selfcheck(self):
        registered = {"/api/server/v1", "/api/app/v1", "/ws/agent/v1"}
        ok = ["/api/server/v1", "/ws/agent/v1"]
        self.assertEqual(prefix_problems(ok, registered), [])
        ghosts = prefix_problems(["/api/ghost/v1"], registered)
        self.assertEqual(len(ghosts), 1)
        self.assertIn("/api/ghost/v1", ghosts[0])
        # 空登记表时任何前缀都判红（防「登记表读空 → 恒真」）
        self.assertEqual(len(prefix_problems(ok, set())), 2)
        # 更长路径必须先归约到前缀，不会被误当成独立前缀
        self.assertEqual(PREFIX.findall("/api/app/v1/auth/registrations"), ["/api/app/v1"])
        # 无版本接口与任意段不被当成前缀
        self.assertEqual(PREFIX.findall("/api/app/auth"), [])
        self.assertEqual(PREFIX.findall("/ws/agent/v1"), ["/ws/agent/v1"])


if __name__ == "__main__":
    unittest.main()
