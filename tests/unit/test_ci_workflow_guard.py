"""CI workflow guard for `.github/workflows/ci.yml` (D-A-545 / BLOCKER-1).

Validates that the repository ships a parseable GitHub Actions workflow that
enforces all mandatory local gates on the server side without weakening any
check or leaking Android SDK env vars into the JVM pipeline.
"""

from __future__ import annotations

import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
CI_WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"


def load_workflow(path: Path = CI_WORKFLOW) -> dict:
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def all_run_commands(doc: dict) -> list[str]:
    commands: list[str] = []
    for job in (doc.get("jobs") or {}).values():
        for step in job.get("steps") or []:
            run = step.get("run")
            if isinstance(run, str):
                commands.append(run)
    return commands


class CiWorkflowGuardTest(unittest.TestCase):
    def test_workflow_file_exists_and_is_valid_yaml(self):
        self.assertTrue(CI_WORKFLOW.is_file(), "缺少 .github/workflows/ci.yml")
        doc = load_workflow()
        self.assertIsInstance(doc, dict)
        # PyYAML 1.1 parses top-level `on:` as boolean True unless quoted.
        triggers = doc.get("on") if "on" in doc else doc.get(True)
        self.assertIsInstance(triggers, dict)
        self.assertIn("push", triggers)
        self.assertIn("pull_request", triggers)

    def test_workflow_enforces_required_gates(self):
        doc = load_workflow()
        joined = "\n".join(all_run_commands(doc))
        for required_cmd in (
            "openchatctl contract validate",
            "openchatctl contract check",
            "openchatctl privacy scan",
            "openchatctl dev check",
            "npm run build",
        ):
            self.assertIn(
                required_cmd,
                joined,
                f"CI 缺少必需门禁命令：{required_cmd}",
            )

    def test_workflow_uses_full_git_history_and_hooks_for_ck14(self):
        doc = load_workflow()
        dev_check_job = (doc.get("jobs") or {}).get("dev-check")
        self.assertIsInstance(dev_check_job, dict, "缺少 dev-check 作业")
        checkout_steps = [
            step
            for step in dev_check_job.get("steps") or []
            if str(step.get("uses", "")).startswith("actions/checkout@")
        ]
        self.assertTrue(checkout_steps, "dev-check 缺少 actions/checkout 步骤")
        fetch_depth = (checkout_steps[0].get("with") or {}).get("fetch-depth")
        self.assertEqual(
            fetch_depth,
            0,
            "dev-check 必须设置 fetch-depth: 0，否则 CK-14 会因浅克隆失败",
        )
        joined = "\n".join(all_run_commands({"jobs": {"dev-check": dev_check_job}}))
        self.assertIn("core.hooksPath .githooks", joined)

    def test_workflow_does_not_weaken_gates_or_pollute_android_env(self):
        doc = load_workflow()
        for job_name, job in (doc.get("jobs") or {}).items():
            self.assertNotEqual(
                job.get("continue-on-error"),
                True,
                f"作业 {job_name} 不得设置 continue-on-error: true",
            )
            env = job.get("env") or {}
            for forbidden in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
                self.assertNotIn(forbidden, env, f"作业 {job_name} 不得全局注入 {forbidden}")
            for step in job.get("steps") or []:
                self.assertNotEqual(
                    step.get("continue-on-error"),
                    True,
                    f"作业 {job_name} 存在放宽门禁的 continue-on-error: true",
                )


if __name__ == "__main__":
    unittest.main()
