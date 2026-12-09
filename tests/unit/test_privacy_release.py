"""Unit tests for the CK-13 privacy scanner and CK-14 release check (T-P0-05)."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "tools" / "openchatctl"))

from openchatctl import privacy, release_check  # noqa: E402

RULES = privacy.load_rules(REPO_ROOT)


class PrivacyScanRuleTest(unittest.TestCase):
    def test_planted_private_key_is_detected(self):
        hits = privacy.scan_text("line1\n-----BEGIN RSA PRIVATE KEY-----\n", RULES)
        self.assertEqual(1, len(hits))
        rule, line_no, _ = hits[0]
        self.assertEqual("PEM 私钥块", rule)
        self.assertEqual(2, line_no)

    def test_planted_phone_number_is_detected(self):
        hits = privacy.scan_text("contact 13812345678 end", RULES)
        self.assertEqual(1, len(hits))
        self.assertEqual("手机号", hits[0][0])

    def test_user_profile_path_is_detected(self):
        hits = privacy.scan_text(r"logged in C:\Users\Admin\.zcode", RULES)
        self.assertEqual(1, len(hits))
        self.assertEqual("用户目录绝对路径", hits[0][0])

    def test_clean_text_passes(self):
        self.assertEqual([], privacy.scan_text("openchat persistence module, no hits", RULES))
        self.assertEqual([], privacy.scan_text("路径示例 <OCH_DATA_DIR>/db/openchat.sqlite3", RULES))

    def test_key_shaped_assignment_is_detected(self):
        hits = privacy.scan_text('api_key = "AbCdEf1234567890abcdef1234567890"', RULES)
        self.assertEqual(1, len(hits))
        self.assertEqual("密钥形赋值", hits[0][0])

    def test_placeholder_redaction_passes(self):
        # R66: placeholders / synthetic fakes are the allowed redaction forms.
        self.assertEqual([], privacy.scan_text('api_key = "<REDACTED>"', RULES))
        self.assertEqual([], privacy.scan_text("token: ${OCH_CREDENTIAL}", RULES))


class PrivacyExemptionTest(unittest.TestCase):
    def test_exemption_entry_with_missing_fields_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "docs").mkdir()
            (root / "docs" / "privacy-exemptions.json").write_text(
                json.dumps([{"file": "a.py", "rule": "手机号"}]), encoding="utf-8")
            with self.assertRaises(ValueError):
                privacy.load_exemptions(root)

    def test_missing_exemptions_file_means_zero_exemptions(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual([], privacy.load_exemptions(Path(tmp)))


class ReleaseCheckRuleTest(unittest.TestCase):
    def test_branch_names_follow_simplified_git_flow(self):
        for good in ("main", "develop", "feature/T-P0-05-ck-framework",
                     "release/v1.0.0", "hotfix/v1.0.1-rollback"):
            self.assertIsNone(release_check.check_branch_name(good), good)
        for bad in ("master", "dev", "feature/T-P0-05", "feature/whatever",
                    "release/v1", "hotfix/v1.0.0", "feature/T-P9-00-x"):
            self.assertIsNotNone(release_check.check_branch_name(bad), bad)

    def test_commit_message_requires_task_id(self):
        self.assertIsNone(release_check.check_commit_message("T-P0-05: add gate framework"))
        self.assertIsNone(release_check.check_commit_message("init: repository skeleton"))
        for bad in ("fix bug", "update", "T-P0-5: bad id", "T-P0-05 no colon"):
            self.assertIsNotNone(release_check.check_commit_message(bad), bad)

    def test_tags_must_be_semver(self):
        for good in ("v1.0.0", "v0.1.0-rc.1", "v0.1.0-rc.12"):
            self.assertIsNone(release_check.check_tag(good), good)
        for bad in ("1.0.0", "v1.0", "v1.0.0-beta", "v1.0.0-rc", "v1.0.0-rc.0", "release-1"):
            self.assertIsNotNone(release_check.check_tag(bad), bad)


if __name__ == "__main__":
    unittest.main()
