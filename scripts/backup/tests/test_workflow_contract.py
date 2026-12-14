#!/usr/bin/env python3
import os
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
BACKUP = (ROOT / ".github/workflows/production-db-backup.yml").read_text(encoding="utf-8")
MONITOR = (ROOT / ".github/workflows/production-db-backup-monitor.yml").read_text(encoding="utf-8")
RUNBOOK = (ROOT / "docs/TRADEPILOT_PRODUCTION_DATABASE_BACKUP.md").read_text(encoding="utf-8")


class WorkflowContractTests(unittest.TestCase):
    @staticmethod
    def preliminary_eligible(ref, event, general, scheduled, confirmation=None):
        def github_equal(left, right):
            return str(left).casefold() == str(right).casefold()

        return (
            github_equal(ref, "refs/heads/master")
            and github_equal(general, "true")
            and github_equal(event, "workflow_dispatch")
            and confirmation is True
        )

    @staticmethod
    def extract_guard(workflow, name):
        lines = workflow.splitlines()
        marker = f"- name: {name}"
        step_index = next(index for index, line in enumerate(lines) if line.strip() == marker)
        run_index = next(
            index for index in range(step_index + 1, len(lines)) if lines[index].strip() == "run: |"
        )
        run_indent = len(lines[run_index]) - len(lines[run_index].lstrip())
        body = []
        for line in lines[run_index + 1 :]:
            indentation = len(line) - len(line.lstrip())
            if line.strip() and indentation <= run_indent:
                break
            body.append(line[run_indent + 2 :] if line.strip() else "")
        return "\n".join(body)

    def execute_guard(self, workflow, name, values):
        environment = os.environ.copy()
        environment.update(values)
        script = self.extract_guard(workflow, name)
        return subprocess.run(
            ["bash", "-c", f"{script}\nprintf 'PRIVILEGED_STEP_REACHED\\n'"],
            text=True,
            capture_output=True,
            env=environment,
            check=False,
        )

    def test_backup_activation_guard_stays_fail_closed(self):
        self.assertIn("github.ref == 'refs/heads/master'", BACKUP)
        self.assertIn("vars.TRADEPILOT_PRODUCTION_BACKUP_ENABLED == 'true'", BACKUP)
        self.assertIn("inputs.confirm_production_backup == true", BACKUP)
        self.assertIn("github.event_name == 'workflow_dispatch'", BACKUP)
        for workflow in (BACKUP, MONITOR):
            triggers = workflow.split("\non:\n", 1)[1].split("\npermissions:", 1)[0]
            self.assertEqual([line for line in triggers.splitlines() if line.startswith("  ") and
                              not line.startswith("   ")], ["  workflow_dispatch:"])
            self.assertNotIn("schedule:", workflow)
            self.assertNotIn("cron:", workflow)
            self.assertIn("github.event_name == 'workflow_dispatch'", workflow)
        self.assertNotIn("vars.TRADEPILOT_BACKUP_RETENTION_MODE", BACKUP)
        self.assertNotIn("TRADEPILOT_PRODUCTION_BACKUP_SCHEDULE_ENABLED", BACKUP)
        self.assertIn("environment: production-backup", BACKUP)
        self.assertIn('TRADEPILOT_BACKUP_RETENTION_DAYS: "30"', BACKUP)
        self.assertIn('TRADEPILOT_BACKUP_RETENTION_MODE: "disabled"', BACKUP)
        self.assertLess(
            BACKUP.index("- name: Enforce exact backup runtime authorization"),
            BACKUP.index("- uses: actions/checkout@"),
        )

    def test_github_preliminary_filter_is_case_insensitive(self):
        self.assertTrue(
            self.preliminary_eligible(
                "refs/heads/MASTER", "WORKFLOW_DISPATCH", "TRUE", "FALSE", True
            )
        )
        self.assertFalse(
            self.preliminary_eligible("refs/heads/master", "SCHEDULE", "true", "TRUE", True)
        )

    def test_actual_backup_runtime_guard_matrix(self):
        baseline = {
            "TRADEPILOT_AUTH_REF": "refs/heads/master",
            "TRADEPILOT_AUTH_EVENT_NAME": "workflow_dispatch",
            "TRADEPILOT_AUTH_GENERAL_ENABLED": "true",
            "TRADEPILOT_AUTH_SCHEDULE_ENABLED": "",
            "TRADEPILOT_AUTH_MANUAL_CONFIRMATION": "true",
        }
        cases = (
            ({}, True),
            ({"TRADEPILOT_AUTH_EVENT_NAME": "schedule", "TRADEPILOT_AUTH_SCHEDULE_ENABLED": "true", "TRADEPILOT_AUTH_MANUAL_CONFIRMATION": "true"}, False),
            ({"TRADEPILOT_AUTH_EVENT_NAME": "schedule", "TRADEPILOT_AUTH_SCHEDULE_ENABLED": "false", "TRADEPILOT_AUTH_MANUAL_CONFIRMATION": ""}, False),
            ({"TRADEPILOT_AUTH_GENERAL_ENABLED": "TRUE"}, False),
            ({"TRADEPILOT_AUTH_GENERAL_ENABLED": "True"}, False),
            ({"TRADEPILOT_AUTH_GENERAL_ENABLED": " true "}, False),
            ({"TRADEPILOT_AUTH_GENERAL_ENABLED": ""}, False),
            ({"TRADEPILOT_AUTH_REF": "refs/heads/MASTER"}, False),
            ({"TRADEPILOT_AUTH_EVENT_NAME": "WORKFLOW_DISPATCH"}, False),
            ({"TRADEPILOT_AUTH_EVENT_NAME": "push"}, False),
            ({"TRADEPILOT_AUTH_MANUAL_CONFIRMATION": "false"}, False),
            ({"TRADEPILOT_AUTH_MANUAL_CONFIRMATION": ""}, False),
            ({"TRADEPILOT_AUTH_EVENT_NAME": "schedule", "TRADEPILOT_AUTH_SCHEDULE_ENABLED": "TRUE", "TRADEPILOT_AUTH_MANUAL_CONFIRMATION": ""}, False),
        )
        for overrides, expected in cases:
            with self.subTest(overrides=overrides):
                values = baseline | overrides
                completed = self.execute_guard(
                    BACKUP, "Enforce exact backup runtime authorization", values
                )
                self.assertEqual(completed.returncode == 0, expected, completed.stderr)
                self.assertEqual("PRIVILEGED_STEP_REACHED" in completed.stdout, expected)

    def test_manual_rehearsal_cannot_enable_schedule_and_is_retention_disabled(self):
        self.assertTrue(
            self.preliminary_eligible(
                "refs/heads/master", "workflow_dispatch", "true", None, True
            )
        )
        self.assertFalse(
            self.preliminary_eligible("refs/heads/master", "schedule", "true", None)
        )
        self.assertIn('TRADEPILOT_BACKUP_RETENTION_MODE: "disabled"', BACKUP)
        self.assertIn("On success, failure, cancellation, owner interruption, or timeout", RUNBOOK)
        self.assertIn("manual dispatch only", RUNBOOK)

    def test_manual_monitor_keeps_freshness_and_access_guards(self):
        self.assertIn('TRADEPILOT_BACKUP_MAX_AGE_HOURS: "27"', MONITOR)
        self.assertIn("failure() || cancelled()", MONITOR)
        self.assertIn('TRADEPILOT_BACKUP_PARTIAL_UPLOAD_GRACE_MINUTES: "45"', MONITOR)
        self.assertIn("vars.TRADEPILOT_PRODUCTION_BACKUP_SCHEDULE_ENABLED == 'true'", MONITOR)
        self.assertIn("environment: production-backup-monitor", MONITOR)
        self.assertLess(
            MONITOR.index("- name: Enforce exact monitor runtime authorization"),
            MONITOR.index("- uses: actions/checkout@"),
        )

    def test_actual_monitor_runtime_guard(self):
        baseline = {
            "TRADEPILOT_AUTH_REF": "refs/heads/master",
            "TRADEPILOT_AUTH_EVENT_NAME": "workflow_dispatch",
            "TRADEPILOT_AUTH_GENERAL_ENABLED": "true",
            "TRADEPILOT_AUTH_SCHEDULE_ENABLED": "true",
        }
        cases = (
            ({}, True),
            ({"TRADEPILOT_AUTH_EVENT_NAME": "schedule"}, False),
            ({"TRADEPILOT_AUTH_GENERAL_ENABLED": "TRUE"}, False),
            ({"TRADEPILOT_AUTH_SCHEDULE_ENABLED": "True"}, False),
            ({"TRADEPILOT_AUTH_SCHEDULE_ENABLED": " true "}, False),
            ({"TRADEPILOT_AUTH_REF": "refs/heads/MASTER"}, False),
            ({"TRADEPILOT_AUTH_EVENT_NAME": "push"}, False),
        )
        for overrides, expected in cases:
            with self.subTest(overrides=overrides):
                completed = self.execute_guard(
                    MONITOR,
                    "Enforce exact monitor runtime authorization",
                    baseline | overrides,
                )
                self.assertEqual(completed.returncode == 0, expected, completed.stderr)
                self.assertEqual("PRIVILEGED_STEP_REACHED" in completed.stdout, expected)

    def test_monitor_uses_only_dedicated_read_credentials(self):
        self.assertIn("TRADEPILOT_BACKUP_MONITOR_S3_ACCESS_KEY_ID", MONITOR)
        self.assertIn("TRADEPILOT_BACKUP_MONITOR_S3_SECRET_ACCESS_KEY", MONITOR)
        self.assertNotIn("secrets.TRADEPILOT_BACKUP_S3_ACCESS_KEY_ID", MONITOR)
        self.assertNotIn("secrets.TRADEPILOT_BACKUP_S3_SECRET_ACCESS_KEY", MONITOR)
        for prohibited in (
            "TRADEPILOT_BACKUP_PGHOST",
            "TRADEPILOT_BACKUP_PGPASSWORD",
            "TRADEPILOT_BACKUP_AGE_IDENTITY",
        ):
            self.assertNotIn(prohibited, MONITOR)

    def test_monitor_and_backup_do_not_share_replaceable_pending_concurrency(self):
        self.assertIn("group: production-postgresql-backup\n", BACKUP)
        self.assertIn("group: production-postgresql-backup-monitor\n", MONITOR)
        self.assertIn("cancel-in-progress: false", BACKUP)
        self.assertIn("cancel-in-progress: false", MONITOR)

    def test_workflows_use_reviewed_immutable_checkout(self):
        pin = "actions/checkout@11d5960a326750d5838078e36cf38b85af677262"
        self.assertIn(pin, BACKUP)
        self.assertIn(pin, MONITOR)
        self.assertNotIn("actions/checkout@v4", BACKUP + MONITOR)


if __name__ == "__main__":
    unittest.main()
