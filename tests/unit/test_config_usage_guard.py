"""封闭守卫：`config_dict.json` 登记的每个运行期配置变量都必须在实现侧被真实读取，
或显式登记为「无读取点」并写明机制（D-A-224）。

动机：`docs check` 只校验「示例文件里的变量必须在字典内、且值留空」（示例 → 字典），
`config check` 只校验「字典内 64 项的必填与取值域」；**没有任何判据回答「字典登记的变量
是否真的被代码读取」**（字典 → 实现）。新增变量登记却忘接线、或删掉读取点而字典仍保留，
都不会有任何检查报错，运维照着附录 I 设了变量却**静默无效**。
这与 D-A-214（事件登记但从不发射）、D-A-215（错误码登记但不可达）是同一族静默缺口。

口径（唯一正确口径，勿改）：
  - 证据面只认 main 源集：`server/` `relay/` `tools/` `adapters/` `deploy/` `config/**` 之外的实现代码；
  - 排除 `config/`（示例文件按 `docs check` 要求必须列出全部 64 个名字，属声明面而非使用面）、
    `docs/`、`tests/`、`contracts/`、`web/`（前端不读服务端运行期变量）、
    以及字典机械本身 `config_dict.json` / `docscmd.py` / `configcmd.py`（它们必然包含全部名字）；
  - 证据形态：变量名以完整标识符出现（源码里就是 `${OCH_...}` / `"OCH_..."` / `require("OCH_...")`）。

判据**双向封闭**：
  - 字典新增变量且无读取点、也不在快照 → FAILED；
  - 快照里的变量后来接了线却仍留在快照 → 也 FAILED（快照必须保持「当前事实」）。

负向可验证：虚构一个 `OCH_FABRICATED_PROBE` 加入字典 → 本守卫必须 FAILED。
"""

from __future__ import annotations

import json
import subprocess
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

DICT_JSON = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"

IMPLEMENTATION_ROOTS = ("server/", "relay/", "tools/", "adapters/", "deploy/")

EXCLUDED_PREFIXES = (
    "config/",
    "docs/",
    "tests/",
    "contracts/",
    "web/",
)

# 字典机械本身必然包含全部变量名，不构成「被读取」证据
EXCLUDED_FILES = (
    "tools/openchatctl/openchatctl/config_dict.json",
    "tools/openchatctl/openchatctl/docscmd.py",
    "tools/openchatctl/openchatctl/configcmd.py",
)

TEST_SEGMENTS = ("src/test/", "/test/", "src/androidTest/", "/tests/")

SUFFIXES = {".kt", ".java", ".py", ".sh", ".ps1", ".bat", ".cmd", ".kts", ".yaml", ".yml", ".service"}

