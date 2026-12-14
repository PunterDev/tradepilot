#!/usr/bin/env python3
"""Policy tests for the durable publisher and unprivileged frontend gates."""

from __future__ import annotations

import hashlib
import re
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
WORKFLOWS = ROOT / ".github/workflows"
PUBLISHER = WORKFLOWS / "publish-verified-nvd.yml"
ORDINARY = WORKFLOWS / "security-scans.yml"
FRONTEND = WORKFLOWS / "frontend-regression.yml"
TRUSTED = WORKFLOWS / "trusted-pr-dependency-check.yml"
POSTGRES = WORKFLOWS / "postgres-flyway-baseline.yml"

TRUSTED_SHA256 = "717b46264464cff4d368f8a6a7ff94a259a98328a49f9a4eff64490fa39e1e46"
POSTGRES_SHA256 = "0dc56f572cd2ac66f46000ec7fa3261fcc0f402487975c2b575faf5223100f65"
REAL_BACKEND_SPEC = "e2e/account-survival-real-backend.spec.ts"


def read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class DurableSecurityWorkflowPolicyTests(unittest.TestCase):
    def test_publisher_has_scheduled_and_manual_protected_execution(self) -> None:
        workflow = read(PUBLISHER)
        self.assertIn('cron: "23 */12 * * *"', workflow)
        self.assertIn("workflow_dispatch:", workflow)
        self.assertIn("github.repository == 'PunterDev/tradepilot'", workflow)
        self.assertIn("github.ref == 'refs/heads/master'", workflow)
        self.assertIn("environment: trusted-nvd-publisher", workflow)

    def test_publisher_serializes_without_cancelling_a_valid_refresh(self) -> None:
        workflow = read(PUBLISHER)
        self.assertRegex(workflow, r"(?ms)^concurrency:\n  group: publish-verified-nvd\n  cancel-in-progress: false$")

    def test_retention_does_not_weaken_manifest_freshness(self) -> None:
        publisher = read(PUBLISHER)
        consumer = read(TRUSTED)
        self.assertIn("retention-days: 3", publisher)
        self.assertEqual(publisher.count("--max-age-hours 24"), 1)
        self.assertGreaterEqual(consumer.count("--max-age-hours 24"), 2)
        self.assertNotIn("--max-age-hours 72", publisher + consumer)

    def test_nvd_credential_is_confined_to_the_protected_publisher(self) -> None:
        occurrences: list[str] = []
        for workflow in sorted(WORKFLOWS.glob("*.yml")):
            if "secrets.NVD_API_KEY" in read(workflow):
                occurrences.append(workflow.name)
        self.assertEqual(occurrences, [PUBLISHER.name])
        self.assertIn("NVD_API_KEY: ''", read(TRUSTED))
        self.assertNotIn("NVD_API_KEY", read(ORDINARY) + read(FRONTEND))

    def test_trusted_consumer_is_byte_identical_to_the_reviewed_generation(self) -> None:
        self.assertEqual(sha256(TRUSTED), TRUSTED_SHA256)
        self.assertEqual(sha256(POSTGRES), POSTGRES_SHA256)

    def test_trusted_consumer_accepts_only_valid_publisher_events(self) -> None:
        workflow = read(TRUSTED)
        self.assertIn('.event == "schedule" or .event == "workflow_dispatch"', workflow)
        self.assertIn('test "$artifact" != null', workflow)
        self.assertIn("gh attestation verify", workflow)
        self.assertIn("--deny-self-hosted-runners", workflow)

    def test_trusted_scanner_thresholds_and_exact_head_checks_are_unchanged(self) -> None:
        workflow = read(TRUSTED)
        for setting in (
            "org.owasp:dependency-check-maven:12.2.2:check",
            "-DautoUpdate=false",
            "-DfailOnError=true",
            "-DfailBuildOnCVSS=8",
            "-DfailBuildOnUnusedSuppressionRule=true",
            'test "$current_head" = "$SCANNED_HEAD"',
            "persist-credentials: false",
        ):
            self.assertIn(setting, workflow)

    def test_ordinary_pr_workflow_cannot_attempt_a_privileged_backend_update(self) -> None:
        workflow = read(ORDINARY)
        self.assertNotIn("dependency-check-maven", workflow)
        self.assertNotIn("Backend dependency check", workflow)
        self.assertNotRegex(workflow, r"(?m)^\s*mvn\b")
        dependency_check_workflows = [
            path.name for path in WORKFLOWS.glob("*.yml")
            if "dependency-check-maven" in read(path)
        ]
        self.assertEqual(dependency_check_workflows, [TRUSTED.name])

    def test_frontend_audit_is_independent_reproducible_and_fail_closed(self) -> None:
        workflow = read(ORDINARY)
        self.assertIn("frontend-dependency-audit:", workflow)
        self.assertNotRegex(workflow, r"(?ms)frontend-dependency-audit:.*?\n\s+needs:")
        self.assertIn("npm ci --ignore-scripts", workflow)
        self.assertIn("npm audit --audit-level=high --json", workflow)
        self.assertIn("audit_status=${PIPESTATUS[0]}", workflow)
        self.assertIn("validate_frontend_evidence.py npm-audit", workflow)
        self.assertIn("--threshold high", workflow)
        self.assertIn("test_frontend_evidence.py", workflow)
        self.assertIn("Upload the complete frontend advisory inventory", workflow)
        self.assertNotIn("--omit", workflow)

    def test_unprivileged_workflows_have_read_only_permissions_and_no_secrets(self) -> None:
        ordinary = read(ORDINARY)
        frontend = read(FRONTEND)
        self.assertRegex(ordinary, r"(?m)^permissions:\n  contents: read$")
        self.assertRegex(frontend, r"(?m)^permissions:\n  contents: read$")
        self.assertNotRegex(ordinary + frontend, r"(?m)^\s+\w[\w-]*: write$")
        self.assertNotIn("secrets.", frontend)

    def test_frontend_gate_runs_all_required_commands_after_clean_install(self) -> None:
        workflow = read(FRONTEND)
        commands = (
            "npm ci",
            "npm run test:unit",
            "npx tsc --noEmit",
            "npm run build",
            "npm run seo:audit",
            "npm run seo:schema",
            "npm run seo:links",
            "npx playwright install --with-deps chromium",
        )
        positions = [workflow.index(command) for command in commands]
        self.assertEqual(positions, sorted(positions))
        self.assertLess(workflow.index("npm run build"), workflow.index("npx playwright test"))

    def test_frontend_gate_has_an_explicit_complete_mocked_spec_inventory(self) -> None:
        workflow = read(FRONTEND)
        configured = set(re.findall(r"^\s+(e2e/[\w-]+\.spec\.ts) \\$", workflow, re.MULTILINE))
        expected = {
            f"e2e/{path.name}" for path in (ROOT / "frontend/e2e").glob("*.spec.ts")
            if path.name != Path(REAL_BACKEND_SPEC).name
        }
        self.assertEqual(configured, expected)
        self.assertNotIn(REAL_BACKEND_SPEC, configured)

    def test_frontend_gate_enforces_reviewed_identities_outcomes_and_concurrency(self) -> None:
        workflow = read(FRONTEND)
        for requirement in (
            "validate_frontend_evidence.py vitest",
            "frontend-unit-tests.json",
            "validate_frontend_evidence.py playwright-files",
            "validate_frontend_evidence.py playwright",
            "frontend-mocked-playwright.json",
            "playwright_evidence_reporter.cjs",
            "--retries=0",
            "--workers=1",
            "--repeat-each=20 --workers=5 --retries=0",
            "validate_frontend_evidence.py playwright-stress",
        ):
            self.assertIn(requirement, workflow)

    def test_new_frontend_workflow_uses_only_immutable_action_revisions(self) -> None:
        workflow = read(FRONTEND)
        action_revisions = re.findall(r"uses: [^@\s]+@([^\s]+)", workflow)
        self.assertTrue(action_revisions)
        self.assertTrue(all(re.fullmatch(r"[0-9a-f]{40}", revision) for revision in action_revisions))


if __name__ == "__main__":
    unittest.main()
