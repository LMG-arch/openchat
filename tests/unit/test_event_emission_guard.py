"""封闭守卫：contracts/events.yaml 登记的每个事件都必须在源码侧有引用点（D-A-214）。

动机：KI-008 暴露过「事件已登记、实现从未发射」这类静默缺口。终态审计用一次性脚本核对过
66 / 66 全部有引用点，但脚本不留痕，未来若有人新增事件登记却忘了接线，不会有人发现。
本守卫把那次核对固化为可重跑断言，判据只加不减。

口径（唯一正确口径，勿改）：生产代码按生成枚举常量 `EventType.<UPPER_SNAKE>` 引用事件，
只有少数地方写字符串字面量 `"<group>.<action>"`。因此判据是「二者之一命中即算有引用点」；
**不能**只看字面量（会产出大量假阳性，见 D-A-214）。

排除面：`contracts/generated/`（生成物本身就含全部常量，不构成发射证据）、`docs/`
（文档提及不等于接线）、`tests/`（测试引用不等于生产发射）。

负向可验证：临时往 `contracts/events.yaml` 追加一条虚构事件 → 本守卫必须 FAILED。
"""

from __future__ import annotations

import subprocess
import sys
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

EVENTS_YAML = REPO_ROOT / "contracts" / "events.yaml"

# 不构成「有发射点」证据的路径前缀
EXCLUDED_PREFIXES = (
    "contracts/generated/",
    "contracts/events.yaml",
    "docs/",
    "tests/",
)


def _tracked_files() -> list[str]:
    out = subprocess.run(
        ["git", "ls-files"], cwd=REPO_ROOT, capture_output=True, text=True, check=True
    ).stdout.splitlines()
    return [
        f
        for f in out
        if f
        and not any(f.startswith(p) for p in EXCLUDED_PREFIXES)
        and Path(f).suffix in {".kt", ".py", ".kts", ".json", ".yaml", ".yml", ".sql"}
    ]


def _registered_event_ids(path: Path) -> list[str]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    ids: list[str] = []
    for group in data["groups"].values():
        for event in group["events"]:
            ids.append(event["id"])
    return ids


def _const_of(event_id: str) -> str:
    return event_id.upper().replace(".", "_")


def _unreferenced_event_ids(event_ids: list[str], corpus: str) -> list[str]:
    missing = []
    for event_id in event_ids:
        const_ref = "EventType." + _const_of(event_id)
        literal_ref = '"' + event_id + '"'
        if const_ref in corpus or literal_ref in corpus:
            continue
        missing.append(event_id)
    return missing


class EventEmissionGuardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.event_ids = _registered_event_ids(EVENTS_YAML)
        self.corpus = "\n".join(
            (REPO_ROOT / f).read_text(encoding="utf-8", errors="replace")
            for f in _tracked_files()
        )

    def test_registry_is_non_trivial(self):
        # 守卫自身的健全性：登记表非空且 id 唯一，否则下面的断言会恒真。
        self.assertGreaterEqual(len(self.event_ids), 60, "事件登记表异常偏小")
        self.assertEqual(len(self.event_ids), len(set(self.event_ids)), "事件 id 重复")

    def test_every_registered_event_has_an_emission_reference(self):
        missing = _unreferenced_event_ids(self.event_ids, self.corpus)
        self.assertEqual(
            missing,
            [],
            "以下已登记事件在源码侧没有任何引用点（登记面 > 实现面）：" + ", ".join(missing),
        )

    def test_guard_detects_a_fabricated_event(self):
        # 负向自证：虚构事件必须被同一判据判为缺失，证明上面的绿不是恒真。
        fabricated = _unreferenced_event_ids(
            ["contracts.fabricated_event_for_guard_selfcheck"], self.corpus
        )
        self.assertEqual(fabricated, ["contracts.fabricated_event_for_guard_selfcheck"])


if __name__ == "__main__":
    unittest.main()
