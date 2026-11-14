"""openchatctl command registry (manual 6.7 / 6.10, T-P0-06).

Single table every command is registered in: name, usage line, help text,
rule/contract references and runner. `__main__` dispatches and renders help
from this table only — adding a command means adding a row here, never a
new if-chain. Runner signature is uniform: `runner(argv, repo_root) -> int`.

Every entry is a real implementation (R75: no stub commands); unregistered
names are refused with exit 2 by the dispatcher.
"""

from __future__ import annotations

from collections.abc import Callable
from pathlib import Path

from . import check_deps
from . import configcmd
from . import devcmd
from . import devtrace
from . import docscmd
from . import privacy
from . import release_check
from . import servercmd
from .ck_checks import run_docs_sync
from .contractgen import check as contract_check
from .contractgen import diff as contract_diff
from .contractgen import generate as contract_generate
from .contractgen import routes as contract_routes
from .contractgen.validate import run_validate


def _noarg(runner: Callable[[], int]) -> Callable[[list[str], Path], int]:
    return lambda _argv, _root: runner()


# (name, usage, help, refs, runner)
COMMANDS: list[tuple[str, str, str, str, Callable[[list[str], Path], int]]] = [
    ("check-deps", "check-deps",
     "静态依赖方向检查（计划书 3.3 模块矩阵 + Kotlin import）",
     "计划书 3.3", lambda argv, _root: check_deps.run(argv)),
    ("config check", "config check <file.env> [...]",
     "配置校验：变量名必须带 OCH_ 前缀且在附录 I 字典内（含 I.14 禁止项拦截）",
     "附录 I / I.14 / R03", configcmd.run_check),
    ("contract validate", "contract validate",
     "CK-01：契约源语法、必填项、引用完整性、schema 合法性校验",
     "CK-01 / 手册 7", _noarg(run_validate)),
    ("contract generate", "contract generate",
     "由契约源生成 contracts/generated/ 只读产物（可复现）",
     "CK-01 前置 / 手册 3.4", _noarg(contract_generate.run_generate)),
    ("contract check", "contract check",
     "CK-02：重放生成并逐字节比对 + manifest 哈希审计，手改生成物即失败",
     "CK-02 / R05", _noarg(contract_check.run_check)),
    ("contract routes", "contract routes",
     "CK-03 / CK-04 / CK-11：路由白名单与 OpenAPI 双向核对、错误码与事件字典报告",
     "CK-03 / CK-04 / CK-11 / R02", _noarg(contract_routes.run_routes)),
    ("contract diff", "contract diff",
     "CK-12：与 compat.baseline.json 指纹比对，未登记破坏性变更即失败",
     "CK-12 / R15 / R21", _noarg(contract_diff.run_diff)),
    ("contract baseline", "contract baseline",
     "写入 contracts/compat.baseline.json（生成器所有，仅契约变更时更新）",
     "CK-12 / 手册 3.4", _noarg(contract_diff.run_baseline)),
    ("contract docs", "contract docs",
     "CK-07：docs/api 条目与路由白名单同步核对",
     "CK-07 / R14", _noarg(run_docs_sync)),
    ("dev check", "dev check",
     "手册 6.8 唯一合法提交前一键检查：固定阶段顺序串起 CK-01—CK-14，任一失败退出码 4",
     "CK-01—CK-14 / R16", devcmd.run_check),
    ("dev test", "dev test --suite <s>",
     "测试层运行入口：unit / integration / contract / e2e / faults / security / all",
     "计划书 9.1 / 10.2", devcmd.run_test),
    ("dev release-check", "dev release-check [--json]",
     "CK-14：分支名 / 提交备注 / tag / PR 模板合规检查（R69—R74）",
     "CK-14 / R69—R74", release_check.run_release_check),
    ("dev trace", "dev trace <commit> [--json]",
     "可回溯链查询：commit → T → 编号引用 → 进度表 → CHANGELOG → tag（R73，断链退出码 4）",
     "R73 / 手册 12.6", devtrace.run_trace),
    ("docs check", "docs check",
     "示例配置与附录 I 字典逐项一致校验（DQ-11 / DQ-12：全覆盖 / 无废弃名 / 无真实值）",
     "DQ-11 / DQ-12 / 手册 3.5", docscmd.run_docs_check),
    ("privacy scan", "privacy scan [--json]",
     "CK-13：全 tracked 文件脱敏扫描，R67 逐条豁免（docs/privacy-exemptions.json）",
     "CK-13 / R63—R68 / 12.1—12.4", privacy.run_scan),
    ("privacy publish-check", "privacy publish-check [--json]",
     "CK-13 第四道：发布前人工逐项确认清单 + 扫描 / 豁免有效期机械检查（R64 / 12.3）",
     "CK-13 / R64 / 12.3", privacy.run_publish_check),
    ("server info", "server info --server <url> [--json] [--timeout <seconds>]",
     "读取服务器元信息与能力协商（GET /api/server/v1/metadata，匿名可读）",
     "FG-01 / CT-01 / 手册 6.7", servercmd.run_info),
    ("server health", "server health --server <url> [--json] [--timeout <seconds>]",
     "健康检查与依赖状态：可达性、稳定身份、版本对、联邦未启用声明（AC-38）",
     "FG-01 / CT-01 / 手册 6.7", servercmd.run_health),
]

COMMAND_NAMES = [c[0] for c in COMMANDS]


def find(name: str) -> tuple[str, str, str, str, Callable[[list[str], Path], int]] | None:
    for entry in COMMANDS:
        if entry[0] == name:
            return entry
    return None
