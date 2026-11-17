"""contracts/ 契约源里点名的事件类型必须已在 events.yaml 登记（D-A-252）。

已有判据覆盖的事件面：
- `test_event_emission_guard.py`（D-A-214）守「登记的事件必须在**实现**里有引用点」；
- CK-04 守「代码里出现的事件必须已登记」；
- `test_docs_cfg_ki_reference_guard.py`（D-A-246）明确论证过**文档侧**事件名**不造判据**——
  文档行上的点分名混杂了备份包内审计记录名、响应字段、asyncapi 的 YAML 键与文件名，
  区分它们需要语义判断，机械正则必造假阳性。

但 **`contracts/` 契约源侧**形态规整得多：事件名一律以**反引号包裹的纯点分小写名**
出现在 schema / openapi 的 `description` 里（`` `message.created` ``）。这一面此前无判据：
把 `message.created` 写成 `message.create` 时，生成器照抄进 OpenAPI 与 Kotlin 注释，
**第三方订阅一个永不触发的事件名**，而 CK-04 只看代码侧、CK-03 只看路由，全绿。

判据口径（宁窄不宽，同 D-A-246 / D-A-251）：
- 只扫 `contracts/` **源**（`*.yaml` / `*.json` / `*.md`，排除 `contracts/generated/`）；
- 只认**反引号包裹**的点分名（文档与契约正文里的裸点分串不参与——那是散文，不是登记引用）；
- 排除**文件名形态**（以 `.yaml` / `.json` / `.md` / `.sql` 结尾）——`contracts/CHANGELOG.md`
  里 `` `openapi.agent.v1.yaml` `` 这类是文件名，实测占全部未命中项的 100%（8 处 4 个不同名）；
- 名字必须命中 `events.yaml` 的 66 项登记 id。
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]
CONTRACTS = REPO_ROOT / "contracts"
GENERATED = CONTRACTS / "generated"
EVENTS = CONTRACTS / "events.yaml"

# 反引号包裹的点分小写名（事件名形态）
DOTTED = re.compile(r"`([a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)+)`")
# 文件名形态：以文档 / 数据文件扩展名结尾（不是事件名）
FILE_SUFFIXES = (".yaml", ".yml", ".json", ".md", ".sql")

REQUIRED_EVENTS = {
    "account.registered",
    "message.created",
    "relation.request_accepted",
    "account.deletion_completed",
}


def registered_events() -> set[str]:
    data = yaml.safe_load(EVENTS.read_text(encoding="utf-8"))
    found: set[str] = set()
    for body in data["groups"].values():
        for event in body.get("events", []):
            found.add(str(event["id"]))
    return found


def contract_sources() -> list[Path]:
    files: list[Path] = []
    for pattern in ("*.yaml", "*.json", "*.md"):
        files.extend(CONTRACTS.rglob(pattern))
    return sorted(p for p in files if GENERATED not in p.parents and p.is_file())


def is_event_reference(name: str) -> bool:
    return not name.endswith(FILE_SUFFIXES)


def scan_references() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for path in contract_sources():
        rel = path.relative_to(REPO_ROOT).as_posix()
        for line in path.read_text(encoding="utf-8").splitlines():
            for match in DOTTED.finditer(line):
                name = match.group(1)
                if is_event_reference(name):
                    found.setdefault(name, set()).add(rel)
    return found


class ContractEventReferenceGuardTest(unittest.TestCase):
    def test_every_referenced_event_is_registered(self):
        registered = registered_events()
        unregistered = {
            name: where for name, where in scan_references().items() if name not in registered
        }
        rendered = "; ".join(
            f"{name} @ {', '.join(sorted(where)[:2])}" for name, where in sorted(unregistered.items())
        )
        self.assertEqual(unregistered, {}, f"契约源点名了未登记事件：{rendered}")

    def test_scan_is_not_trivial(self):
        references = scan_references()
        self.assertGreaterEqual(
            len(references), 6, "事件引用扫描面过小，判据可能恒真：" + str(sorted(references))
        )
        missing = REQUIRED_EVENTS - set(references)
        self.assertEqual(missing, set(), "扫描未覆盖活体事件引用：" + str(sorted(missing)))
        self.assertGreaterEqual(len(registered_events()), 60, "事件登记表规模异常")
        self.assertTrue(GENERATED.is_dir(), "generated/ 目录不存在，排除理由需复核")

    def test_filename_shape_is_not_an_event_reference(self):
        # 实测中 CHANGELOG 里的文件名字面量是全部未命中项，必须排除（否则判据恒假）
        for name in ("openchat.agent.v1.yaml", "openapi.app.v1.yaml", "routes.allowlist.yaml"):
            self.assertFalse(is_event_reference(name), f"{name} 是文件名，不应参与事件判定")
        self.assertTrue(is_event_reference("message.created"))

    def test_fabricated_event_is_reported(self):
        registered = registered_events()
        self.assertNotIn("message.fabricated_probe", registered)
        self.assertEqual(
            DOTTED.search("订阅 `message.fabricated_probe` 后").group(1),
            "message.fabricated_probe",
        )
        # 裸点分串（无反引号）不参与——散文里的点分名归语义判断，机械判定会造假阳性
        self.assertIsNone(DOTTED.search("订阅 message.fabricated_probe 后"))


if __name__ == "__main__":
    unittest.main()
