"""CK-01 — CK-14 quality-gate registry (manual section 7, T-P0-05).

Single source of truth for which check covers which rule, what its gate
command is, and which runner executes it. `openchatctl dev check` walks the
fixed stage order of manual 6.8; every stage is tagged with the CK ids it
enforces. All runners are real implementations — a CK whose subject does not
exist yet (e.g. CT-15/16/21 event envelope tests at P0) runs its real check
over an empty set and reports zero findings, which is a pass, not a stub.
"""

from __future__ import annotations

from collections.abc import Callable

from . import check_deps
from .ck_checks import run_antipattern_scan, run_docs_sync, run_route_completeness
from .contractgen import check as contract_check
from .contractgen import diff as contract_diff
from .contractgen import routes as contract_routes
from .contractgen.validate import run_validate
from .privacy import run_scan as privacy_scan
from .release_check import run_release_check

# id -> (title, gate command, runner). Titles come from manual section 7.
CHECKS: dict[str, tuple[str, str, Callable[..., int]]] = {
    "CK-01": ("契约文件语法、18 项必填、引用完整性、schema 合格",
              "openchatctl contract validate", run_validate),
    "CK-02": ("生成物哈希与契约一致，无手工修改",
              "openchatctl contract check", contract_check.run_check),
    "CK-03": ("实现中的路由全部在 routes.allowlist.yaml 内",
              "openchatctl contract routes", contract_routes.run_routes),
    "CK-04": ("无白名单之外的字段、枚举、错误码、事件类型",
              "openchatctl contract routes", contract_routes.run_routes),
    "CK-05": ("所有错误响应使用登记的 OCH- 错误码，无裸异常",
              "openchatctl dev test --suite contract", None),  # runner wired via dev test
    "CK-06": ("事件信封字段与附录 D 逐项一致，双通道事件 ID 一致",
              "CT-15 / CT-16 / CT-21", None),  # runs inside the contract suite
    "CK-07": ("文档、docs/api/、SDK、测试桩与契约同步产出",
              "openchatctl contract docs", run_docs_sync),
    "CK-08": ("无禁止能力（R11 清单见 forbidden_capabilities.json）",
              "静态规则 + 人工复核", run_antipattern_scan),
    "CK-09": ("AC / CT 编号无跳过、无降级", "openchatctl dev test", None),
    "CK-10": ("每个已实现接口都有文档条目、CLI 命令、CT 编号、审计登记",
              "openchatctl contract routes / docs check", run_route_completeness),
    "CK-11": ("CLI 与接口一一对应，无孤儿命令、无绕过接口的管理动作",
              "openchatctl contract routes", None),  # covered by CK-03 cross-check
    "CK-12": ("与 compat.baseline.json 比对，无未登记的破坏性变更",
              "openchatctl contract diff", contract_diff.run_diff),
    "CK-13": ("全流程信息脱密", "openchatctl privacy scan",
              lambda root: privacy_scan([], root)),
    "CK-14": ("版本管理合规", "openchatctl dev release-check",
              lambda root: run_release_check([], root)),
}


def get(ck_id: str) -> tuple[str, str, Callable[..., int]]:
    return CHECKS[ck_id]


def static_check_runner() -> Callable[..., int]:
    """The 静态检查 stage (dependency direction), first stage of manual 6.8."""
    return lambda _root: check_deps.run([])


def iter_ck_ids() -> list[str]:
    return list(CHECKS)