# 冻结快照：变量 -> (类别, 理由)。
# 类别 `not-wired` 表示该变量当前无任何读取点（运维设置后静默无效，见 KI-018）；
# 类别 `api-parameter` 表示同一语义已实现但以显式构造参数暴露，未接环境变量。
UNWIRED = {
    "OCH_SERVER_STABLE_ID": (
        "api-parameter",
        "稳定服务器 ID 由身份引导（T-P1-07 ServerIdentityBootstrap）在首次启动时生成并持久化，"
        "后续从数据库 / 身份文件读取；按设计不由环境变量覆盖，避免运维误改导致服务器身份漂移。",
    ),
    "OCH_API_REQUEST_TIMEOUT_MS": (
        "not-wired",
        "HTTP 请求超时沿用 Ktor / JDK 客户端默认值，无读取点；运维按附录 I 设置后静默无效（KI-018）。",
    ),
    "OCH_EVENT_RETENTION_DAYS": (
        "not-wired",
        "事件保留期清理任务尚未实现（D-A-044 明确「保留期随清理任务统一处理」），"
        "事件表只增不删；运维设置后静默无效（KI-018）。",
    ),
    "OCH_EVENT_RETENTION_MAX_PER_ACCOUNT": (
        "not-wired",
        "同 OCH_EVENT_RETENTION_DAYS：按账号事件条数上限依赖未实现的清理任务；运维设置后静默无效（KI-018）。",
    ),
    "OCH_ACCOUNT_DND_DEFAULT_WINDOW": (
        "not-wired",
        "账号免打扰窗口在 v0.1.0 无实现面（无 DND 域服务与存储），仅有字典与示例声明；运维设置后静默无效（KI-018）。",
    ),
    "OCH_ACCOUNT_DND_TIMEZONE_SOURCE": (
        "not-wired",
        "同上：DND 时区来源随 DND 功能缺席（v0.1.0 无实现面）；运维设置后静默无效（KI-018）。",
    ),
    "OCH_ACCOUNT_PROACTIVE_SWITCH_DEFAULT": (
        "not-wired",
        "主动消息开关默认值在 v0.1.0 无实现面（无主动消息域），仅有字典与示例声明；运维设置后静默无效（KI-018）。",
    ),
    "OCH_GROUP_MAX_MEMBERS": (
        "not-wired",
        "群成员上限目前取常量 `GroupLimits.BASELINE_MAX_MEMBERS_PER_GROUP = 100`（GroupModels.kt），"
        "未接本变量——运维把上限调高 / 调低都不生效（KI-018）。",
    ),
    "OCH_BACKUP_ENCRYPTION_ENABLED": (
        "api-parameter",
        "同一语义已实现为 `BackupOptions.encryptionEnabled`（默认 true，D-A-149—152 的 AES-256-GCM 路径），"
        "由调用方显式传入；不读环境变量（避免「设了 env 却未传参」造成加密状态与运维预期不一致）。",
    ),
    "OCH_BACKUP_PRE_RESTORE_COPIES": (
        "api-parameter",
        "同一语义已实现为 `RestoreOptions.preRestoreCopies`（默认 1，构造即校验 ≥1，D-A-153），"
        "由调用方显式传入；不读环境变量。",
    ),
    "OCH_LOG_LEVEL": (
        "not-wired",
        "日志级别由日志框架配置决定，服务端未读取本变量；运维设置后静默无效（KI-018）。",
    ),
    "OCH_LOG_PRIVACY_RETENTION_DAYS": (
        "not-wired",
        "日志脱密保留期无清理作业实现（v0.1.0 无日志保留任务）；运维设置后静默无效（KI-018）。",
    ),
    "OCH_CLI_DEFAULT_SERVER_URL": (
        "not-wired",
        "openchatctl 业务命令目前要求显式 `--server <url>`（`bizcmd.py` 缺参即退出码 2），"
        "未读取本变量做默认值；运维设置后静默无效（KI-018）。",
    ),
    "OCH_CLI_TOKEN_ENV": (
        "not-wired",
        "openchatctl 目前要求显式 `--token <bearer>`，未支持「从本变量指定的环境变量取令牌」；运维设置后静默无效（KI-018）。",
    ),
    "OCH_CLI_COMMAND_TIMEOUT_SECONDS": (
        "not-wired",
        "openchatctl 超时按命令自带 `--timeout` 参数解析，未读取本变量做全局默认；运维设置后静默无效（KI-018）。",
    ),
    "OCH_CONTRACTS_DIR": (
        "not-wired",
        "契约工具以模块常量 `contractgen.model.CONTRACTS_DIR = REPO_ROOT / \"contracts\"` 定位契约源，"
        "未读取本变量；运维设置后静默无效（KI-018）。",
    ),
    "OCH_CONTRACTS_GENERATED_DIR": (
        "not-wired",
        "生成物目录同样由模块内相对路径约定（`contracts/generated`）决定，未读取本变量；运维设置后静默无效（KI-018）。",
    ),
}

ALLOWED_CATEGORIES = {"not-wired", "api-parameter"}


