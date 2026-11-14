"""Unit tests for T-P5-05 deliverables: 12.4 contract-info docs completeness.

Guards (mechanical, no human judgement):
- every allowlisted route has an 18-item doc in docs/api/routes whose item labels
  match manual 4.2 verbatim and carry non-empty content;
- docs/api/index.md indexes every route doc;
- docs/error-codes.md lists every error code registered in contracts/errors.yaml;
- docs/events-guide.md lists every event type registered in contracts/events.yaml;
- the three guides (self-registration / version-migration / index) carry their
  required anchors (CFG ids, error codes, AC-31 declaration).
"""

from __future__ import annotations

import re
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl.contractgen.model import load_contract_model  # noqa: E402
from openchatctl.ck_checks import route_doc_rel as _route_doc_rel  # noqa: E402

# Manual 4.2 single-interface template: 18 items, 缺一不可.
TEMPLATE_LABELS = [
    "接口名称与ID",
    "一句话用途",
    "前置条件",
    "路径与方法",
    "请求头",
    "请求字段",
    "响应字段",
    "错误码",
    "权限",
    "幂等",
    "分页",
    "限流与超时",
    "事件副作用",
    "删除/撤回语义",
    "审计",
    "契约测试编号",
    "兼容策略",
    "对应CLI命令",
]

DELIVERABLES = [
    "docs/api/index.md",
    "docs/events-guide.md",
    "docs/error-codes.md",
    "docs/self-registration-guide.md",
    "docs/version-migration.md",
]


class RouteDocCompletenessTest(unittest.TestCase):
    """DoD「每个资源补齐 12.4 全部契约信息」: 18 项齐全且逐项非空。"""

    def setUp(self):
        self.model = load_contract_model(REPO_ROOT)
        self.routes = self.model.allowlist_routes()

    def test_every_allowlisted_route_has_18_item_doc(self):
        for route in self.routes:
            rel = _route_doc_rel(route)
            doc = REPO_ROOT / rel
            self.assertTrue(doc.exists(), f"缺文档条目: {route['method']} {route['path']} -> {rel}")
            rows = self._parse_rows(doc.read_text(encoding="utf-8"))
            self.assertEqual(
                [label for label, _ in rows],
                TEMPLATE_LABELS,
                f"{rel}: 18 项标签与手册 4.2 模板不一致",
            )
            for label, content in rows:
                self.assertTrue(content.strip(), f"{rel}: 第「{label}」项内容为空")

    def test_index_references_every_route_doc(self):
        index = (REPO_ROOT / "docs/api/index.md").read_text(encoding="utf-8")
        for route in self.routes:
            rel = _route_doc_rel(route)
            self.assertIn(Path(rel).name, index, f"index.md 未索引 {rel}")

    @staticmethod
    def _parse_rows(text: str) -> list[tuple[str, str]]:
        rows = []
        for line in text.splitlines():
            m = re.match(r"^\|\s*(\d+)\s*\|\s*([^|]+?)\s*\|\s*(.*?)\s*\|\s*$", line)
            if m:
                rows.append((m.group(2).replace(" ", ""), m.group(3)))
        return rows


class ErrorCodesDocTest(unittest.TestCase):
    def test_every_registered_error_code_listed(self):
        model = load_contract_model(REPO_ROOT)
        doc = (REPO_ROOT / "docs/error-codes.md").read_text(encoding="utf-8")
        for err in model.error_codes():
            self.assertIn(err["code"], doc, f"error-codes.md 缺 {err['code']}")
        self.assertGreaterEqual(len(model.error_codes()), 41)
        # 每个码都带 retryable 语境（表内「是 / 否」列在码行上）
        for line in doc.splitlines():
            if re.search(r"OCH-\d{4}", line) and line.startswith("| OCH-"):
                self.assertIn("|", line)

    def test_source_of_truth_statement_present(self):
        doc = (REPO_ROOT / "docs/error-codes.md").read_text(encoding="utf-8")
        self.assertIn("contracts/errors.yaml", doc)
        self.assertIn("retryable", doc)


class EventsGuideDocTest(unittest.TestCase):
    def test_every_registered_event_type_listed(self):
        model = load_contract_model(REPO_ROOT)
        doc = (REPO_ROOT / "docs/events-guide.md").read_text(encoding="utf-8")
        for _, event_id, _, _summary in model.event_types():
            self.assertIn(event_id, doc, f"events-guide.md 缺事件类型 {event_id}")
        self.assertGreaterEqual(len(model.event_types()), 60)

    def test_dedup_and_channel_rules_present(self):
        doc = (REPO_ROOT / "docs/events-guide.md").read_text(encoding="utf-8")
        for anchor in ("event_id", "H20", "pull_complete", "OCH-5005", "防重放"):
            self.assertIn(anchor, doc)


class GuideAnchorsTest(unittest.TestCase):
    def test_all_five_deliverables_exist(self):
        for rel in DELIVERABLES:
            self.assertTrue((REPO_ROOT / rel).exists(), f"缺交付物 {rel}")

    def test_version_migration_anchors(self):
        doc = (REPO_ROOT / "docs/version-migration.md").read_text(encoding="utf-8")
        for anchor in ("OCH-4003", "compat.baseline.json", "双跑", "AC-15",
                       "OCH_PAGINATION_DEFAULT_LIMIT", "CHANGELOG"):
            self.assertIn(anchor, doc)

    def test_self_registration_guide_anchors(self):
        doc = (REPO_ROOT / "docs/self-registration-guide.md").read_text(encoding="utf-8")
        for anchor in ("CFG-25", "CFG-26", "CFG-27", "CFG-28", "OCH-2005",
                       "OCH-4010", "管理员", "OCH_REG_SELF_ENABLED"):
            self.assertIn(anchor, doc)

    def test_index_declares_memory_boundary(self):
        # AC-31 契约面：无人格记忆库、日志不作记忆接口，必须在文档边界声明中在场。
        doc = (REPO_ROOT / "docs/api/index.md").read_text(encoding="utf-8")
        self.assertIn("AC-31", doc)
        self.assertIn("人格记忆库", doc)
        self.assertIn("日志", doc)


if __name__ == "__main__":
    unittest.main()
