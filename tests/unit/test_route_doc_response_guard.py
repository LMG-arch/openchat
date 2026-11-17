"""单接口页第 8 项点名错误码的 HTTP 状态，必须在对应 OpenAPI operation 的 `responses` 中声明（D-A-257）。

已有判据覆盖的错误码面（都不碰「operation 是否声明该状态」）：
- `test_error_code_docs_guard.py`（D-A-225）守「文档里的 `OCH-nnnn` 必须已登记」与
  `docs/error-codes.md` 行集合 / HTTP / retryable 逐行相等；
- `test_docs_error_semantics_guard.py`（D-A-250）守「文档就地叙述的状态 / 可重试性与字典一致」；
- `test_route_doc_pair_guard.py`（D-A-254）守单接口页第 4 项二元组、第 18 项 CLI 名、
  页面内错误码**是否登记**（不查状态）；
- CK-03 只比对 allowlist ↔ OpenAPI 的 `(方法, 路径)`；
- `test_openapi_ref_guard.py`（D-A-256）守内部 `$ref` 可解析。

于是「页面承诺的 HTTP 状态在契约 operation 里根本没声明」这一面全绿。而它的后果很具体：
按 OpenAPI 生成的客户端**只为已声明状态产出分支**。页面写着
「`OCH-4003`（版本门，409）」，实现侧版本门是**全局**的
（`AppRoutes.executeStandardRead` 对全部读路由校验 `X-Openchat-Api-Version`，
`WritePipeline` 第 1 步对全部写路由校验，不一致即 `OCH_4003` / 409），
但 operation 只声明 200/400/401/403/… 时，第三方拿到 409 会落进「未知状态码」路径，
**错误处理分支永远进不去**。

**本轮实测抓到真实缺陷**：13 组 `(方法, 状态)` 组合、**156 处页面实例**的状态在契约里没声明，
按状态分布 409（`OCH-4001` / `4002` / `4003` / `4004`）、422（`OCH-1001` / `1007`）、
400（`OCH-1002` / `1005`）、403（`OCH-3004` / `3005`）、415（`OCH-1006`）、429（`OCH-5001`）。
修复（最保守、纯 additive）：**只补缺失状态声明**，不删不改既有 `responses`；每个状态引用哪个
`#/components/responses/*` 组件，取**同文件内其它 operation 的多数派**（不新造组件、不新造语义）；
只处理「页面第 8 项点名了该码」的情形，不推测页面未点名的错误。relay 文件的
`registrations` / `heartbeats` 两处 422 沿用同文件既有 `badRequest` 组件（该文件 `components.responses`
本身没有 422 计数的多数派，但 `badRequest` 就是 4xx 输入错误组件）。

判据（只加不减）：
1. 每页第 8 项点名的每个 `OCH-nnnn`，其字典 `http_status` 必须出现在该页第 4 项 `(方法, 路径)`
   对应 operation 的 `responses` 键集合里；违约点名页面 / 二元组 / 错误码 / 状态 / 实际声明集；
2. 扫描面非平凡：页面 ≥130、operation ≥130、被点名状态判定次数 ≥300、错误码字典 ≥40，
   且必须包含三条活体组合（`GET /api/app/v1/relations` 的 409、`POST /api/relay/v1/heartbeats`
   的 422、`GET /api/admin/v1/moderation/reports` 的 422）——三条都是本轮修复前实测缺失项；
3. 纯函数负向自证：虚构状态 / 已声明状态必须分别返回问题与空。

口径取舍（宁窄不宽，同 D-A-237 / 245 / 249 / 250 / 254 / 255 / 256）：
- 只看第 8 项的**错误码**与其字典状态，**不看**页面括号里手写的状态数字（那由 D-A-250 守，
  两者互补：D-A-250 查「写没写错」，本判据查「契约有没有声明」）；
- 不要求 operation 只声明页面点名的状态（多声明是契约的防御性冗余，判红等于逼人删掉正确内容）；
- 不查第 3 项 / 第 6 项 / 第 10 项里顺带出现的错误码（那是措辞与参数说明，不是错误码清单）。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
ROUTE_DOCS = REPO_ROOT / "docs" / "api" / "routes"
OPENAPI = REPO_ROOT / "contracts" / "openapi"
ERRORS = REPO_ROOT / "contracts" / "errors.yaml"

PAIR = re.compile(r"`(GET|POST|PATCH|PUT|DELETE)\s+(/api/[^`\s]+)`")
CODE = re.compile(r"OCH-\d{4}")
ROW = re.compile(r"^\|\s*(\d+)\s*\|")

REQUIRED_CASES = {
    ("GET", "/api/app/v1/relations", "409"),
    ("POST", "/api/relay/v1/heartbeats", "422"),
    ("GET", "/api/admin/v1/moderation/reports", "422"),
}


def error_statuses() -> dict[str, str]:
    doc = yaml.safe_load(ERRORS.read_text(encoding="utf-8"))
    return {e["code"]: str(e["http_status"]) for e in doc["errors"]}


def operation_responses() -> dict[tuple[str, str], set[str]]:
    ops: dict[tuple[str, str], set[str]] = {}
    for path in sorted(OPENAPI.glob("*.yaml")):
        doc = yaml.safe_load(path.read_text(encoding="utf-8"))
        for route, item in (doc.get("paths") or {}).items():
            for method, op in item.items():
                if method.lower() not in ("get", "post", "put", "patch", "delete"):
                    continue
                ops[(method.upper(), route)] = {
                    str(code) for code in (op.get("responses") or {})
                }
    return ops


def row_cells(text: str) -> dict[str, str]:
    cells: dict[str, str] = {}
    for line in text.splitlines():
        m = ROW.match(line)
        if not m:
            continue
        parts = line.split("|")
        if len(parts) >= 5:
            cells[m.group(1)] = parts[3].strip()
    return cells


def missing_statuses(
    error_cell: str,
    pair: tuple[str, str],
    declared: set[str],
    statuses: dict[str, str],
) -> list[tuple[str, str]]:
    """纯函数：返回 `(错误码, 未声明的状态)` 清单（空 = 通过）。"""
    problems: list[tuple[str, str]] = []
    for code in dict.fromkeys(CODE.findall(error_cell)):
        want = statuses.get(code)
        if want is None or want in declared:
            continue
        problems.append((code, want))
    return problems


class RouteDocResponseTest(unittest.TestCase):
    def test_declared_statuses_cover_documented_codes(self) -> None:
        statuses = error_statuses()
        ops = operation_responses()
        failures: list[str] = []
        for page in sorted(ROUTE_DOCS.glob("*.md")):
            cells = row_cells(page.read_text(encoding="utf-8"))
            pair = PAIR.search(cells.get("4", ""))
            if not pair:
                continue
            key = (pair.group(1), pair.group(2))
            declared = ops.get(key)
            if declared is None:
                failures.append(f"{page.name}: operation 未登记 {key}")
                continue
            for code, status in missing_statuses(cells.get("8", ""), key, declared, statuses):
                failures.append(
                    f"{page.name}: {code} 的 {status} 未在 {key[0]} {key[1]} 的 responses 声明"
                    f"（实际声明 {sorted(declared)}）"
                )
        self.assertEqual([], failures, "页面承诺的错误状态在契约 operation 中缺失")

    def test_scan_surface_nontrivial(self) -> None:
        statuses = error_statuses()
        ops = operation_responses()
        self.assertGreaterEqual(len(statuses), 40, "错误码字典过小")
        self.assertGreaterEqual(len(ops), 130, "operation 数量过少")
        pages = sorted(ROUTE_DOCS.glob("*.md"))
        self.assertGreaterEqual(len(pages), 130, "单接口页数量过少")
        checked = 0
        seen: set[tuple[str, str, str]] = set()
        for page in pages:
            cells = row_cells(page.read_text(encoding="utf-8"))
            pair = PAIR.search(cells.get("4", ""))
            if not pair:
                continue
            key = (pair.group(1), pair.group(2))
            declared = ops.get(key, set())
            for code in dict.fromkeys(CODE.findall(cells.get("8", ""))):
                want = statuses.get(code)
                if want is None:
                    continue
                checked += 1
                seen.add((key[0], key[1], want))
        self.assertGreaterEqual(checked, 300, "被点名错误码的判定次数过少")
        missing = REQUIRED_CASES - seen
        self.assertEqual(set(), missing, "缺少本轮修复前缺失项的活体覆盖")

    def test_pure_function_negative_self_proof(self) -> None:
        statuses = {"OCH-4003": "409", "OCH-1002": "400"}
        declared = {"200", "400"}
        self.assertEqual([("OCH-4003", "409")],
                         missing_statuses("OCH-4003（版本门，409）", ("GET", "/x"), declared, statuses))
        self.assertEqual([],
                         missing_statuses("OCH-1002（缺幂等键，400）", ("GET", "/x"), declared, statuses))
        self.assertEqual([], missing_statuses("", ("GET", "/x"), declared, statuses))
        self.assertEqual([("OCH-4003", "409")],
                         missing_statuses("OCH-4003", ("GET", "/x"), set(), statuses))


if __name__ == "__main__":
    unittest.main()
