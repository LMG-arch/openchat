"""T-P8-05 release metadata guards.

These tests pin the release-facing repository surface: license/NOTICE
completeness, contributor and security policies, version consistency across
the four declared locations, changelog shape, absence of key material, and the
behaviour of ``tools/release/checksums.py``.
"""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
CHECKSUMS = ROOT / "tools" / "release" / "checksums.py"
VERSION = "0.1.0"


def read(relative: str) -> str:
    return (ROOT / relative).read_text(encoding="utf-8")


def tracked_files() -> list[str]:
    result = subprocess.run(
        ["git", "ls-files", "-z"],
        cwd=ROOT,
        capture_output=True,
        check=True,
    )
    return [item for item in result.stdout.decode("utf-8").split("\0") if item]


class LicenseMetadataTest(unittest.TestCase):
    def test_license_is_complete_apache_2_0(self):
        text = read("LICENSE")
        self.assertIn("Apache License", text)
        self.assertIn("Version 2.0, January 2004", text)
        self.assertIn("http://www.apache.org/licenses/", text)
        self.assertIn("TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION", text)
        self.assertIn("END OF TERMS AND CONDITIONS", text)
        self.assertGreaterEqual(len(text.splitlines()), 180)

    def test_notice_states_copyright_and_license(self):
        text = read("NOTICE")
        self.assertIn("openchat", text)
        self.assertIn("Copyright 2026 openchat contributors", text)
        self.assertIn("Apache License, Version 2.0", text)
        self.assertIn("Third-party components", text)

    def test_license_and_notice_are_tracked(self):
        files = set(tracked_files())
        self.assertIn("LICENSE", files)
        self.assertIn("NOTICE", files)

    def test_notice_and_adapted_styles_attribute_hula(self):
        notice = read("NOTICE")
        self.assertIn("HuLaSpark/HuLa", notice)
        self.assertIn("Copyright 2024 HuLaSpark", notice)
        self.assertIn("web/console/public/app/app.css", notice)
        self.assertNotIn("are not vendored into this repository", notice)

        css_head = "\n".join(read("web/console/public/app/app.css").splitlines()[:30])
        self.assertIn("HuLaSpark/HuLa", css_head)
        self.assertIn("Copyright 2024 HuLaSpark", css_head)
        self.assertIn("Apache-2.0", css_head)


class PolicyDocumentTest(unittest.TestCase):
    def test_contributing_covers_required_workflow(self):
        text = read("CONTRIBUTING.md")
        for anchor in (
            "feature/T-P<阶段>-<编号>",
            "openchatctl dev check",
            "contracts/generated/",
            "禁止提交任何真实密钥",
            "SECURITY.md",
            "docs/release.md",
        ):
            self.assertIn(anchor, text)
        self.assertIn("T-P<阶段>-<编号>: ", text)

    def test_security_policy_has_channel_and_boundaries(self):
        text = read("SECURITY.md")
        for anchor in (
            "0.1.x",
            "SECURITY_CONTACT",
            "不要通过公开 issue",
            "已知安全边界",
            "非端到端加密",
            "备份默认加密",
        ):
            self.assertIn(anchor, text)

    def test_release_doc_has_version_tool_and_signing(self):
        text = read("docs/release.md")
        for anchor in (
            "SERVER_VERSION",
            "info.version",
            "contract_version",
            "versionName",
            "tools/release/checksums.py",
            "OPENCHAT_KEYSTORE_PATH",
            "B-002",
        ):
            self.assertIn(anchor, text)

    def test_documents_contain_no_real_contact_details(self):
        email = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
        phone = re.compile(r"(?<!\d)(?:\+?86[- ]?)?1[3-9]\d{9}(?!\d)")
        for name in ("NOTICE", "CONTRIBUTING.md", "SECURITY.md", "docs/release.md"):
            text = read(name)
            self.assertIsNone(email.search(text), f"email-like value in {name}")
            self.assertIsNone(phone.search(text), f"phone-like value in {name}")


class VersionConsistencyTest(unittest.TestCase):
    def _server_version(self) -> str:
        match = re.search(r'SERVER_VERSION\s*=\s*"([^"]+)"', read("server/jvm/src/main/kotlin/openchat/server/ServerVersions.kt"))
        self.assertIsNotNone(match)
        return match.group(1)

    def _asyncapi_version(self) -> str:
        text = read("contracts/asyncapi/openchat.events.v1.yaml")
        match = re.search(r'^  version:\s*"([^"]+)"\s*$', text, re.MULTILINE)
        self.assertIsNotNone(match)
        return match.group(1)

    def _compat_version(self) -> str:
        return json.loads(read("contracts/compat.baseline.json"))["contract_version"]

    def _android_version(self) -> str:
        match = re.search(r'versionName\s*=\s*"([^"]+)"', read("app/android/build.gradle.kts"))
        self.assertIsNotNone(match)
        return match.group(1)

    def test_all_four_locations_match(self):
        versions = {
            "ServerVersions.kt": self._server_version(),
            "asyncapi": self._asyncapi_version(),
            "compat.baseline.json": self._compat_version(),
            "build.gradle.kts": self._android_version(),
        }
        self.assertEqual(versions, {name: VERSION for name in versions})

    def test_changelog_has_unreleased_section(self):
        text = read("CHANGELOG.md")
        self.assertIn("## [Unreleased]", text)
        self.assertIn("Keep a Changelog", text)

    def test_changelog_versions_follow_semver(self):
        headings = re.findall(r"^## \[([^\]]+)\]", read("CHANGELOG.md"), re.MULTILINE)
        self.assertIn("Unreleased", headings)
        for heading in headings:
            if heading == "Unreleased":
                continue
            self.assertRegex(heading, r"^\d+\.\d+\.\d+( - \d{4}-\d{2}-\d{2})?$")


