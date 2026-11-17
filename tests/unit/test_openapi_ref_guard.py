"""`contracts/openapi/*.yaml` 的内部 `$ref` 必须能解析到真实组件（D-A-256）。

已有判据覆盖的契约面（都不解析内部 `$ref`）：
- CK-03 只比对 allowlist ↔ OpenAPI 的 `(方法, 路径)`；
- `contract check`（CK-02）只比对生成物**逐字节复现**——生成器原样照抄 `$ref`，
  抄错也复现；
- `contract validate` 只查 `$defs` / 错误码 / 事件登记面；
- `test_contract_event_reference_guard.py`（D-A-252）只认反引号点分名。

于是 **`#/components/<section>/<name>` 指向不存在的组件时全部门禁是绿的**。按 OpenAPI 规范，
悬空 `$ref` 使整份文档无效（`swagger-cli validate` / 代码生成器直接报错退出），
第三方拿契约生成客户端必然失败，而实现侧真正接受的查询参数与文档承诺的参数各行其是。

**本轮实测抓到真实缺陷**（机械扫描 `contracts/openapi/*.yaml`，5 个不同悬空引用 / 17 处使用点）：
- `openchat.admin.v1.yaml`：`parameters/client`（5 处使用）、`parameters/status`、
  `parameters/cursor`、`parameters/limit`、`responses/capacity`（5 处使用）——该文件
  `components.parameters` 只有 apiVersion / requestId / idempotencyKey，
  `components.responses` 只有 badRequest / unauthorized / forbidden / conflict / platform；
- `openchat.agent.v1.yaml` 与 `openchat.app.v1.yaml`：`parameters/cursor` / `parameters/limit`
  （各 2 处使用）——`grep -n "^\\s*cursor:" contracts/openapi/*.yaml` 在 components 段**零命中**，
  分页参数只在部分 operation 里以内联 `- name: cursor` 形式出现（同一份契约两种写法并存）。

后果：`docs/api/routes/get-api-*-v1-reports.md` 等页面第 6 项把 `cursor` / `limit` / `status`
当作"已登记查询参数"写给第三方，而 OpenAPI 里那几条 operation 只有悬空引用 —— **契约自身不可解析**。

修复（最保守：只补缺失组件定义，零路由 / 字段 / 错误码 / 事件 / 错误码变更）：
- app / agent 补 `components.parameters.cursor` / `limit`（与既有内联写法同形，schema 复用
  `common.schema.json#/$defs/Cursor`）；
- admin 补 `client` / `status` / `cursor` / `limit` 四个参数与 `capacity`（429）响应，
  响应体与 app / agent 同名响应逐字同形；
- agent 的动态流 `agentListMomentFeed` / `agentListPersonalSpace` 两个 operation 原先漏了
  分页参数引用（实现侧 `MomentRoutes` 明确 `allowedQueryParams = setOf("cursor","limit")`），
  按 app 面对等补齐。

判据（只加不减）：
1. `contracts/openapi/*.yaml`（与 `contracts/asyncapi/*.yaml`）里**每一个**内部
   `#/components/<section>/<name>` 引用都必须解析到同文件 `components.<section>.<name>`；
2. 扫描面非平凡：文档数 ≥5、内部引用数 ≥20，且必须包含五条活体引用
   （admin 的 `parameters/status` / `responses/capacity`、app 与 agent 的
   `parameters/cursor`、agent 的 `parameters/limit`）——这五条正是本轮修复前的悬空项；
3. 兄弟引用（`../schemas/*.schema.json#/$defs/X`）不参与本判据（由 `contract validate` 的
   `$defs` 面覆盖），本判据只看**同文件**内部引用；
4. 纯函数负向自证：虚构 section / 虚构组件名必须返回问题，真实引用必须返回空。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 246 / 251 / 252）：
- 只看 YAML 文本里的 `#/components/...` 字面量（即 `$ref` 的 fragment 形态），
  不推断 `parameters` 数组里内联写的参数是否与该 operation 的业务语义匹配——那需要语义判断；
- 不要求"组件被引用"（孤儿组件不算缺陷：`components` 允许为后续接口预留，
  与 `$defs` 孤儿口径不同——`$defs` 是数据模型，`components` 是文档片段）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
CONTRACTS = REPO_ROOT / "contracts"
OPENAPI = CONTRACTS / "openapi"
ASYNCAPI = CONTRACTS / "asyncapi"

# 同文件内部组件引用：`#/components/<section>/<name>`
INTERNAL_REF = re.compile(r"#/components/([A-Za-z]+)/([A-Za-z0-9_.-]+)")

REQUIRED_REFS = {
    ("openchat.admin.v1.yaml", "parameters", "status"),
    ("openchat.admin.v1.yaml", "responses", "capacity"),
    ("openchat.app.v1.yaml", "parameters", "cursor"),
    ("openchat.agent.v1.yaml", "parameters", "limit"),
    ("openchat.agent.v1.yaml", "parameters", "cursor"),
}


def spec_files() -> list[Path]:
    return sorted(OPENAPI.glob("*.yaml")) + sorted(ASYNCAPI.glob("*.yaml"))


def internal_refs(text: str) -> set[tuple[str, str]]:
    return set(INTERNAL_REF.findall(text))


def dangling_refs(name: str, text: str, doc: dict) -> list[tuple[str, str]]:
    """纯函数：返回该文档里解析不到组件的 `(section, name)` 清单（空 = 通过）。"""
    components = (doc or {}).get("components") or {}
    problems: list[tuple[str, str]] = []
    for section, component in sorted(internal_refs(text)):
        bucket = components.get(section)
        if not isinstance(bucket, dict) or component not in bucket:
            problems.append((section, component))
    return problems


class OpenapiInternalRefTest(unittest.TestCase):
    def test_every_internal_ref_resolves(self) -> None:
        failures: list[str] = []
        for path in spec_files():
            text = path.read_text(encoding="utf-8")
            doc = yaml.safe_load(text) or {}
            problems = dangling_refs(path.name, text, doc)
            for section, component in problems:
                failures.append(f"{path.name}: #/components/{section}/{component} 未定义")
        self.assertEqual([], failures, "OpenAPI/AsyncAPI 内部 $ref 解析失败")

    def test_scan_surface_nontrivial(self) -> None:
        files = spec_files()
        self.assertGreaterEqual(len(files), 5, "契约源规范文件数过少")
        refs: set[tuple[str, str, str]] = set()
        for path in files:
            for section, component in internal_refs(path.read_text(encoding="utf-8")):
                refs.add((path.name, section, component))
        self.assertGreaterEqual(len(refs), 20, "内部引用数量过少")
        missing = REQUIRED_REFS - refs
        self.assertEqual(set(), missing, "缺少本轮修复前悬空项的活体覆盖")

    def test_sibling_schema_refs_not_judged_here(self) -> None:
        """兄弟文件引用（../schemas/...）不参与本判据；内部引用才算。"""
        self.assertEqual(set(), internal_refs("../schemas/common.schema.json#/$defs/Cursor"))
        self.assertEqual({("parameters", "cursor")},
                         internal_refs("#/components/parameters/cursor"))

    def test_dangling_detected_by_pure_function(self) -> None:
        doc = {"components": {"parameters": {"cursor": {"name": "cursor"}}}}
        good = '{"a": {"$ref": "#/components/parameters/cursor"}}'
        self.assertEqual([], dangling_refs("probe.yaml", good, doc))
        bad_section = '{"a": {"$ref": "#/components/responses/capacity"}}'
        self.assertEqual([("responses", "capacity")],
                         dangling_refs("probe.yaml", bad_section, doc))
        bad_name = '{"a": {"$ref": "#/components/parameters/fabricated-probe"}}'
        self.assertEqual([("parameters", "fabricated-probe")],
                         dangling_refs("probe.yaml", bad_name, doc))


if __name__ == "__main__":
    unittest.main()
