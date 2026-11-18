"""`contracts/routes.allowlist.yaml` 的 `surface` 列取值必须合法且与路径前缀一致（D-A-288）。

背景：该文件表头自己写明这一列的语义——

    #   surface         所属 OpenAPI 契约文件（app / agent / admin / server / relay）

`surface` 是**契约面归属的索引键**：`openchatctl` 的业务命令族按它分流，`contracts/openapi/*.yaml`
的逐面对账（每一面声明的 path 集合）也靠它对齐。但这一列**从来没有校验面**。

实测取证（先测后施工）：把 `/api/app/v1/conversations` 的 `surface: app` 改成 `surface: relay` →

- `test_route_doc_ct_guard` / `test_route_doc_pair_guard` / `test_route_doc_audit_guard` /
  `test_route_doc_permission_guard` / `test_route_doc_auth_guard` /
  `test_route_doc_idempotency_guard` / `test_docs_api_methods_guard` / `test_docs_api` /
  `test_console_routes_guard` / `test_deploy_routes_guard` / `test_relay_routes_guard` /
  `test_mock_agent_routes_guard` / `test_allowlist_fg_ct_range_guard` 共 13 个守卫文件
  **95 项全 OK**；
- `openchatctl contract validate` 仍报 **`OK (CK-01)`**，`openchatctl contract diff` 报
  `OK (no unregistered breaking changes vs baseline)`——**连兼容基线都不把它当变更**。

全仓只有 `tools/openchatctl/openchatctl/bizcmd.py` 与 `tests/unit/test_biz_cli.py` 读 `surface` 键，
且都是「按值取用」而不校验取值。

后果具体：`surface` 写错时

1. 能力对等差分（CT-21 / R06）按面取路由集合，写错的条目**落到错误的面上**——
   `/api/app/v1` 的接口被算进 relay 面，app↔agent 差分静默少一条、relay 面凭空多一条，
   两侧都显示「通过」；
2. 逐面 OpenAPI 对账（CK-03 / CT）按 `surface` 选文件，写错后该路由被拿去对一份
   根本不包含它的契约，报错信息指向错误文件、排障方向被带偏；
3. `surface` 与 `path` 前缀本身可以互相推导（`/api/app/v1/**` 只能属于 app 面），
   两者对不上时**没有任何一层会拒绝**，属「两个正确事实拼出错误结论」的同源缺陷
   （同 D-A-277 / 285 的教训）。

判据：

1. 每条路由的 `surface` 必须属于五类契约面 `{server, app, agent, admin, relay}`，越界 / 空值逐条点名；
2. 每条路由的 `surface` 必须等于其路径前缀推导出的面（前缀 → 面唯一映射见 `PREFIX_SURFACE`），
   不一致时点名「路径 / 写的面 / 应为的面」；
3. 扫描面非平凡 + **活体**：路由 ≥130、五个面各 ≥1、`/api/app/v1` 与 `/api/agent/v1` 两侧在场，
   并断言 `app` 与 `agent` 两面各 ≥50 条（能力对等是首版最大两族）；
4. 纯函数负向自证：未登记面判红、`surface` 与前缀不符判红并点名应为值、空值判红、
   合法放行、**空映射表时任何 surface 都判红**（防映射读空 → 恒真）。

口径取舍（宁窄不宽，同 D-A-272 … 287）：

- **不判「OpenAPI 文件里确实声明了该 path」**：那是 CK-03 / CT 对账的职责，
  在本判据里重复一遍会造双源，且契约文件路径与 surface 名的对应关系已由契约层自身维护；
- **`/api/group/v1` 不进映射表**：它是可选独立前缀，契约注释明确「若启用必须与
  `/api/app/v1`、`/api/agent/v1` 复用同一领域服务」，即它的面归属**取决于启用形态**
  （可落 app 或 agent 面），不存在唯一答案；实测该前缀下 **0 条路由**，
  故本判据只断言「该前缀下没有路由」（出现则判红，逼登记者先想清楚归属，而不是猜）；
- **`/ws/agent/v1` 映射到 `agent` 面**：WebSocket 事件面不单列契约文件，
  `contracts/openapi/openchat.agent.v1.yaml` 已包含事件相关定义，实测 135 条路由的
  surface 分布（agent 65 / app 60 / admin 5 / relay 4 / server 1）与映射表逐条吻合、
  **0 不一致**，说明映射表就是既有事实而非新造约束；
- 不判大小写 / 前后空格以外的东西：取值逐个 `strip()` 后逐字比对，不做模糊匹配。
"""

from __future__ import annotations

import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

# 允许的契约面（文件表头声明的五类 OpenAPI 文件）
SURFACES = frozenset({"server", "app", "agent", "admin", "relay"})

# 路径前缀 → 契约面：由 `prefixes` 与 `surface` 的既有事实归纳而来（实测 135 条 0 不一致）
PREFIX_SURFACE = {
    "/api/server/v1": "server",
    "/api/app/v1": "app",
    "/api/agent/v1": "agent",
    "/ws/agent/v1": "agent",
    "/api/relay/v1": "relay",
    "/api/admin/v1": "admin",
}

# 可选独立前缀：面归属取决于启用形态（可落 app 或 agent 面），不进映射表
OPTIONAL_PREFIXES = ("/api/group/v1",)

MIN_ROUTES = 130
MIN_PER_MAJOR_SURFACE = 50
LIVE_PATHS = ("/api/app/v1/conversations", "/api/agent/v1/conversations")


