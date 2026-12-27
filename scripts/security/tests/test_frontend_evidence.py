#!/usr/bin/env python3
"""Adversarial tests for durable frontend evidence validation."""

from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts/security"))

from validate_frontend_evidence import (  # noqa: E402
    EvidenceError,
    load_json,
    validate_npm_audit,
    validate_playwright,
    validate_playwright_files,
    validate_playwright_stress,
    validate_vitest,
)


MANIFESTS = ROOT / "scripts/security/manifests"
UNIT_MANIFEST = json.loads((MANIFESTS / "frontend-unit-tests.json").read_text(encoding="utf-8"))
PLAYWRIGHT_MANIFEST = json.loads((MANIFESTS / "frontend-mocked-playwright.json").read_text(encoding="utf-8"))


def clean_npm_report() -> dict:
    return {
        "auditReportVersion": 2,
        "vulnerabilities": {},
        "metadata": {
            "vulnerabilities": {"info": 0, "low": 0, "moderate": 0, "high": 0, "critical": 0, "total": 0},
            "dependencies": {"prod": 114, "dev": 81, "optional": 48, "peer": 13, "peerOptional": 0, "total": 242},
        },
    }


def vulnerable_npm_report(severity: str = "high") -> dict:
    report = clean_npm_report()
    report["vulnerabilities"] = {
        "affected-package": {
            "name": "affected-package",
            "severity": severity,
            "isDirect": False,
            "via": [{
                "source": 123456,
                "name": "affected-package",
                "dependency": "affected-package",
                "title": "Captured npm advisory structure",
                "url": "https://github.com/advisories/GHSA-example",
                "severity": severity,
                "cwe": ["CWE-79"],
                "cvss": {"score": 8.1 if severity == "high" else 3.1, "vectorString": "CVSS:3.1/AV:N/AC:L"},
                "range": "<1.2.3",
            }],
            "effects": [],
            "range": "<1.2.3",
            "nodes": ["node_modules/affected-package"],
            "fixAvailable": {"name": "affected-package", "version": "1.2.3", "isSemVerMajor": False},
        }
    }
    report["metadata"]["vulnerabilities"][severity] = 1
    report["metadata"]["vulnerabilities"]["total"] = 1
    return report


def vitest_report() -> dict:
    by_file: dict[str, list] = {}
    for item in UNIT_MANIFEST["tests"]:
        by_file.setdefault(item["file"], []).append({
            "ancestorTitles": item["ancestors"],
            "title": item["title"],
            "fullName": " ".join([*item["ancestors"], item["title"]]),
            "status": item["outcome"],
            "failureMessages": [],
        })
    return {
        "success": True,
        "numTotalTests": 166,
        "numPassedTests": 166,
        "numFailedTests": 0,
        "numPendingTests": 0,
        "numTodoTests": 0,
        "testResults": [{
            "name": f"/checkout/frontend/{file}",
            "assertionResults": assertions,
        } for file, assertions in by_file.items()],
    }


def playwright_evidence() -> dict:
    return {
        "schemaVersion": 1,
        "status": "passed",
        "config": {"workers": 1, "project": "chromium", "repeatEach": 1, "retries": 0},
        "tests": [{
            "identity": item["identity"],
            "project": "chromium",
            "outcome": item["outcome"],
            "expectedStatus": item["outcome"],
            "retry": 0,
            "repeatEachIndex": 0,
        } for item in PLAYWRIGHT_MANIFEST["tests"]],
    }


