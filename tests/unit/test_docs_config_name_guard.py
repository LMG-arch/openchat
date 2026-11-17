"""docs/ 里点名的 `OCH_*` 运行期配置变量必须已在配置字典登记（D-A-245）。

D-A-234 修掉了「源代码里点名不存在 / 未登记的变量」的真实缺陷（群上限报错文案写
`OCH_MEMBER_MAX_PER_GROUP`，字典与实现都不存在，运维照文案设置永远静默无效）。
同一缺陷形态在**文档面**此前没有任何判据：`deployment.md` / `backup-restore.md` /
`relay-deployment.md` / `upgrade-and-backup-guide.md` / `agent-guide.md` 是运维与第三方
接入的唯一书面依据，写一个不存在或拼错的变量名时门禁全绿，运维照做既不生效也不报错
（与 KI-018 同一类「静默无效」故障，排障成本最高）。

本轮该判据一次性抓到真实缺陷：`docs/events-guide.md` 的心跳条目写成
`OCH_WS_PING_INTERVAL_SECONDS`（字典与实现都不存在，真实生效的是 CFG-16
`OCH_WS_HEARTBEAT_SECONDS`），已按字典改正；同一事实在
`contracts/asyncapi/openchat.events.v1.yaml` 里一直正确，说明是文档单点漂移而非口径分歧。

判据口径：
- 扫描面：`docs/*.md`，排除五份纯过程日志（记载历史叙述与虚构探针，属过程证据而非使用说明），
  并断言排除项真实存在（防「排除理由过期」变成静默豁免）；
- 只认配置变量形态 `OCH_` + 大写字母开头 + 至少两位 + 以字母数字结尾，
  天然排除错误码形态 `OCH-4001`（连字符）、裸前缀 `OCH_RELAY_`（结尾下划线）与
  占位写法 `OCH_xxx`（小写，不是真实变量名）；
- 变量名必须命中 `config_dict.json` 的 `variables[].name`（附录 I 唯一字典，CFG-01—64）；
- 不反向要求「字典里每个变量都要在文档出现」（文档颗粒度不是门禁面）。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DICT_JSON = REPO_ROOT / "tools" / "openchatctl" / "openchatctl" / "config_dict.json"
DOCS = REPO_ROOT / "docs"
# 纯过程日志：记载历史轮次与虚构探针，属过程证据而非使用说明（新增条目必须写明理由）
PROCESS_LOGS = {
    "01-progress.md",
    "working-notes.md",
    "decisions-auto.md",
    "worklog.md",
    "blockers.md",
}
# 变量名形态：至少两位、以字母数字结尾，因此裸前缀 `OCH_RELAY_`（结尾下划线）与
# 占位写法 `OCH_xxx`（小写）都不计入；错误码 `OCH-4001` 因连字符天然不匹配。
NAME = re.compile(r"\bOCH_[A-Z][A-Z0-9_]*[A-Z0-9]\b")
# 运维面活体变量：扫描面必须覆盖到「照做会改错」的文档，判据才不是恒真
REQUIRED = {
    "OCH_DATA_DIR",
    "OCH_BACKUP_DIR",
    "OCH_RELAY_URL",
    "OCH_PUSH_ADAPTER",
    "OCH_WS_HEARTBEAT_SECONDS",
}


def registered_names() -> set[str]:
    data = json.loads(DICT_JSON.read_text(encoding="utf-8"))
    return {str(entry["name"]) for entry in data["variables"]}


def documented_names() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for path in sorted(DOCS.glob("*.md")):
        if path.name in PROCESS_LOGS:
            continue
        text = path.read_text(encoding="utf-8")
        for match in NAME.finditer(text):
            found.setdefault(match.group(0), set()).add(path.name)
    return found


class DocsConfigNameGuardTest(unittest.TestCase):
    def test_every_documented_variable_is_registered(self):
        registered = registered_names()
        documented = documented_names()
        unregistered = {
            name: where for name, where in documented.items() if name not in registered
        }
        rendered = "; ".join(
            f"{name} @ {', '.join(sorted(where)[:3])}"
            for name, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"文档点名了未登记的配置变量：{rendered}")

    def test_scan_is_not_trivial(self):
        documented = documented_names()
        registered = registered_names()
        self.assertGreaterEqual(
            len(documented), 8, "文档变量扫描面过小，判据可能恒真：" + ", ".join(sorted(documented))
        )
        self.assertEqual(
            REQUIRED - set(documented),
            set(),
            "扫描未覆盖运维面的活体变量：" + ", ".join(sorted(REQUIRED - set(documented))),
        )
        self.assertEqual(len(registered), 64, "配置字典条数变化，附录 I 口径需复核")
        for name in PROCESS_LOGS:
            self.assertTrue((DOCS / name).exists(), f"排除项 {name} 不存在，排除理由需复核")

    def test_error_codes_and_bare_prefixes_are_not_variables(self):
        # 错误码 `OCH-4001`（连字符）、裸前缀 `OCH_RELAY_`（结尾下划线）、
        # 占位写法 `OCH_xxx`（小写）都不是真实变量名；只认 `OCH_` + 大写形态
        text = "OCH-4001 / OCH_RELAY_ / OCH_xxx / `OCH_DATA_DIR` / OCH_FABRICATED_PROBE"
        self.assertEqual(NAME.findall(text), ["OCH_DATA_DIR", "OCH_FABRICATED_PROBE"])

    def test_known_drift_name_stays_unregistered(self):
        # D-A-245 抓到的真实缺陷名：字典与实现都不存在，永不得回潮到文档
        registered = registered_names()
        self.assertNotIn("OCH_WS_PING_INTERVAL_SECONDS", registered)
        self.assertNotIn("OCH_MEMBER_MAX_PER_GROUP", registered)  # D-A-234 同族
        self.assertIn("OCH_WS_HEARTBEAT_SECONDS", registered)  # CFG-16 真实名
        self.assertNotIn(
            "OCH_WS_PING_INTERVAL_SECONDS",
            documented_names(),
            "心跳变量名必须使用 CFG-16 登记名 OCH_WS_HEARTBEAT_SECONDS",
        )

    def test_fabricated_variable_is_reported(self):
        # 负向自证：虚构变量名必须能被判据识别并点名（判据非恒真）
        registered = registered_names()
        self.assertNotIn("OCH_FABRICATED_PROBE", registered)
        self.assertEqual(NAME.findall("设置 OCH_FABRICATED_PROBE 即可"), ["OCH_FABRICATED_PROBE"])


if __name__ == "__main__":
    unittest.main()