def _tracked_files() -> list[str]:
    out = subprocess.run(
        ["git", "ls-files"], cwd=REPO_ROOT, capture_output=True, text=True, check=True
    ).stdout.splitlines()
    return [
        f
        for f in out
        if f
        and any(f.startswith(r) for r in IMPLEMENTATION_ROOTS)
        and not any(f.startswith(p) for p in EXCLUDED_PREFIXES)
        and f not in EXCLUDED_FILES
        and not any(seg in f for seg in TEST_SEGMENTS)
        and Path(f).suffix.lower() in SUFFIXES
    ]


def _registered_names() -> list[str]:
    data = json.loads(DICT_JSON.read_text(encoding="utf-8"))
    names: list[str] = []
    for entry in data["variables"]:
        if isinstance(entry, str):
            names.append(entry)
        else:
            names.append(entry.get("name") or entry.get("env") or entry.get("key"))
    return names


class ConfigUsageGuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.names = _registered_names()
        cls.corpus = "\n".join(
            (REPO_ROOT / f).read_text(encoding="utf-8", errors="replace")
            for f in _tracked_files()
        )
        cls.used = {n for n in cls.names if n in cls.corpus}

    def test_dictionary_is_non_trivial(self):
        # 守卫自身健全性：字典非空、名字唯一、全部 OCH_ 前缀，否则下列断言可能恒真。
        self.assertEqual(len(self.names), len(set(self.names)), "CFG 变量重复登记")
        self.assertGreaterEqual(len(self.names), 60, "CFG 字典异常偏小")
        for name in self.names:
            self.assertRegex(name, r"^OCH_[A-Z0-9_]+$", f"变量名不符合 OCH_ 前缀约定：{name}")

    def test_every_registered_variable_is_read_or_declared(self):
        undeclared = [
            n for n in self.names if n not in self.used and n not in UNWIRED
        ]
        self.assertEqual(
            undeclared,
            [],
            "以下已登记运行期配置在实现侧无任何读取点、且未登记为无读取点"
            "（运维按附录 I 设置后静默无效）：" + ", ".join(undeclared),
        )

    def test_unwired_snapshot_has_no_stale_entries(self):
        # 另一方向：某变量已接线却仍留在快照 → 快照不再是当前事实，必须移除。
        stale = sorted(n for n in UNWIRED if n in self.used)
        self.assertEqual(
            stale,
            [],
            "以下变量已有读取点，但仍留在无读取点快照中（快照已失真，请移除）：" + ", ".join(stale),
        )

    def test_unwired_entries_are_registered_categorised_and_reasoned(self):
        unknown = sorted(n for n in UNWIRED if n not in self.names)
        self.assertEqual(unknown, [], "快照含字典里不存在的变量：" + ", ".join(unknown))
        for name, (category, reason) in UNWIRED.items():
            self.assertIn(category, ALLOWED_CATEGORIES, f"{name} 类别不合法：{category}")
            self.assertGreaterEqual(len(reason), 20, f"{name} 理由过于简略")
            # `not-wired` 必须指向 KI-018，保证「静默无效」在问题清单里可追溯
            if category == "not-wired":
                self.assertIn("KI-018", reason, f"{name} 属静默无效类，理由须登记 KI-018")

    def test_guard_detects_a_fabricated_variable(self):
        # 负向自证：虚构变量必须被同一判据判为「无读取点且未登记」，证明绿不是恒真。
        fabricated = "OCH_FABRICATED_PROBE"
        self.assertNotIn(fabricated, self.names)
        self.assertNotIn(fabricated, self.used)
        self.assertNotIn(fabricated, UNWIRED)
        by_predicate = [
            n
            for n in self.names + [fabricated]
            if n not in self.used and n not in UNWIRED
        ]
        self.assertEqual(by_predicate, [fabricated])


if __name__ == "__main__":
    unittest.main()