def playwright_report(evidence: dict | None = None) -> dict:
    evidence = evidence or playwright_evidence()
    suites_by_file: dict[str, dict] = {}
    stats = {"expected": 0, "skipped": 0, "unexpected": 0, "flaky": 0}
    for index, item in enumerate(evidence["tests"]):
        file, hierarchy = item["identity"].split("::", 1)
        titles = hierarchy.split(" > ")
        file_relative = file.removeprefix("e2e/")
        file_suite = suites_by_file.setdefault(file, {
            "title": Path(file_relative).name,
            "file": file_relative,
            "line": 0,
            "column": 0,
            "specs": [],
            "suites": [],
        })
        container = file_suite
        for title in titles[:-1]:
            nested = next((suite for suite in container["suites"] if suite["title"] == title), None)
            if nested is None:
                nested = {"title": title, "file": file_relative, "line": 1, "column": 1, "specs": [], "suites": []}
                container["suites"].append(nested)
            container = nested
        outcome = item["outcome"]
        expected_status = item["expectedStatus"]
        summary = "skipped" if outcome == "skipped" else "expected" if outcome == expected_status else "unexpected"
        stats[summary] += 1
        container["specs"].append({
            "title": titles[-1],
            "ok": summary in {"expected", "skipped"},
            "tags": [],
            "tests": [{
                "timeout": 30000,
                "annotations": [],
                "expectedStatus": expected_status,
                "projectId": item["project"],
                "projectName": item["project"],
                "results": [{
                    "workerIndex": index,
                    "parallelIndex": index,
                    "status": outcome,
                    "duration": 1,
                    "errors": [] if outcome in {"passed", "skipped"} else [{"message": "failure"}],
                    "stdout": [],
                    "stderr": [],
                    "retry": item["retry"],
                    "startTime": "2026-11-28T00:00:00.000Z",
                    "annotations": [],
                    "attachments": [],
                }],
                "status": summary,
            }],
            "id": f"test-{index}",
            "file": file_relative,
            "line": index + 1,
            "column": 1,
        })
    config = evidence["config"]
    project = config["project"]
    return {
        "config": {
            "workers": config["workers"],
            "projects": [{
                "id": project,
                "name": project,
                "repeatEach": config["repeatEach"],
                "retries": config["retries"],
                "testDir": "/checkout/frontend/e2e",
                "testMatch": ["**/*.@(spec|test).?(c|m)[jt]s?(x)"],
            }],
        },
        "suites": list(suites_by_file.values()),
        "stats": stats,
    }


def native_specs(report: dict) -> list[dict]:
    specs: list[dict] = []

    def visit(suite: dict) -> None:
        specs.extend(suite.get("specs", []))
        for child in suite.get("suites", []):
            visit(child)

    for suite in report.get("suites", []):
        visit(suite)
    return specs


def native_tests(report: dict) -> list[dict]:
    return [test for spec in native_specs(report) for test in spec.get("tests", [])]


class JsonLoadingTests(unittest.TestCase):
    def test_missing_empty_malformed_duplicate_and_invalid_numeric_json_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cases = {
                "empty.json": "",
                "malformed.json": "{not-json",
                "duplicate.json": '{"a":1,"a":2}',
                "nan.json": '{"a":NaN}',
            }
            for name, value in cases.items():
                path = root / name
                path.write_text(value, encoding="utf-8")
                with self.subTest(name=name), self.assertRaises(EvidenceError):
                    load_json(path)
            with self.assertRaises(EvidenceError):
                load_json(root / "missing.json")


class NpmAuditEvidenceTests(unittest.TestCase):
    def assert_rejected(self, report: dict, exit_code: int = 0) -> None:
        with self.assertRaises(EvidenceError):
            validate_npm_audit(report, exit_code, "high")

    def test_genuine_clean_report_passes(self) -> None:
        validate_npm_audit(clean_npm_report(), 0, "high")

    def test_low_findings_preserve_the_approved_high_threshold(self) -> None:
        validate_npm_audit(vulnerable_npm_report("low"), 0, "high")

    def test_genuine_high_report_fails_with_normal_or_incorrect_zero_exit(self) -> None:
        self.assert_rejected(vulnerable_npm_report("high"), 1)
        self.assert_rejected(vulnerable_npm_report("high"), 0)
        self.assert_rejected(vulnerable_npm_report("critical"), 0)

    def test_empty_object_wrong_version_and_missing_top_level_sections_fail(self) -> None:
        for report in ({}, {**clean_npm_report(), "auditReportVersion": 1}):
            with self.subTest(report=report), self.assertRaises(EvidenceError):
                validate_npm_audit(report, 0)
        for field in ("vulnerabilities", "metadata"):
            report = clean_npm_report()
            del report[field]
            self.assert_rejected(report)

    def test_invalid_negative_boolean_and_inconsistent_counts_fail(self) -> None:
        for value in (-1, True, 1.5, "0"):
            report = clean_npm_report()
            report["metadata"]["vulnerabilities"]["low"] = value
            self.assert_rejected(report)
        report = clean_npm_report()
        report["metadata"]["vulnerabilities"]["total"] = 1
        self.assert_rejected(report)

    def test_invalid_affected_package_and_advisory_structures_fail(self) -> None:
        mutations = []
        report = vulnerable_npm_report("low")
        report["vulnerabilities"]["affected-package"]["severity"] = "unknown"
        mutations.append(report)
        report = vulnerable_npm_report("low")
        report["vulnerabilities"]["affected-package"]["via"] = []
        mutations.append(report)
        report = vulnerable_npm_report("low")
        del report["vulnerabilities"]["affected-package"]["via"][0]["title"]
        mutations.append(report)
        report = vulnerable_npm_report("low")
        report["vulnerabilities"]["affected-package"]["fixAvailable"] = "yes"
        mutations.append(report)
        for candidate in mutations:
            self.assert_rejected(candidate)

    def test_registry_failure_and_error_response_fail_closed(self) -> None:
        self.assert_rejected(clean_npm_report(), 1)
        self.assert_rejected({"message": "registry unavailable", "error": {"summary": "", "detail": ""}}, 0)


