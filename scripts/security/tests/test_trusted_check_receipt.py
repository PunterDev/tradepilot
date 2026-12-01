from __future__ import annotations

import copy
import hashlib
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
SCRIPT = ROOT / "scripts/security/trusted_check_receipt.py"
WORKFLOW = ROOT / ".github/workflows/trusted-pr-dependency-check.yml"
SPEC = importlib.util.spec_from_file_location("trusted_check_receipt", SCRIPT)
assert SPEC and SPEC.loader
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class TrustedCheckReceiptTests(unittest.TestCase):
    repository = "PunterDev/tradepilot"
    repository_id = 1228343814
    head = "c" * 40
    base = "4" * 40
    run_id = 46350539782
    attempt = 1
    check_id = 141623201263
    external_id = f"trusted-scan:{run_id}:attempt:{attempt}:head:{head}"

    @staticmethod
    def workflow_script(start_marker: str, end_marker: str) -> str:
        workflow = WORKFLOW.read_text(encoding="utf-8")
        start = workflow.index(start_marker) + len(start_marker)
        end = workflow.index(end_marker, start)
        return textwrap.dedent(workflow[start:end]).strip()

    def run_inventory_validation(
        self, root: Path, *, expected_digest: str | None = None,
    ) -> subprocess.CompletedProcess[str]:
        output = root / "github-output"
        environment = os.environ.copy()
        environment.update({
            "RUNNER_TEMP": str(root),
            "GITHUB_OUTPUT": str(output),
            "RECEIPT_HELPER_SHA256": expected_digest or hashlib.sha256(
                SCRIPT.read_bytes()
            ).hexdigest(),
        })
        script = self.workflow_script(
            "# TRUSTED_HELPER_INVENTORY_VALIDATION_START",
            "# TRUSTED_HELPER_INVENTORY_VALIDATION_END",
        )
        return subprocess.run(
            ["bash", "-c", script], env=environment, text=True,
            capture_output=True, check=False,
        )

    def setUp(self) -> None:
        self.pr = {
            "number": 27,
            "state": "open",
            "head": {
                "sha": self.head,
                "repo": {"id": self.repository_id, "full_name": self.repository},
            },
            "base": {
                "ref": "master",
                "sha": self.base,
                "repo": {"id": self.repository_id, "full_name": self.repository},
            },
        }
        check_pr = {
            "number": 27,
            "head": {"sha": self.head},
        }
        common = {
            "id": self.check_id,
            "url": f"https://api.github.com/repos/{self.repository}/check-runs/{self.check_id}",
            "name": "trusted-dependency-check",
            "head_sha": self.head,
            "external_id": self.external_id,
            "status": "completed",
            "conclusion": "success",
            "app": {"id": 15368, "slug": "github-actions"},
            "check_suite": {"id": 125373513565},
            "pull_requests": [check_pr],
            "output": {
                "title": "Trusted Dependency-Check",
                "summary": "Credential-free scan result: success",
            },
            "started_at": "2026-11-30T04:01:58Z",
            "completed_at": "2026-11-30T04:01:58Z",
        }
        self.creation = copy.deepcopy(common)
        self.creation["details_url"] = (
            f"https://github.com/{self.repository}/actions/runs/{self.run_id}"
        )
        self.readback = copy.deepcopy(common)
        self.readback["details_url"] = (
            f"https://github.com/{self.repository}/runs/{self.check_id}"
        )

    def kwargs(self) -> dict[str, object]:
        return {
            "creation": copy.deepcopy(self.creation),
            "readback": copy.deepcopy(self.readback),
            "pr": copy.deepcopy(self.pr),
            "repository": self.repository,
            "repository_id": self.repository_id,
            "pull_request": 27,
            "workflow_path": ".github/workflows/trusted-pr-dependency-check.yml",
            "workflow_source_sha": self.base,
            "workflow_sha256": "a" * 64,
            "run_id": self.run_id,
            "run_attempt": self.attempt,
            "event_name": "pull_request_target",
            "publication_job": "publish-commit-specific-check",
            "helper_sha256": "b" * 64,
            "head_sha": self.head,
            "check_name": "trusted-dependency-check",
            "app_id": 15368,
            "app_slug": "github-actions",
            "external_id": self.external_id,
            "conclusion": "success",
            "report_artifact_id": 15345489536,
            "report_artifact_name": "trusted-dependency-check-report",
            "report_artifact_digest": "sha256:" + "d" * 64,
            "helper_artifact_id": 15350000000,
            "helper_artifact_name": (
                f"trusted-check-publication-helper-{self.run_id}-{self.attempt}"
            ),
            "helper_artifact_digest": "e" * 64,
        }

    def test_actual_provider_url_rewrite_produces_bound_receipt(self) -> None:
        receipt = MODULE.build_receipt(**self.kwargs())
        self.assertEqual(receipt["providerCheck"]["id"], self.check_id)
        self.assertEqual(receipt["providerCheck"]["externalId"], self.external_id)
        self.assertEqual(receipt["workflowRun"], {
            "id": self.run_id,
            "attempt": self.attempt,
            "event": "pull_request_target",
        })
        self.assertEqual(
            receipt["providerCheck"]["detailsUrl"],
            f"https://github.com/{self.repository}/runs/{self.check_id}",
        )

    def test_supported_workflow_run_url_is_not_used_as_identity(self) -> None:
        self.readback["details_url"] = self.creation["details_url"]
        receipt = MODULE.build_receipt(**self.kwargs())
        self.assertEqual(receipt["workflowRun"]["id"], self.run_id)
        self.assertEqual(receipt["providerCheck"]["externalId"], self.external_id)

    def test_missing_or_malformed_check_id_is_rejected(self) -> None:
        for value in (None, 0, -1, "141623201263"):
            with self.subTest(value=value):
                kwargs = self.kwargs()
                kwargs["creation"]["id"] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_missing_rewritten_or_forged_external_id_is_rejected(self) -> None:
        for value in (None, "", "trusted-scan:1:attempt:1:head:" + self.head):
            with self.subTest(value=value):
                kwargs = self.kwargs()
                kwargs["readback"]["external_id"] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_wrong_head_app_conclusion_run_and_attempt_are_rejected(self) -> None:
        mutations = (
            ("readback", "head_sha", "f" * 40),
            ("readback_app", "id", 1),
            ("readback", "conclusion", "failure"),
            ("argument", "run_id", self.run_id + 1),
            ("argument", "run_attempt", 2),
        )
        for target, field, value in mutations:
            with self.subTest(target=target, field=field):
                kwargs = self.kwargs()
                if target == "readback_app":
                    kwargs["readback"]["app"][field] = value
                elif target == "readback":
                    kwargs["readback"][field] = value
                else:
                    kwargs[field] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_creation_and_readback_must_identify_the_same_check_and_suite(self) -> None:
        for field, value in (("id", self.check_id + 1), ("check_suite", {"id": 9})):
            with self.subTest(field=field):
                kwargs = self.kwargs()
                kwargs["readback"][field] = value
                if field == "id":
                    kwargs["readback"]["url"] = (
                        f"https://api.github.com/repos/{self.repository}/check-runs/{value}"
                    )
                    kwargs["readback"]["details_url"] = (
                        f"https://github.com/{self.repository}/runs/{value}"
                    )
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_wrong_repository_or_pull_request_identity_is_rejected(self) -> None:
        for field, value in (("repository", "Attacker/tradepilot"), ("repository_id", 1)):
            with self.subTest(field=field):
                kwargs = self.kwargs()
                kwargs[field] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)
        kwargs = self.kwargs()
        kwargs["pr"]["base"]["sha"] = "f" * 40
        with self.assertRaises(MODULE.ReceiptError):
            MODULE.build_receipt(**kwargs)

    def test_missing_or_invalid_artifact_provenance_is_rejected(self) -> None:
        mutations = (
            ("report_artifact_id", 0),
            ("report_artifact_digest", "not-a-digest"),
            ("helper_artifact_id", 0),
            ("helper_artifact_digest", "sha256:" + "z" * 64),
            ("helper_artifact_name", "trusted-check-publication-helper-wrong"),
            ("report_artifact_name", "wrong-report"),
            ("helper_sha256", "0" * 63),
            ("workflow_sha256", "0" * 63),
        )
        for field, value in mutations:
            with self.subTest(field=field):
                kwargs = self.kwargs()
                kwargs[field] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_malformed_or_misleading_details_url_is_rejected(self) -> None:
        for value in (
            f"https://evil.example/{self.repository}/runs/{self.check_id}",
            f"https://github.com/{self.repository}/runs/{self.check_id + 1}",
            f"https://github.com/{self.repository}/actions/runs/{self.run_id}/extra",
        ):
            with self.subTest(value=value):
                kwargs = self.kwargs()
                kwargs["readback"]["details_url"] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_failed_or_incomplete_check_is_rejected(self) -> None:
        for field, value in (("status", "in_progress"), ("conclusion", None)):
            with self.subTest(field=field):
                kwargs = self.kwargs()
                kwargs["readback"][field] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_provider_timestamps_require_an_explicit_timezone(self) -> None:
        for value in (
            "2026-11-30T04:01:58",
            "2026-11-30 04:01:58Z",
            "2026-11-30T04:01:58+01",
            "2026-11-30T04:01:58+25:00",
            "2026-11-30T04:01:58+01:60",
            "2026-11-31T04:01:58Z",
            "2026-11-30T04:01:60Z",
            "2026-11-30T04:01:58Zjunk",
        ):
            with self.subTest(value=value):
                kwargs = self.kwargs()
                kwargs["readback"]["started_at"] = value
                with self.assertRaises(MODULE.ReceiptError):
                    MODULE.build_receipt(**kwargs)

    def test_provider_timestamps_accept_utc_and_explicit_offsets(self) -> None:
        utc_receipt = MODULE.build_receipt(**self.kwargs())
        self.assertEqual(utc_receipt["providerCheck"]["startedAt"], "2026-11-30T04:01:58Z")

        kwargs = self.kwargs()
        for response in (kwargs["creation"], kwargs["readback"]):
            response["started_at"] = "2026-11-30T09:31:58+05:30"
            response["completed_at"] = "2026-11-29T23:01:58-05:00"
        offset_receipt = MODULE.build_receipt(**kwargs)
        self.assertEqual(offset_receipt["providerCheck"]["startedAt"], "2026-11-30T04:01:58Z")
        self.assertEqual(offset_receipt["providerCheck"]["completedAt"], "2026-11-30T04:01:58Z")

    def test_duplicate_and_substituted_receipts_fail_closed(self) -> None:
        receipt = MODULE.build_receipt(**self.kwargs())
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "receipt.json"
            MODULE.write_receipt(path, receipt)
            with self.assertRaises(MODULE.ReceiptError):
                MODULE.write_receipt(path, receipt)
            path.write_text("{}\n", encoding="utf-8")
            with self.assertRaises(MODULE.ReceiptError):
                MODULE.validate_receipt_file(path, receipt)

    def test_receipt_generation_failure_is_fatal(self) -> None:
        receipt = MODULE.build_receipt(**self.kwargs())
        with tempfile.TemporaryDirectory() as directory:
            missing_parent = Path(directory) / "missing" / "receipt.json"
            with self.assertRaises(MODULE.ReceiptError):
                MODULE.write_receipt(missing_parent, receipt)

    def test_cli_writes_canonical_receipt_from_sanitized_provider_evidence(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            creation = root / "creation.json"
            readback = root / "readback.json"
            pr = root / "pr.json"
            receipt = root / "receipt.json"
            creation.write_text(json.dumps(self.creation), encoding="utf-8")
            readback.write_text(json.dumps(self.readback), encoding="utf-8")
            pr.write_text(json.dumps(self.pr), encoding="utf-8")
            command = [
                sys.executable, str(SCRIPT),
                "--creation-response", str(creation),
                "--readback-response", str(readback),
                "--pull-request-metadata", str(pr),
                "--receipt", str(receipt),
                "--repository", self.repository,
                "--repository-id", str(self.repository_id),
                "--pull-request", "27",
                "--workflow-path", ".github/workflows/trusted-pr-dependency-check.yml",
                "--workflow-source-sha", self.base,
                "--workflow-sha256", "a" * 64,
                "--run-id", str(self.run_id),
                "--run-attempt", str(self.attempt),
                "--event-name", "pull_request_target",
                "--publication-job", "publish-commit-specific-check",
                "--helper-sha256", "b" * 64,
                "--head-sha", self.head,
                "--check-name", "trusted-dependency-check",
                "--app-id", "15368",
                "--app-slug", "github-actions",
                "--external-id", self.external_id,
                "--conclusion", "success",
                "--report-artifact-id", "15345489536",
                "--report-artifact-name", "trusted-dependency-check-report",
                "--report-artifact-digest", "sha256:" + "d" * 64,
                "--helper-artifact-id", "15350000000",
                "--helper-artifact-name", f"trusted-check-publication-helper-{self.run_id}-{self.attempt}",
                "--helper-artifact-digest", "e" * 64,
            ]
            result = subprocess.run(command, text=True, capture_output=True, check=False)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn("TRUSTED_CHECK_RECEIPT=CREATED:", result.stdout)
            observed = json.loads(receipt.read_text(encoding="utf-8"))
            self.assertEqual(observed["providerCheck"]["id"], self.check_id)

    def test_workflow_uses_immutable_run_bound_artifacts_without_new_permissions(self) -> None:
        workflow = WORKFLOW.read_text(encoding="utf-8")
        publisher = workflow.split("  publish-commit-specific-check:", 1)[1]
        helper_download = publisher.split(
            "      - name: Download protected check receipt helper", 1
        )[1].split("      - name: Validate protected check receipt helper", 1)[0]
        self.assertIn("external_id=\"trusted-scan:$GITHUB_RUN_ID:attempt:$GITHUB_RUN_ATTEMPT:head:$SCANNED_HEAD\"", publisher)
        self.assertIn("trusted-check-publication-receipt-${{ github.run_id }}-${{ github.run_attempt }}", publisher)
        self.assertIn("trusted-check-publication-helper-${{ github.run_id }}-${{ github.run_attempt }}", workflow)
        self.assertIn("trusted_check_receipt.py", workflow)
        self.assertIn(
            "artifact-ids: ${{ needs.acquire-verified-nvd.outputs.helper_artifact_id }}",
            helper_download,
        )
        self.assertNotIn("\n          name:", helper_download)
        self.assertIn("merge-multiple: true", helper_download)
        self.assertIn("python3 -I \"$helper\"", publisher)
        self.assertIn(
            "HELPER_ARTIFACT_ID: ${{ needs.acquire-verified-nvd.outputs.helper_artifact_id }}",
            publisher,
        )
        self.assertIn('--helper-artifact-id "$HELPER_ARTIFACT_ID"', publisher)
        self.assertIn("--app-id 15368 --app-slug github-actions", publisher)
        self.assertIn("gh api \"repos/$GITHUB_REPOSITORY/check-runs/$check_id\"", publisher)
        self.assertIn("if-no-files-found: error", publisher)
        permissions = publisher.split("    steps:", 1)[0]
        self.assertIn("checks: write", permissions)
        self.assertIn("pull-requests: read", permissions)
        self.assertNotIn("id-token: write", permissions)
        self.assertNotIn("attestations: write", permissions)
        self.assertNotIn("actions: write", permissions)
        self.assertNotIn("contents: write", permissions)

    def test_helper_artifact_id_validation_rejects_missing_or_invalid_ids(self) -> None:
        script = self.workflow_script(
            "# TRUSTED_HELPER_ID_VALIDATION_START",
            "# TRUSTED_HELPER_ID_VALIDATION_END",
        )
        for artifact_id, accepted in (
            ("15350000000", True),
            ("", False),
            ("0", False),
            ("01", False),
            ("-1", False),
            ("artifact", False),
        ):
            with self.subTest(artifact_id=artifact_id):
                with tempfile.TemporaryDirectory() as directory:
                    environment = os.environ.copy()
                    environment.update({
                        "RUNNER_TEMP": directory,
                        "HELPER_ARTIFACT_ID": artifact_id,
                    })
                    result = subprocess.run(
                        ["bash", "-c", script], env=environment, text=True,
                        capture_output=True, check=False,
                    )
                    self.assertEqual(result.returncode == 0, accepted, result.stderr)

    def test_actual_helper_inventory_accepts_only_the_expected_regular_file(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            helper_dir = root / "check-receipt-helper"
            helper_dir.mkdir()
            helper = helper_dir / "trusted-check-receipt.py"
            helper.write_bytes(SCRIPT.read_bytes())
            result = self.run_inventory_validation(root)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(
                (root / "github-output").read_text(encoding="utf-8"),
                f"path={helper}\n",
            )

    def test_helper_inventory_rejects_missing_replaced_and_unexpected_content(self) -> None:
        scenarios = ("missing-directory", "missing", "replaced", "sibling", "nested")
        for scenario in scenarios:
            with self.subTest(scenario=scenario):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    helper_dir = root / "check-receipt-helper"
                    if scenario != "missing-directory":
                        helper_dir.mkdir()
                    helper = helper_dir / "trusted-check-receipt.py"
                    if scenario not in {"missing-directory", "missing"}:
                        helper.write_bytes(
                            b"replaced\n" if scenario == "replaced" else SCRIPT.read_bytes()
                        )
                    if scenario == "sibling":
                        (helper_dir / "unexpected.txt").write_text("unexpected", encoding="utf-8")
                    if scenario == "nested":
                        nested = helper_dir / "nested"
                        nested.mkdir()
                        (nested / "payload").write_text("unexpected", encoding="utf-8")
                    result = self.run_inventory_validation(root)
                    self.assertNotEqual(result.returncode, 0)

    def test_helper_inventory_rejects_symbolic_links(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            helper_dir = root / "check-receipt-helper"
            helper_dir.mkdir()
            target = root / "trusted-check-receipt.py"
            target.write_bytes(SCRIPT.read_bytes())
            (helper_dir / "trusted-check-receipt.py").symlink_to(target)
            result = self.run_inventory_validation(root)
            self.assertNotEqual(result.returncode, 0)

    def test_import_shadowing_payload_is_rejected_and_isolated_python_ignores_it(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            helper_dir = root / "check-receipt-helper"
            helper_dir.mkdir()
            helper = helper_dir / "trusted-check-receipt.py"
            helper.write_bytes(SCRIPT.read_bytes())
            shadow = helper_dir / "json.py"
            shadow.write_text("raise SystemExit(97)\n", encoding="utf-8")

            validation = self.run_inventory_validation(root)
            self.assertNotEqual(validation.returncode, 0)

            unisolated = subprocess.run(
                [sys.executable, str(helper), "--help"], text=True,
                capture_output=True, check=False,
            )
            self.assertEqual(unisolated.returncode, 97)
            isolated = subprocess.run(
                [sys.executable, "-I", str(helper), "--help"], text=True,
                capture_output=True, check=False,
            )
            self.assertEqual(isolated.returncode, 0, isolated.stderr)

    def test_helper_inventory_rejects_digest_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            helper_dir = root / "check-receipt-helper"
            helper_dir.mkdir()
            (helper_dir / "trusted-check-receipt.py").write_bytes(SCRIPT.read_bytes())
            result = self.run_inventory_validation(root, expected_digest="0" * 64)
            self.assertNotEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