def load_routes(path: Path = ALLOWLIST) -> list[dict]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    return list(data.get("routes") or [])


def prefix_of(path: str) -> str | None:
    """路径 → 所属前缀（最长匹配，含可选前缀）。"""
    best: str | None = None
    for prefix in list(PREFIX_SURFACE) + list(OPTIONAL_PREFIXES):
        if path == prefix or path.startswith(prefix + "/"):
            if best is None or len(prefix) > len(best):
                best = prefix
    return best


def surface_problems(routes: list[dict], prefix_surface: dict[str, str] = PREFIX_SURFACE
                     ) -> list[str]:
    """surface 取值合法性 + 与前缀一致性；纯函数便于自证。"""
    problems: list[str] = []
    for route in routes:
        raw = str(route.get("surface", "")).strip()
        path = str(route.get("path", ""))
        where = f"{route.get('method', '?').upper()} {path}"
        if not raw:
            problems.append(f"{where} 的 `surface` 为空，必须登记五类契约面之一")
            continue
        if raw not in SURFACES:
            problems.append(
                f"{where} 的 `surface` 写作 `{raw}`，不在允许的五类里"
                f"（{', '.join(sorted(SURFACES))}）"
            )
            continue
        prefix = prefix_of(path)
        if prefix in OPTIONAL_PREFIXES:
            problems.append(
                f"{where} 用了可选前缀 `{prefix}`，但其面归属取决于启用形态，"
                f"本判据无法核对 `surface: {raw}`——请先明确归属再登记"
            )
            continue
        expected = prefix_surface.get(prefix) if prefix else None
        if expected is None:
            problems.append(
                f"{where} 的路径不匹配任何已登记前缀，无法推导契约面（`surface: {raw}`）"
            )
            continue
        if raw != expected:
            problems.append(
                f"{where} 的 `surface` 写作 `{raw}`，但路径前缀 `{prefix}` 属于 `{expected}` 面"
            )
    return problems


class AllowlistSurfaceGuardTest(unittest.TestCase):
    def test_surface_matches_path_prefix(self):
        problems = surface_problems(load_routes())
        self.assertEqual(
            problems, [],
            "routes.allowlist.yaml 的 `surface` 必须是五类契约面之一且与路径前缀一致；"
            "写错会让能力对等差分按面取路由时静默漏计 / 凭空多计",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        routes = load_routes()
        self.assertGreaterEqual(len(routes), MIN_ROUTES,
                                f"只读到 {len(routes)} 条路由，疑似解析失效")
        seen = {str(r.get("surface", "")).strip() for r in routes}
        self.assertEqual(SURFACES - seen, set(),
                         f"这些契约面在 allowlist 里一条路由都没有：{sorted(SURFACES - seen)}")
        counts: dict[str, int] = {}
        for route in routes:
            counts[str(route.get("surface", "")).strip()] = \
                counts.get(str(route.get("surface", "")).strip(), 0) + 1
        for major in ("app", "agent"):
            self.assertGreaterEqual(
                counts.get(major, 0), MIN_PER_MAJOR_SURFACE,
                f"{major} 面只有 {counts.get(major, 0)} 条路由（应 ≥{MIN_PER_MAJOR_SURFACE}），"
                f"疑似解析失效或登记漂移",
            )
        paths = {str(r.get("path", "")) for r in routes}
        for live in LIVE_PATHS:
            self.assertIn(live, paths, f"活体路径 `{live}` 未出现，判据可能空转")

    def test_optional_prefix_has_no_routes(self):
        """/api/group/v1 是可选前缀，启用时必须复用 app / agent 领域服务，面归属不唯一。"""
        offenders = [f"{r.get('method', '?').upper()} {r.get('path', '')}"
                     for r in load_routes() if prefix_of(str(r.get("path", ""))) in OPTIONAL_PREFIXES]
        self.assertEqual(
            offenders, [],
            "可选前缀 /api/group/v1 下出现了路由，但其面归属（app 还是 agent）不唯一，"
            "本判据无法核对；请先把归属写进 contracts/routes.allowlist.yaml 的注释再登记",
        )

    def test_pure_function_negative_selfcheck(self):
        def route(surface: str, path: str = "/api/app/v1/probe") -> dict:
            return {"method": "GET", "path": path, "surface": surface}

        mapping = {"/api/app/v1": "app", "/api/agent/v1": "agent"}
        ok = [route("app"), route("agent", "/api/agent/v1/conversations")]
        self.assertEqual(surface_problems(ok, mapping), [])

        # 未登记面判红
        bad = surface_problems([route("relay")], mapping)
        self.assertEqual(len(bad), 1)
        self.assertIn("relay", bad[0])
        # 面与前缀不符：点名写的值与本应值
        mismatch = surface_problems([route("relay")], mapping)
        self.assertTrue(any("relay" in m for m in mismatch))
        mismatch2 = surface_problems([route("app", "/api/agent/v1/x")], mapping)
        self.assertEqual(len(mismatch2), 1)
        self.assertIn("`agent` 面", mismatch2[0])
        # 空值判红
        self.assertEqual(len(surface_problems([route("")], mapping)), 1)
        # 未知前缀判红（路径不匹配任何已登记前缀）
        self.assertEqual(len(surface_problems([route("app", "/api/ghost/v1/x")], mapping)), 1)
        # 映射表读空时任何 surface 都判红（防「映射读空 → 恒真」）
        self.assertEqual(len(surface_problems(ok, {})), 2)


if __name__ == "__main__":
    unittest.main()