class VitestEvidenceTests(unittest.TestCase):
    def assert_rejected(self, report: dict) -> None:
        with self.assertRaises(EvidenceError):
            validate_vitest(report, UNIT_MANIFEST)

    def test_exact_identity_report_passes(self) -> None:
        validate_vitest(vitest_report(), UNIT_MANIFEST)

    def test_empty_identity_array_with_correct_counts_fails(self) -> None:
        report = vitest_report()
        report["testResults"] = []
        self.assert_rejected(report)

    def test_wrong_duplicate_missing_and_substituted_identities_fail(self) -> None:
        for mutation in ("wrong", "duplicate", "missing", "substitute"):
            report = vitest_report()
            assertions = report["testResults"][0]["assertionResults"]
            if mutation == "wrong":
                assertions[0]["title"] = "wrong test identity"
            elif mutation == "duplicate":
                assertions[1] = copy.deepcopy(assertions[0])
            elif mutation == "missing":
                assertions.pop()
            else:
                assertions.pop()
                assertions.append({**copy.deepcopy(assertions[0]), "title": "unrelated passing substitution"})
            with self.subTest(mutation=mutation):
                self.assert_rejected(report)

    def test_failed_test_hidden_by_passing_aggregates_and_inconsistent_aggregates_fail(self) -> None:
        report = vitest_report()
        report["testResults"][0]["assertionResults"][0]["status"] = "failed"
        self.assert_rejected(report)
        report = vitest_report()
        report["numPassedTests"] = 121
        self.assert_rejected(report)


