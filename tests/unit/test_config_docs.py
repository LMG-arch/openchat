"""Unit tests for T-P0-07 deliverables: privacy dictionary, publish-check, docs check."""

from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import configcmd, docscmd, privacy  # noqa: E402


class PrivacyDictionaryTest(unittest.TestCase):
    def test_dictionary_loads_with_all_sections(self):
        data = privacy.load_dictionary(REPO_ROOT)
        self.assertGreaterEqual(len(data["classification"]), 7)
        self.assertTrue(data["redaction"]["allowed_forms"])
        self.assertTrue(data["redaction"]["forbidden_forms"])
        self.assertTrue(data["redaction"]["secrets_never_in_repo"])

    def test_rules_load_from_yaml_and_cover_value_shapes(self):
        rules = privacy.load_rules(REPO_ROOT)
        labels = [label for label, _ in rules]
        self.assertIn("PEM 私钥块", labels)
        self.assertIn("密钥形赋值", labels)
        self.assertGreaterEqual(len(rules), 5)

    def test_missing_dictionary_is_a_hard_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(FileNotFoundError):
                privacy.load_rules(Path(tmp))

    def test_rule_labels_match_exemption_register_keys(self):
        # 豁免登记（docs/privacy-exemptions.json）引用的 rule 名必须在规则表内。
        labels = {label for label, _ in privacy.load_rules(REPO_ROOT)}
        for entry in privacy.load_exemptions(REPO_ROOT):
            self.assertIn(entry["rule"], labels, entry)


class PublishCheckTest(unittest.TestCase):
    def test_clean_repo_mechanical_gates_pass_and_lists_categories(self):
        import contextlib
        import io

        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = privacy.run_publish_check([], REPO_ROOT)
        self.assertEqual(0, code)
        text = out.getvalue()
        self.assertIn("凭证与密钥", text)
        self.assertIn("awaiting human confirmation", text)

    def test_expired_exemption_fails_the_gate(self):
        import json

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "docs").mkdir()
            (root / "docs" / "privacy-exemptions.json").write_text(json.dumps([
                {"file": "a.md", "rule": "手机号", "line": 1, "reason": "合成样例",
                 "expires": "2020-01-01", "reviewer": "agent"}]), encoding="utf-8")
            expired = privacy.expired_exemptions(root)
            self.assertEqual(1, len(expired))
            self.assertIn("已过期", expired[0])


class DocsCheckTest(unittest.TestCase):
    def test_repo_examples_pass_against_dictionary(self):
        self.assertEqual(0, docscmd.run_docs_check([], REPO_ROOT))

    def test_missing_example_file_is_reported(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "config").mkdir()
            # 全部 64 个字典变量缺失 → 必须逐个报告
            problems = docscmd.check_examples(root)
            self.assertGreaterEqual(len(problems), 64)

    def test_empty_value_and_cfg_comment_enforced(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfgdir = root / "config"
            cfgdir.mkdir()
            (cfgdir / "bad.example").write_text(
                "# CFG-64 统一数据根目录\n"
                "OCH_DATA_DIR=D:/real/value\n",
                encoding="utf-8")
            problems = docscmd.check_examples(root)
            joined = "\n".join(problems)
            self.assertIn("必须留空值", joined)
            self.assertIn("未出现在任何示例文件", joined)

    def test_deprecated_unprefixed_name_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfgdir = root / "config"
            cfgdir.mkdir()
            (cfgdir / "legacy.example").write_text(
                "# 旧名示例\nPAGINATION_DEFAULT_LIMIT=\n", encoding="utf-8")
            problems = docscmd.check_examples(root)
            self.assertTrue(any("已废弃" in p for p in problems))

    def test_config_and_dictionary_stay_in_sync(self):
        # 64 个变量在两个数据源（config_dict.json 与 contracts/privacy.yaml 无关，
        # 但 config check 与 docs check 必须用同一份）之间一致。
        names = configcmd.variable_names()
        self.assertEqual(64, len(names))
        self.assertIn("OCH_PAGINATION_DEFAULT_LIMIT", names)
        self.assertIn("OCH_IDEMPOTENCY_RESULT_TTL_SECONDS", names)


if __name__ == "__main__":
    unittest.main()
