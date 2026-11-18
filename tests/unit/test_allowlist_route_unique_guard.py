"""allowlist 的 (method, path) 二元组必须唯一（D-A-289）。

背景：allowlist 是「唯一登记处」（R02 / CK-03：实现中的路由必须全部登记，未登记一律不实现）。
既是唯一登记处，同一 (method, path) 只能出现一次——重复登记意味着登记表不再是集合。

实测取证（先测后施工）：把 `GET /api/app/v1/conversations` 的 9 行登记块原样复制插入 →

- 9 个守卫文件 58 项全 OK（route_doc_pair / route_doc_ct / docs_api / allowlist_surface /
  allowlist_fg_ct_range / console_routes / deploy_routes / relay_routes / mock_agent_routes）；
- `openchatctl contract validate` 仍报 OK (CK-01)；
- **CK-10 报 `OK (136 allowlisted route(s) ...)`** —— 路由总数从 135 悄悄变成 136。

后果：CK-10 / CK-07 / test_docs_api 都按「allowlist 路由数」对账，重复条目使分母凭空 +1；
只要重复块自身自洽（文档页已存在、CT 已挂、CLI 已注册），所有对账都「成立」，
登记表自证了一段不存在的接口。能力对等差分与阶段门禁汇总也会把同一接口算两次。

判据：

1. (method, path) 二元组必须唯一，重复时逐组点名并给出出现次数与行号；
2. 扫描面非平凡 + 活体（路由 >=130、唯一二元组 >=130、两条活体二元组在场）；
3. 纯函数负向自证（重复判红 / 唯一放行 / 同路径不同方法合法 / 空列表不误报）。

口径取舍（宁窄不宽，同 D-A-272 … 288）：

- 只判 (method, path) 二元组，不判「path 是否被多方法共用」——GET / PATCH / DELETE
  同路径是首版合法形态（如 conversations/{id}），实测大量存在，纳入会造假阳性；
- 不做大小写 / 尾斜杠归一化：allowlist 是本工程的机器可读源，登记值必须逐字一致，
  归一化会把「同一路由的两种写法」悄悄合并，掩盖真实缺陷。
"""

from __future__ import annotations

import unittest
from collections import Counter
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ALLOWLIST = REPO_ROOT / "contracts" / "routes.allowlist.yaml"

MIN_ROUTES = 130
LIVE_KEYS = (("GET", "/api/app/v1/conversations"),
             ("POST", "/api/app/v1/messages"))


def load_routes(path: Path = ALLOWLIST) -> list[dict]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    return list(data.get("routes") or [])


def route_key(route: dict) -> tuple[str, str]:
    return (str(route.get("method", "")).strip().upper(), str(route.get("path", "")).strip())


def duplicate_problems(routes: list[dict]) -> list[str]:
    """(method, path) 重复登记；纯函数便于自证。"""
    counts = Counter(route_key(r) for r in routes)
    problems: list[str] = []
    for (method, path), count in sorted(counts.items()):
        if count > 1:
            problems.append(
                f"routes.allowlist.yaml 里 {method} {path} 重复登记了 {count} 次；"
                f"allowlist 是唯一登记处（R02 / CK-03），同一 (method, path) 只能出现一次"
            )
    return problems


class AllowlistRouteUniqueGuardTest(unittest.TestCase):
    def test_method_path_pairs_are_unique(self):
        problems = duplicate_problems(load_routes())
        self.assertEqual(
            problems, [],
            "allowlist 的 (method, path) 必须唯一；重复条目会让 CK-10 / CK-07 的路由数分母"
            "凭空增加，并让登记表自证一段不存在的接口",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        routes = load_routes()
        self.assertGreaterEqual(len(routes), MIN_ROUTES,
                                f"只读到 {len(routes)} 条路由，疑似解析失效")
        keys = {route_key(r) for r in routes}
        self.assertGreaterEqual(len(keys), MIN_ROUTES,
                                f"唯一二元组只有 {len(keys)} 个，疑似解析失效或有重复")
        for method, path in LIVE_KEYS:
            self.assertIn((method, path), keys,
                          f"活体二元组 {method} {path} 未出现，判据可能空转")

    def test_pure_function_negative_selfcheck(self):
        def route(method: str, path: str) -> dict:
            return {"method": method, "path": path}

        ok = [route("GET", "/api/app/v1/conversations"),
              route("PATCH", "/api/app/v1/conversations"),
              route("GET", "/api/app/v1/messages")]
        # 同路径不同方法合法
        self.assertEqual(duplicate_problems(ok), [])

        # 完全重复 → 判红并点名次数
        dup = ok + [route("GET", "/api/app/v1/conversations")]
        problems = duplicate_problems(dup)
        self.assertEqual(len(problems), 1)
        self.assertIn("GET /api/app/v1/conversations", problems[0])
        self.assertIn("2 次", problems[0])

        # 方法大小写 / 空格差异仍视为同一路由（收紧口径，不放过写法变体）
        self.assertEqual(len(duplicate_problems(ok + [route("get ", "/api/app/v1/conversations")])), 1)

        # 空列表不误报
        self.assertEqual(duplicate_problems([]), [])


if __name__ == "__main__":
    unittest.main()