class PlaywrightEvidenceTests(unittest.TestCase):
    def assert_rejected(self, evidence: dict | None = None, report: dict | None = None) -> None:
        evidence = evidence or playwright_evidence()
        with self.assertRaises(EvidenceError):
            validate_playwright(evidence, PLAYWRIGHT_MANIFEST, report or playwright_report())

    def test_exact_identity_and_skip_inventory_passes(self) -> None:
        validate_playwright(playwright_evidence(), PLAYWRIGHT_MANIFEST, playwright_report())

    def test_genuine_serial_report_has_distinct_native_execution_identities(self) -> None:
        report = playwright_report()
        spec_ids = [spec["id"] for spec in native_specs(report)]
        self.assertEqual(230, len(spec_ids))
        self.assertEqual(len(spec_ids), len(set(spec_ids)))
        validate_playwright(playwright_evidence(), PLAYWRIGHT_MANIFEST, report)

    def test_complete_native_nested_suite_hierarchy_passes(self) -> None:
        report = playwright_report()
        production_suite = next(suite for suite in report["suites"] if suite["file"] == "production-smoke.spec.ts")
        self.assertEqual(["controlled production smoke"], [suite["title"] for suite in production_suite["suites"]])
        validate_playwright(playwright_evidence(), PLAYWRIGHT_MANIFEST, report)

    def test_missing_and_empty_native_suites_fail(self) -> None:
        report = playwright_report()
        del report["suites"]
        self.assert_rejected(report=report)
        report = playwright_report()
        report["suites"] = []
        self.assert_rejected(report=report)

    def test_correct_aggregates_with_failing_native_result_fail(self) -> None:
        report = playwright_report()
        test = native_tests(report)[0]
        test["results"][0]["status"] = "failed"
        test["results"][0]["errors"] = [{"message": "hidden failure"}]
        test["status"] = "unexpected"
        native_specs(report)[0]["ok"] = False
        self.assert_rejected(report=report)

    def test_missing_unexpected_and_duplicate_native_identities_fail(self) -> None:
        for mutation in ("missing", "unexpected", "duplicate"):
            report = playwright_report()
            specs = report["suites"][0]["specs"]
            if mutation == "missing":
                specs.pop()
            elif mutation == "unexpected":
                specs[0]["title"] = "unapproved passing substitution"
            else:
                specs.append(copy.deepcopy(specs[0]))
            with self.subTest(mutation=mutation):
                self.assert_rejected(report=report)

    def test_native_custom_outcome_expected_status_and_project_mismatches_fail(self) -> None:
        report = playwright_report()
        test = native_tests(report)[0]
        test["results"][0]["status"] = "skipped"
        test["status"] = "skipped"
        report["stats"]["expected"] -= 1
        report["stats"]["skipped"] += 1
        self.assert_rejected(report=report)

        report = playwright_report()
        native_tests(report)[0]["expectedStatus"] = "skipped"
        self.assert_rejected(report=report)

        report = playwright_report()
        native_tests(report)[0]["projectId"] = "firefox"
        native_tests(report)[0]["projectName"] = "firefox"
        self.assert_rejected(report=report)

    def test_native_retry_and_missing_or_inconsistent_results_fail(self) -> None:
        report = playwright_report()
        native_tests(report)[0]["results"][0]["retry"] = 1
        self.assert_rejected(report=report)

        report = playwright_report()
        native_tests(report)[0]["results"] = []
        self.assert_rejected(report=report)

        report = playwright_report()
        native_tests(report)[0]["status"] = "unexpected"
        self.assert_rejected(report=report)

    def test_native_spec_ids_are_required_nonempty_and_strings(self) -> None:
        for value in (None, "", "   ", 7):
            report = playwright_report()
            spec = native_specs(report)[0]
            if value is None:
                del spec["id"]
            else:
                spec["id"] = value
            with self.subTest(value=value):
                self.assert_rejected(report=report)

    def test_native_spec_contains_exactly_one_execution(self) -> None:
        report = playwright_report()
        spec = native_specs(report)[0]
        spec["tests"].append(copy.deepcopy(spec["tests"][0]))
        self.assert_rejected(report=report)

    def test_empty_correct_count_wrong_duplicate_missing_and_substituted_identities_fail(self) -> None:
        evidence = playwright_evidence()
        evidence["tests"] = []
        self.assert_rejected(evidence)
        for mutation in ("wrong", "duplicate", "missing", "substitute"):
            evidence = playwright_evidence()
            tests = evidence["tests"]
            if mutation == "wrong":
                tests[0]["identity"] = "e2e/unrelated.spec.ts::wrong"
            elif mutation == "duplicate":
                tests[1] = copy.deepcopy(tests[0])
            elif mutation == "missing":
                tests.pop()
            else:
                tests.pop()
                tests.append({**copy.deepcopy(tests[0]), "identity": "e2e/unrelated.spec.ts::passing substitution"})
            with self.subTest(mutation=mutation):
                self.assert_rejected(evidence)

    def test_wrong_project_additional_skip_and_skip_replacement_fail(self) -> None:
        evidence = playwright_evidence()
        evidence["tests"][0]["project"] = "firefox"
        self.assert_rejected(evidence)
        evidence = playwright_evidence()
        passed = next(item for item in evidence["tests"] if item["outcome"] == "passed")
        passed["outcome"] = "skipped"
        self.assert_rejected(evidence)
        evidence = playwright_evidence()
        skipped = next(item for item in evidence["tests"] if item["outcome"] == "skipped")
        passed = next(item for item in evidence["tests"] if item["outcome"] == "passed")
        skipped["outcome"] = "passed"
        passed["outcome"] = "skipped"
        self.assert_rejected(evidence)

    def test_failure_flaky_retry_and_inconsistent_run_status_fail(self) -> None:
        evidence = playwright_evidence()
        evidence["tests"][0]["outcome"] = "failed"
        self.assert_rejected(evidence)
        evidence = playwright_evidence()
        evidence["tests"][0]["retry"] = 1
        self.assert_rejected(evidence)
        evidence = playwright_evidence()
        evidence["status"] = "failed"
        self.assert_rejected(evidence)
        evidence = playwright_evidence()
        evidence["tests"][0]["expectedStatus"] = "skipped"
        self.assert_rejected(evidence)
        report = playwright_report()
        report["stats"]["expected"] = 179
        with self.assertRaises(EvidenceError):
            validate_playwright(playwright_evidence(), PLAYWRIGHT_MANIFEST, report)

    def test_file_inventory_detects_new_missing_and_unapproved_exclusions(self) -> None:
        expected_files = sorted({item["identity"].split("::", 1)[0] for item in PLAYWRIGHT_MANIFEST["tests"]})
        with tempfile.TemporaryDirectory() as directory:
            test_dir = Path(directory)
            for relative in expected_files + PLAYWRIGHT_MANIFEST["excludedFiles"]:
                path = test_dir / relative.removeprefix("e2e/")
                path.parent.mkdir(parents=True, exist_ok=True)
                path.touch()
            validate_playwright_files(PLAYWRIGHT_MANIFEST, test_dir)
            (test_dir / "new-silent-test.spec.ts").touch()
            with self.assertRaises(EvidenceError):
                validate_playwright_files(PLAYWRIGHT_MANIFEST, test_dir)

    def test_nested_eligible_specs_and_configured_extensions_cannot_escape_inventory(self) -> None:
        expected_files = sorted({item["identity"].split("::", 1)[0] for item in PLAYWRIGHT_MANIFEST["tests"]})
        with tempfile.TemporaryDirectory() as directory:
            test_dir = Path(directory)
            for relative in expected_files + PLAYWRIGHT_MANIFEST["excludedFiles"]:
                path = test_dir / relative.removeprefix("e2e/")
                path.parent.mkdir(parents=True, exist_ok=True)
                path.touch()
            nested = test_dir / "nested/new-suite.test.mts"
            nested.parent.mkdir(parents=True)
            nested.touch()
            with self.assertRaises(EvidenceError):
                validate_playwright_files(PLAYWRIGHT_MANIFEST, test_dir)

    def test_duplicate_basenames_in_different_directories_remain_distinct(self) -> None:
        manifest = {
            "schemaVersion": 1,
            "framework": "playwright",
            "project": "chromium",
            "excludedFiles": [],
            "tests": [
                {"identity": "e2e/a/shared.spec.ts::first", "outcome": "passed"},
                {"identity": "e2e/b/shared.spec.ts::second", "outcome": "passed"},
            ],
        }
        with tempfile.TemporaryDirectory() as directory:
            test_dir = Path(directory)
            (test_dir / "a").mkdir()
            (test_dir / "b").mkdir()
            (test_dir / "a/shared.spec.ts").touch()
            (test_dir / "b/shared.spec.ts").touch()
            validate_playwright_files(manifest, test_dir)
            (test_dir / "b/shared.spec.ts").unlink()
            with self.assertRaises(EvidenceError):
                validate_playwright_files(manifest, test_dir)


