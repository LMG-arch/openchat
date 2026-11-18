"""契约版本号的唯一来源必须与已发布兼容基线一致（D-A-294）。

背景：`contracts/version.yaml` 按 CHG-001 是「契约版本与事件契约版本**唯一来源**」；
`contracts/compat.baseline.json` 是「已发布兼容性基线快照」（手册 3.6），`openchatctl contract diff`
拿它与当前契约集合比对，破坏性变更需登记 CHANGELOG 并升主版本。

实测取证（先测后施工，六项变异）：

| 变异 | 结果 |
|---|---|
| 基线 `contract_version` → `9.9.9` | 被抓（`test_release_metadata` 四处一致性 FAILED） |
| 基线 `routes` 之一 DELETE → PATCH | 被抓（CK-12 exit 4「breaking: route removed」） |
| 基线 `schema_defs` 之一 → `GhostView` | 被抓（CK-12 exit 4） |
| 基线 `event_contract_version` → `99` | 被抓（CK-12 exit 4） |
| **基线 `generated_from_contract_version` → `9.9.9`** | **全绿**（CK-01 / CK-02 / CK-12 / 39 项守卫全 OK） |
| **`version.yaml` `contract_version` → `0.2.0`**（基线仍 0.1.0） | **39 项守卫全 OK、CK-12 亦 OK** |

真实缺口：既有 `test_release_metadata.test_all_four_locations_match` 比的是
`ServerVersions.kt` / `asyncapi` / `compat.baseline.json` / `android build.gradle.kts` **四处**，
**`version.yaml` 不在其中**，`generated_from_contract_version` 也不在其中；
CK-12 只比「基线集合 vs 当前契约集合」，**不比版本号字段本身**。

后果：① 升 `version.yaml` 但未重生成基线时，`contract diff` 拿**旧基线**比对，把「相对旧基线
无变更」当成「无破坏性变更」——破坏性变更被静默吞掉（CK-02 只会报生成物陈旧，重生成即绿，
基线依旧陈旧）；② `generated_from_contract_version` 是 `contract diff` 输出
「comparing … from contract X」的唯一来源（`contractgen/diff.py:177`），写错时**审计记录说谎**
而无人察觉——第三方据此判断「这次破坏性变更是从哪个版本开始」会拿到错答案。

判据：

1. `version.yaml.contract_version` 必须等于基线 `contract_version`；
2. `version.yaml.contract_version` 必须等于基线 `generated_from_contract_version`
   （基线的「生成来源版本」声明必须诚实）；
3. `version.yaml.event_contract_version` 必须等于基线 `event_contract_version`；
4. 扫描面非平凡 + 活体（两份文件可读、`contract_version` 为 `x.y.z` 形态、
   基线五个集合非空且与实测规模一致）＋ 纯函数负向自证（三处不匹配各自判红 /
   全一致放行 / 缺键判红而不崩）。

口径取舍（宁窄不宽，同 D-A-272 … 293）：

- **只判这三对版本号**；不重做 `test_release_metadata` 已有的四处一致性，也不重做 CK-12 的
  集合差分（重复判定会造双源，且 CK-12 的差分语义远比版本号比对复杂）；
- 不判 `comment` 文本——它是给人读的说明，属自由文本（同 D-A-279 / 280 / 281 / 283 的否决理由）；
- 不判集合规模（`routes` / `error_codes` / `event_types` / `prefixes` / `schema_defs` 的条目数）——
  CK-01 的 summary 与 CK-12 的差分已覆盖「集合内容是否与当前契约一致」，
  再判一次数量等于给同一事实造第二个真相源。
"""

from __future__ import annotations

import json
import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
VERSION_FILE = REPO_ROOT / "contracts" / "version.yaml"
BASELINE_FILE = REPO_ROOT / "contracts" / "compat.baseline.json"

SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+$")
MIN_ROUTES = 130
MIN_ERROR_CODES = 40
MIN_EVENT_TYPES = 60
MIN_PREFIXES = 5
MIN_SCHEMA_DEFS = 100


def load_version(path: Path = VERSION_FILE) -> dict:
    return yaml.safe_load(path.read_text(encoding="utf-8")) or {}


def load_baseline(path: Path = BASELINE_FILE) -> dict:
    return json.loads(path.read_text(encoding="utf-8")) or {}