class SecretHygieneTest(unittest.TestCase):
    KEY_SUFFIXES = (".jks", ".keystore", ".p12", ".pem", ".key", ".pfx")

    def test_no_tracked_key_material(self):
        files = tracked_files()
        offending = [name for name in files if name.lower().endswith(self.KEY_SUFFIXES)]
        self.assertEqual(offending, [])

    def test_no_pem_private_key_blocks_in_tracked_files(self):
        pattern = "BEGIN " + "(RSA |EC |OPENSSH |DSA )?PRIVATE KEY"
        result = subprocess.run(
            ["git", "grep", "-I", "-l", "-E", pattern, "--", "."],
            cwd=ROOT,
            capture_output=True,
        )
        self.assertIn(result.returncode, (0, 1))
        # A bare header inside a negative-test fixture is not key material; a
        # real PEM block always carries a base64 body line after the header.
        body = re.compile(
            r"-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----\s*\n"
            r"(?:[A-Za-z0-9+/=]{16,}\s*\n)+"
        )
        offenders = []
        for name in result.stdout.decode("utf-8").split():
            if body.search((ROOT / name).read_text(encoding="utf-8", errors="replace")):
                offenders.append(name)
        self.assertEqual(offenders, [])

    def test_gitignore_covers_key_patterns(self):
        text = read(".gitignore")
        for pattern in ("*.jks", "*.keystore", "*.p12", "*.pem", "secrets/", "*.env"):
            self.assertIn(pattern, text)


class ChecksumsToolTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="openchat-checksums-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        (self.tmp / "b.txt").write_text("bravo\n", encoding="utf-8")
        (self.tmp / "a.txt").write_text("alpha\n", encoding="utf-8")

    def run_tool(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            [sys.executable, str(CHECKSUMS), *args],
            cwd=self.tmp,
            capture_output=True,
            text=True,
            check=False,
        )

    def expected_digest(self, name: str) -> str:
        return hashlib.sha256((self.tmp / name).read_bytes()).hexdigest()

    def test_generates_sorted_sha256sum_format(self):
        result = self.run_tool("b.txt", "a.txt", "--output", "SHA256SUMS")
        self.assertEqual(result.returncode, 0, result.stderr)
        lines = (self.tmp / "SHA256SUMS").read_text(encoding="utf-8").splitlines()
        self.assertEqual(
            lines,
            [
                f"{self.expected_digest('a.txt')}  a.txt",
                f"{self.expected_digest('b.txt')}  b.txt",
            ],
        )

    def test_verify_accepts_intact_artifact(self):
        self.run_tool("a.txt", "b.txt", "--output", "SHA256SUMS")
        result = self.run_tool("--verify", "SHA256SUMS")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("OK", result.stdout)

    def test_verify_rejects_tampered_artifact(self):
        self.run_tool("a.txt", "b.txt", "--output", "SHA256SUMS")
        (self.tmp / "a.txt").write_text("tampered\n", encoding="utf-8")
        result = self.run_tool("--verify", "SHA256SUMS")
        self.assertEqual(result.returncode, 1)
        self.assertIn("checksum mismatch: a.txt", result.stderr)

    def test_verify_rejects_missing_artifact(self):
        self.run_tool("a.txt", "b.txt", "--output", "SHA256SUMS")
        (self.tmp / "b.txt").unlink()
        result = self.run_tool("--verify", "SHA256SUMS")
        self.assertEqual(result.returncode, 1)
        self.assertIn("missing file: b.txt", result.stderr)

    def test_missing_input_is_usage_error(self):
        result = self.run_tool("does-not-exist.jar")
        self.assertEqual(result.returncode, 2)
        self.assertIn("not a regular file", result.stderr)

    def test_no_input_is_usage_error(self):
        result = self.run_tool()
        self.assertEqual(result.returncode, 2)
        self.assertIn("no input files", result.stderr)


class ReadmeStatusTest(unittest.TestCase):
    def test_readme_points_to_release_docs_and_current_phase(self):
        text = read("README.md")
        self.assertIn("docs/release.md", text)
        self.assertIn("SECURITY.md", text)
        self.assertIn("CONTRIBUTING.md", text)
        self.assertIn("P8", text)
        self.assertNotIn("当前处于实施阶段 P0", text)


class PackagingHygieneTest(unittest.TestCase):
    def test_sync_web_console_uses_sync_task_to_purge_stale_assets(self):
        gradle_text = read("server/jvm/build.gradle.kts")
        self.assertIn('tasks.register<Sync>("syncWebConsole")', gradle_text)
        self.assertNotIn('tasks.register<Copy>("syncWebConsole")', gradle_text)


if __name__ == "__main__":
    unittest.main()
