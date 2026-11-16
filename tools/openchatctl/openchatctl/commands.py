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

from . import bizcmd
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
    # ---- T-P2-09 / KI-005：业务命令族，命令名与 routes.allowlist.yaml 的 cli 列逐字对应 ----
    ("conversation list",
     "conversation list --server <url> --token <bearer> [--surface app|agent] "
     "[--cursor <token>] [--limit <n>] [--json] [--timeout <seconds>]",
     "会话列表（GET /api/{app,agent}/v1/conversations，FR-MSG-010，keyset 游标分页）",
     "FG-08 / CT-08 / 手册 6.7 / 6.10", bizcmd.runner("conversation list")),
    ("conversation history",
     "conversation history --server <url> --token <bearer> --conversation <id> "
     "[--surface app|agent] [--cursor <token>] [--limit <n>] [--json]",
     "会话历史游标分页与已读位置（GET /conversations/{id}/messages，FR-MSG-001 / 019）",
     "FG-08 / CT-08 / 手册 6.7", bizcmd.runner("conversation history")),
    ("conversation send",
     "conversation send --server <url> --token <bearer> --conversation <id> "
     "(--text <text> | --media <media_id> | --forward-from <message_id>) [--quoted <message_id>] "
     "--idempotency-key <key> [--surface app|agent] [--json]",
     "会话内发送消息（POST /conversations/{id}/messages，正文 / 媒体 / 转发三选一）",
     "FG-08 / FG-09 / CT-08 / 手册 2.7 / 6.7", bizcmd.runner("conversation send")),
    ("conversation read",
     "conversation read --server <url> --token <bearer> --conversation <id> --seq <n> "
     "--idempotency-key <key> [--surface app|agent] [--json]",
     "推进已读位置（PATCH /conversations/{id}/read_position，单调不回退，FR-MSG-019）",
     "FG-08 / CT-08 / 手册 2.7 / 6.7", bizcmd.runner("conversation read")),
    ("conversation sync",
     "conversation sync --server <url> --token <bearer> [--surface app|agent] "
     "[--cursor <token>] [--limit <n>] [--json]",
     "多设备同步补拉（GET /sync，全局序号游标后的新消息 / 已读 / 撤回 / 删除标记）",
     "FG-08 / CT-08 / 手册 6.7", bizcmd.runner("conversation sync")),
    ("message send",
     "message send --server <url> --token <bearer> --to <account_id> "
     "(--text <text> | --media <media_id> | --forward-from <message_id>) [--quoted <message_id>] "
     "--idempotency-key <key> [--surface app|agent] [--json]",
     "发送消息（POST /messages，与真人入口同一实现 R06，幂等重放返回首次结果）",
     "FG-09 / CT-09 / 手册 2.7 / 6.7", bizcmd.runner("message send")),
    ("message recall",
     "message recall --server <url> --token <bearer> --message <id> --idempotency-key <key> "
     "[--surface app|agent] [--json]",
     "撤回消息（DELETE /messages/{id}，发送者本人在 CFG-38 窗口内，超窗 OCH-4007）",
     "FG-09 / CT-09 / 手册 2.7 / 6.7", bizcmd.runner("message recall")),
    ("message delete",
     "message delete --server <url> --token <bearer> --message <id> --idempotency-key <key> "
     "[--surface app|agent] [--json]",
     "仅自己视图删除（DELETE /messages/{id}/self_view，与撤回语义分离 H19）",
     "FG-09 / CT-09 / 手册 2.7 / 6.7", bizcmd.runner("message delete")),
    ("message search",
     "message search --server <url> --token <bearer> --q <关键词> [--surface app|agent] "
     "[--cursor <token>] [--limit <n>] [--json]",
     "消息搜索（GET /messages/search，结果按会话隔离，排除已撤回与自己删除的消息）",
     "FG-09 / CT-09 / 手册 6.7", bizcmd.runner("message search")),
    ("event subscribe",
     "event subscribe --server <url> --token <bearer> [--url <https-url> [--event-type <type> ...] "
     "--idempotency-key <key>] [--json]",
     "Webhook 订阅：不带 --url 列出本人订阅（GET），带 --url 创建订阅（POST，https 强制）",
     "FG-15 / CT-15 / 规格 7.8 / 手册 2.7 / 6.7", bizcmd.runner("event subscribe")),
    ("event deliveries",
     "event deliveries --server <url> --token <bearer> [--cursor <token>] [--limit <n>] [--json]",
     "本人投递记录查询（GET /webhooks/deliveries，按事件 server_seq 升序分页）",
     "FG-15 / CT-15 / 手册 6.7", bizcmd.runner("event deliveries")),
    ("event replay",
     "event replay --server <url> --token <bearer> --event <event_id> --idempotency-key <key> "
     "[--json]",
     "手工补投死信（POST /webhooks/deliveries/{event_id}/replay，只对 dead 重置预算）",
     "FG-15 / CT-15 / 手册 2.7 / 6.7", bizcmd.runner("event replay")),
    ("usage query",
     "usage query --server <url> --token <bearer> [--cursor <token>] [--limit <n>] [--json]",
     "自身接口调用 / 错误 / 审计查询（GET /usage，只返回调用方有权查看的范围）",
     "FG-15 / CT-21 / 手册 2.13 / 6.7", bizcmd.runner("usage query")),
]

COMMAND_NAMES = [c[0] for c in COMMANDS]


def find(name: str) -> tuple[str, str, str, str, Callable[[list[str], Path], int]] | None:
    for entry in COMMANDS:
        if entry[0] == name:
            return entry
    return None