def version_problems(version: dict, baseline: dict) -> list[str]:
    """三对版本号必须一致；纯函数便于自证。"""
    problems: list[str] = []

    declared = version.get("contract_version")
    baseline_version = baseline.get("contract_version")
    generated_from = baseline.get("generated_from_contract_version")
    declared_event = version.get("event_contract_version")
    baseline_event = baseline.get("event_contract_version")

    if declared is None:
        problems.append("contracts/version.yaml 缺 contract_version；它是契约版本的唯一来源")
    elif baseline_version is None:
        problems.append("contracts/compat.baseline.json 缺 contract_version，无法核对版本一致性")
    elif str(declared).strip() != str(baseline_version).strip():
        problems.append(
            f"version.yaml 的 contract_version=`{declared}` 与兼容基线的 "
            f"contract_version=`{baseline_version}` 不一致；升版本必须用 "
            f"`openchatctl contract baseline` 重生成基线，否则 contract diff 会拿旧基线比对、"
            f"把破坏性变更误判为「相对旧版无变更」"
        )

    if declared is not None and generated_from is not None:
        if str(declared).strip() != str(generated_from).strip():
            problems.append(
                f"version.yaml 的 contract_version=`{declared}` 与基线的 "
                f"generated_from_contract_version=`{generated_from}` 不一致；"
                f"后者是 contract diff 输出「comparing from contract X」的唯一来源，"
                f"写错会让审计记录说谎"
            )
    elif generated_from is None:
        problems.append(
            "contracts/compat.baseline.json 缺 generated_from_contract_version，"
            "无法声明基线的生成来源版本"
        )

    if declared_event is None:
        problems.append("contracts/version.yaml 缺 event_contract_version")
    elif baseline_event is None:
        problems.append("contracts/compat.baseline.json 缺 event_contract_version")
    elif declared_event != baseline_event:
        problems.append(
            f"version.yaml 的 event_contract_version=`{declared_event}` 与兼容基线的 "
            f"`{baseline_event}` 不一致；事件信封语义变更必须同步重生成基线"
        )

    return problems


class ContractVersionConsistencyGuardTest(unittest.TestCase):
    def test_version_yaml_matches_compat_baseline(self):
        problems = version_problems(load_version(), load_baseline())
        self.assertEqual(
            problems, [],
            "version.yaml 是契约版本的唯一来源，已发布兼容基线必须与它同步；"
            "不同步时 contract diff 会拿旧基线比对，破坏性变更被静默吞掉",
        )

    def test_scan_surface_is_nontrivial_and_live(self):
        version = load_version()
        baseline = load_baseline()

        declared = str(version.get("contract_version", "")).strip()
        self.assertRegex(declared, SEMVER_RE,
                         f"version.yaml 的 contract_version 不是 x.y.z 形态：`{declared}`")
        self.assertIsInstance(version.get("event_contract_version"), int,
                              "version.yaml 的 event_contract_version 必须是整数")
        self.assertIsInstance(baseline.get("event_contract_version"), int,
                              "基线的 event_contract_version 必须是整数")

        # 活体：基线五个集合必须存在且有规模（空集合时判据形同虚设）
        sizes = {
            "routes": MIN_ROUTES,
            "error_codes": MIN_ERROR_CODES,
            "event_types": MIN_EVENT_TYPES,
            "prefixes": MIN_PREFIXES,
            "schema_defs": MIN_SCHEMA_DEFS,
        }
        for key, minimum in sizes.items():
            collection = baseline.get(key)
            self.assertIsInstance(collection, dict if key != "prefixes" else (dict, list),
                                  f"基线缺 {key} 集合，疑似解析失效")
            self.assertGreaterEqual(len(collection), minimum,
                                    f"基线 {key} 只读到 {len(collection)} 条（阈值 {minimum}），"
                                    f"疑似解析失效或基线被裁剪")

    def test_pure_function_negative_selfcheck(self):
        def version(**overrides) -> dict:
            base = {"contract_version": "0.1.0", "event_contract_version": 1}
            base.update(overrides)
            return base

        def baseline(**overrides) -> dict:
            base = {
                "contract_version": "0.1.0",
                "generated_from_contract_version": "0.1.0",
                "event_contract_version": 1,
            }
            base.update(overrides)
            return base

        # 全一致 → 放行
        self.assertEqual(version_problems(version(), baseline()), [])

        # ① version.yaml 与基线 contract_version 不一致 → 判红
        #    （同时「生成来源版本」也对不上，故两条各自点名，不合并）
        problems = version_problems(version(contract_version="0.2.0"), baseline())
        self.assertEqual(len(problems), 2)
        self.assertIn("0.2.0", problems[0])
        self.assertIn("contract_version", problems[0])
        self.assertIn("generated_from_contract_version", problems[1])

        # ② generated_from_contract_version 不一致 → 判红（且只报这一条）
        problems = version_problems(version(), baseline(generated_from_contract_version="9.9.9"))
        self.assertEqual(len(problems), 1)
        self.assertIn("generated_from_contract_version", problems[0])
        self.assertIn("9.9.9", problems[0])

        # ③ event_contract_version 不一致 → 判红
        problems = version_problems(version(), baseline(event_contract_version=99))
        self.assertEqual(len(problems), 1)
        self.assertIn("event_contract_version", problems[0])

        # ④ 缺键 → 判红而不崩
        self.assertEqual(len(version_problems({}, baseline())), 2)  # 少 contract_version + event
        self.assertEqual(len(version_problems(version(), {})), 3)   # 基线侧三处全缺
        self.assertTrue(version_problems({}, {}))

        # ⑤ 三处同时错 → 三条各自点名（不合并成一条含糊信息）
        problems = version_problems(
            version(contract_version="0.2.0", event_contract_version=2),
            baseline(generated_from_contract_version="9.9.9", event_contract_version=9),
        )
        self.assertEqual(len(problems), 3)


if __name__ == "__main__":
    unittest.main()