class PlaywrightStressEvidenceTests(unittest.TestCase):
    IDENTITY = "e2e/admin-backtest.spec.ts::interactive chart maximizes, preserves review navigation and restores with Escape"

    def evidence(self) -> dict:
        return {
            "schemaVersion": 1,
            "status": "passed",
            "config": {"workers": 5, "project": "chromium", "repeatEach": 20, "retries": 0},
            "tests": [{
                "identity": self.IDENTITY,
                "project": "chromium",
                "outcome": "passed",
                "expectedStatus": "passed",
                "retry": 0,
                "repeatEachIndex": index,
            } for index in range(20)],
        }

    def test_exact_twenty_repeat_evidence_passes(self) -> None:
        evidence = self.evidence()
        validate_playwright_stress(evidence, self.IDENTITY, playwright_report(evidence))

    def test_genuine_repeated_logical_identity_has_twenty_distinct_native_ids(self) -> None:
        evidence = self.evidence()
        report = playwright_report(evidence)
        specs = native_specs(report)
        self.assertEqual({self.IDENTITY.rsplit("::", 1)[1]}, {spec["title"] for spec in specs})
        self.assertEqual(20, len({spec["id"] for spec in specs}))
        validate_playwright_stress(evidence, self.IDENTITY, report)

    def test_twenty_copies_of_first_native_spec_fail(self) -> None:
        evidence = self.evidence()
        report = playwright_report(evidence)
        first = copy.deepcopy(native_specs(report)[0])
        report["suites"][0]["specs"] = [copy.deepcopy(first) for _ in range(20)]
        with self.assertRaises(EvidenceError):
            validate_playwright_stress(evidence, self.IDENTITY, report)

    def test_duplicate_native_spec_id_replacing_valid_execution_fails(self) -> None:
        evidence = self.evidence()
        report = playwright_report(evidence)
        specs = native_specs(report)
        specs[-1]["id"] = specs[0]["id"]
        with self.assertRaises(EvidenceError):
            validate_playwright_stress(evidence, self.IDENTITY, report)

    def test_duplicate_native_ids_across_nested_suites_fail(self) -> None:
        nested_identity = self.IDENTITY.replace("::", "::stress group > ", 1)
        evidence = self.evidence()
        for item in evidence["tests"]:
            item["identity"] = nested_identity
        report = playwright_report(evidence)
        file_suite = report["suites"][0]
        nested_suite = file_suite["suites"][0]
        second_suite = copy.deepcopy(nested_suite)
        nested_suite["specs"] = nested_suite["specs"][:10]
        second_suite["specs"] = second_suite["specs"][10:]
        second_suite["specs"][0]["id"] = nested_suite["specs"][0]["id"]
        file_suite["suites"] = [nested_suite, second_suite]
        with self.assertRaises(EvidenceError):
            validate_playwright_stress(evidence, nested_identity, report)

    def test_firefox_native_stress_configuration_fails(self) -> None:
        evidence = self.evidence()
        report = playwright_report(evidence)
        report["config"]["projects"][0]["id"] = "firefox"
        report["config"]["projects"][0]["name"] = "firefox"
        with self.assertRaises(EvidenceError):
            validate_playwright_stress(evidence, self.IDENTITY, report)

    def test_incomplete_or_inconsistent_native_stress_execution_fails(self) -> None:
        evidence = self.evidence()
        report = playwright_report(evidence)
        report["suites"][0]["specs"].pop()
        with self.assertRaises(EvidenceError):
            validate_playwright_stress(evidence, self.IDENTITY, report)
        report = playwright_report(evidence)
        native_tests(report)[0]["results"][0]["status"] = "failed"
        native_tests(report)[0]["results"][0]["errors"] = [{"message": "failure"}]
        native_tests(report)[0]["status"] = "unexpected"
        native_specs(report)[0]["ok"] = False
        with self.assertRaises(EvidenceError):
            validate_playwright_stress(evidence, self.IDENTITY, report)

    def test_wrong_worker_repeat_identity_outcome_retry_and_indexes_fail(self) -> None:
        mutations = []
        evidence = self.evidence(); evidence["config"]["workers"] = 1; mutations.append(evidence)
        evidence = self.evidence(); evidence["config"]["repeatEach"] = 19; mutations.append(evidence)
        evidence = self.evidence(); evidence["tests"][0]["identity"] = "unrelated"; mutations.append(evidence)
        evidence = self.evidence(); evidence["tests"][0]["outcome"] = "skipped"; mutations.append(evidence)
        evidence = self.evidence(); evidence["tests"][0]["retry"] = 1; mutations.append(evidence)
        evidence = self.evidence(); evidence["tests"][1]["repeatEachIndex"] = 0; mutations.append(evidence)
        evidence = self.evidence(); evidence["tests"][0]["expectedStatus"] = "skipped"; mutations.append(evidence)
        for evidence in mutations:
            with self.subTest(evidence=evidence), self.assertRaises(EvidenceError):
                validate_playwright_stress(evidence, self.IDENTITY, playwright_report(self.evidence()))
        evidence = self.evidence()
        report = playwright_report(evidence)
        report["stats"]["expected"] = 19
        with self.assertRaises(EvidenceError):
            validate_playwright_stress(evidence, self.IDENTITY, report)


if __name__ == "__main__":
    unittest.main()
