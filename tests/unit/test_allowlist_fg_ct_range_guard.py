"""`contracts/routes.allowlist.yaml` 的 `fg` / `ct` 编号必须落在手册声明的区间内（D-A-287）。

背景：该文件表头自己写明了登记的取值域——

    #   fg              所属功能编号 FG-01—FG-21（手册第 5 节）
    #   ct              契约测试编号 CT-01—CT-21

但**这两列的取值域从来没有校验面**。实测取证（先测后施工）：把
`/api/app/v1/auth/registrations` 的 `fg: FG-02` 改成 `fg: FG-99` →

- `test_route_doc_ct_guard` / `test_route_doc_pair_guard` / `test_route_doc_audit_guard` /
  `test_route_doc_permission_guard` / `test_route_doc_auth_guard` /
  `test_route_doc_idempotency_guard` / `test_docs_api_methods_guard` / `test_docs_api` /
  `test_console_routes_guard` / `test_deploy_routes_guard` / `test_relay_routes_guard` /
  `test_mock_agent_routes_guard` 共 12 个守卫文件**全部 OK**；
- `openchatctl contract validate` 仍报 **`OK (CK-01)`**。

对照实验证明这不是「整个 allowlist 都没人管」：同一处改成 `auth: bogus_kind` → CK-01 报
`auth 'bogus_kind' not registered`；改成 `idempotent: false` → CK-01 报
`write methods must be idempotent=true`。**唯独 `fg` / `ct` 两列零校验面**——
写一个不存在的能力编号（`FG-99`）或不存在的契约测试编号（`CT-99`），门禁全绿。

后果具体：`fg` / `ct` 是**追溯与门禁的索引键**——`fg` 把路由挂到手册第 5 节的功能清单，
`ct` 把路由挂到契约测试用例。编号越界时：

1. 阶段门禁按 `fg` 汇总「某功能覆盖了哪些接口」时，越界条目既不进任何已登记功能、
   也不报错（静默漏计），门禁会显示该功能「无接口」却 SATISFIED；
2. `ct` 越界时该路由**没有任何契约测试**在跑，但它看起来「已挂 CT」，CK-10 / CK-05
   的存在性检查照样通过——正是 R75「禁止空接口」要防的那类静默空转。

判据：

1. 每条路由的 `fg` 必须形如 `FG-nn` 且 `01 <= nn <= 21`；越界 / 畸形逐条点名；
2. 每条路由的 `ct` 必须形如 `CT-nn` 且 `01 <= nn <= 21`；越界 / 畸形逐条点名；
3. 扫描面非平凡 + **活体**：路由 ≥130、`fg` 不同值 ≥10、`ct` 不同值 ≥10，
   且 `FG-02` / `CT-02`（自助注册）与 `FG-10`（会话消息，最大族）两侧在场；
4. 纯函数负向自证：`FG-99` / `CT-99` 判红、`FG-00` 判红、畸形串判红、合法放行、
   **空区间时任何编号都判红**（防「区间读空 → 恒真」）。

口径取舍（宁窄不宽，同 D-A-272 … 286）：

- **只判区间，不要求全覆盖**：实测 135 条路由只用到 15 个 `fg`、16 个 `ct`，
  `FG-06` / `12` / `16` / `18` / `20` / `21` 与 `CT-06` / `12` / `16` / `18` / `20`
  没有路由属于**合法**（功能未产生路由 / 契约测试针对无路由能力，如安全基线、
  数据迁移、性能基线）。强制全覆盖等于造约束，且会逼人给不存在的接口挂编号；
- **不判 `fg` 与 `ct` 是否一一对应**：手册第 5 节与第 6 节是两套独立编号体系
  （功能清单 vs 契约测试清单），一个功能可有多条 CT，一条 CT 可覆盖多个功能；
  实测确实不存在一一映射，强判会大量假阳性；
- **不判 `fg` 与路径前缀的语义匹配**：`/api/app/v1` 与 `/api/agent/v1` 同资源同 `fg`
  是 R06 能力对等的要求，按前缀映射 `fg` 会直接与之冲突；
- 区间上界写死为 21（手册第 5 节 FG-01—FG-21 / 第 6 节 CT-01—CT-21），
  不从文档正则抓取——抓取会在文档改版时静默放宽判据（同 D-A-275 的口径）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

# 手册第 5 节 FG-01—FG-21 / 第 6 节 CT-01—CT-21：登记取值域的唯一定义处。
FG_MAX = 21
CT_MAX = 21

FG_RE = re.compile(r"^FG-(\d{2})$")
CT_RE = re.compile(r"^CT-(\d{2})$")

MIN_ROUTES = 130
MIN_DISTINCT_FG = 10
MIN_DISTINCT_CT = 10
LIVE_FG = ("FG-02", "FG-10")
LIVE_CT = ("CT-02", "CT-10")


def load_routes(path: Path = ALLOWLIST) -> list[dict]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    return list(data.get("routes") or [])


def _range_problems(routes: list[dict], column: str, pattern: re.Pattern[str],
                    upper: int, label: str) -> list[str]:
    """通用区间判据：形态 `LABEL-nn` 且 1 <= nn <= upper。"""
    problems: list[str] = []
    for route in routes:
        raw = str(route.get(column, "")).strip()
        where = f"{route.get('method', '?').upper()} {route.get('path', '?')}"
        if not raw:
            problems.append(f"{where} 的 `{column}` 为空，必须登记 {label}-01—{label}-{upper:02d}")
            continue
        match = pattern.match(raw)
        if not match:
            problems.append(f"{where} 的 `{column}` 写作 `{raw}`，形态应为 {label}-nn（两位数字）")
            continue
        number = int(match.group(1))
        if not 1 <= number <= upper:
            problems.append(
                f"{where} 的 `{column}` 写作 `{raw}`，超出手册声明的区间 "
                f"{label}-01—{label}-{upper:02d}（手册第 5 / 6 节）"
            )
    return problems


def fg_problems(routes: list[dict]) -> list[str]:
    return _range_problems(routes, "fg", FG_RE, FG_MAX, "FG")


def ct_problems(routes: list[dict]) -> list[str]:
    return _range_problems(routes, "ct", CT_RE, CT_MAX, "CT")


class AllowlistFgCtRangeGuardTest(unittest.TestCase):
    def test_fg_within_documented_range(self):
        problems = fg_problems(load_routes())
        self.assertEqual(
            problems, [],
            "routes.allowlist.yaml 的 `fg` 必须落在手册第 5 节的 FG-01—FG-21 区间内；"
            "越界编号会让阶段门禁按功能汇总时静默漏计该路由",
        )

    def test_ct_within_documented_range(self):
        problems = ct_problems(load_routes())
        self.assertEqual(
            problems, [],
            "routes.allowlist.yaml 的 `ct` 必须落在手册第 6 节的 CT-01—CT-21 区间内；"
            "越界编号会让该路由看起来「已挂契约测试」而实际没有用例在跑",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        routes = load_routes()
        self.assertGreaterEqual(len(routes), MIN_ROUTES,
                                f"只读到 {len(routes)} 条路由，疑似解析失效")
        fgs = {str(r.get("fg", "")).strip() for r in routes}
        cts = {str(r.get("ct", "")).strip() for r in routes}
        self.assertGreaterEqual(len(fgs), MIN_DISTINCT_FG,
                                f"`fg` 只有 {len(fgs)} 个不同取值，疑似解析失效")
        self.assertGreaterEqual(len(cts), MIN_DISTINCT_CT,
                                f"`ct` 只有 {len(cts)} 个不同取值，疑似解析失效")
        for name in LIVE_FG:
            self.assertIn(name, fgs, f"活体 fg `{name}` 未出现，判据可能空转")
        for name in LIVE_CT:
            self.assertIn(name, cts, f"活体 ct `{name}` 未出现，判据可能空转")

    def test_pure_function_negative_selfcheck(self):
        def route(fg: str, ct: str) -> dict:
            return {"method": "GET", "path": "/api/app/v1/probe", "fg": fg, "ct": ct}

        ok = [route("FG-01", "CT-01"), route("FG-21", "CT-21")]
        self.assertEqual(fg_problems(ok), [])
        self.assertEqual(ct_problems(ok), [])

        # 区间外判红并点名取值
        ghosts = fg_problems([route("FG-99", "CT-01")])
        self.assertEqual(len(ghosts), 1)
        self.assertIn("FG-99", ghosts[0])
        ghosts = ct_problems([route("FG-01", "CT-99")])
        self.assertEqual(len(ghosts), 1)
        self.assertIn("CT-99", ghosts[0])

        # 下界外与形态畸形同样判红（FG-00 不是合法编号，FG-1 位数不足）
        self.assertEqual(len(fg_problems([route("FG-00", "CT-01")])), 1)
        self.assertEqual(len(fg_problems([route("FG-1", "CT-01")])), 1)
        self.assertEqual(len(ct_problems([route("FG-01", "CT-2")])), 1)
        # 空值判红
        self.assertEqual(len(fg_problems([route("", "CT-01")])), 1)

        # 区间上界读空时任何编号都判红（防「区间读空 → 恒真」，同 D-A-270 … 286）
        self.assertEqual(len(_range_problems(ok, "fg", FG_RE, 0, "FG")), 2)


if __name__ == "__main__":
    unittest.main()
