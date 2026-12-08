#!/usr/bin/env python3
"""Fail-closed validation for npm, Vitest, and Playwright CI evidence."""

from __future__ import annotations

import argparse
import json
import math
import re
import sys
from collections import Counter
from pathlib import Path, PurePosixPath
from typing import Any


SEVERITIES = ("info", "low", "moderate", "high", "critical")
SEVERITY_RANK = {severity: index for index, severity in enumerate(SEVERITIES)}


class EvidenceError(ValueError):
    """Raised when evidence is missing, malformed, or internally inconsistent."""


def _reject_duplicate_fields(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise EvidenceError(f"duplicate JSON field: {key}")
        result[key] = value
    return result


def load_json(path: Path) -> Any:
    try:
        raw = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise EvidenceError(f"cannot read {path}: {exc}") from exc
    if not raw.strip():
        raise EvidenceError(f"empty JSON evidence: {path}")
    try:
        return json.loads(
            raw,
            object_pairs_hook=_reject_duplicate_fields,
            parse_constant=lambda value: (_ for _ in ()).throw(EvidenceError(f"invalid JSON numeric value: {value}")),
        )
    except EvidenceError:
        raise
    except (json.JSONDecodeError, UnicodeError) as exc:
        raise EvidenceError(f"invalid JSON evidence: {path}: {exc}") from exc


def _object(value: Any, label: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise EvidenceError(f"{label} must be an object")
    return value


def _array(value: Any, label: str) -> list[Any]:
    if not isinstance(value, list):
        raise EvidenceError(f"{label} must be an array")
    return value


def _text(value: Any, label: str) -> str:
    if not isinstance(value, str) or not value.strip():
        raise EvidenceError(f"{label} must be a nonempty string")
    return value


def _count(value: Any, label: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        raise EvidenceError(f"{label} must be a nonnegative integer")
    return value


def _finite_number(value: Any, label: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value):
        raise EvidenceError(f"{label} must be a finite number")
    return float(value)


def _normalize_frontend_path(value: Any, label: str) -> str:
    path = _text(value, label).replace("\\", "/")
    marker = "/frontend/"
    if marker in path:
        path = path.split(marker, 1)[1]
    elif path.startswith("frontend/"):
        path = path[len("frontend/"):]
    if path.startswith("/") or ".." in PurePosixPath(path).parts:
        raise EvidenceError(f"{label} is not a repository-relative frontend path")
    return path


def validate_npm_audit(report: Any, npm_exit_code: int, threshold: str = "high") -> None:
    if npm_exit_code != 0:
        raise EvidenceError(f"npm audit execution failed with exit code {npm_exit_code}")
    if threshold not in SEVERITY_RANK:
        raise EvidenceError(f"unsupported audit threshold: {threshold}")
    root = _object(report, "npm audit report")
    if "error" in root or "message" in root:
        raise EvidenceError("npm audit returned an audit-service error response")
    if root.get("auditReportVersion") != 2:
        raise EvidenceError("npm auditReportVersion must be 2")

    inventory = _object(root.get("vulnerabilities"), "npm vulnerabilities")
    metadata = _object(root.get("metadata"), "npm metadata")
    severity_counts = _object(metadata.get("vulnerabilities"), "npm metadata.vulnerabilities")
    actual_counts = {severity: 0 for severity in SEVERITIES}

    for package_name, raw_record in inventory.items():
        _text(package_name, "npm vulnerability package name")
        record = _object(raw_record, f"npm vulnerability {package_name}")
        if record.get("name") != package_name:
            raise EvidenceError(f"npm vulnerability {package_name} has a mismatched name")
        severity = record.get("severity")
        if severity not in SEVERITY_RANK:
            raise EvidenceError(f"npm vulnerability {package_name} has invalid severity")
        actual_counts[severity] += 1
        if not isinstance(record.get("isDirect"), bool):
            raise EvidenceError(f"npm vulnerability {package_name}.isDirect must be boolean")
        via = _array(record.get("via"), f"npm vulnerability {package_name}.via")
        if not via:
            raise EvidenceError(f"npm vulnerability {package_name}.via cannot be empty")
        for index, advisory in enumerate(via):
            if isinstance(advisory, str):
                _text(advisory, f"npm vulnerability {package_name}.via[{index}]")
                continue
            advisory_object = _object(advisory, f"npm vulnerability {package_name}.via[{index}]")
            for field in ("source", "name", "dependency", "title", "url", "severity", "range"):
                if field not in advisory_object:
                    raise EvidenceError(f"npm advisory for {package_name} is missing {field}")
            if isinstance(advisory_object["source"], bool) or not isinstance(advisory_object["source"], (int, str)):
                raise EvidenceError(f"npm advisory for {package_name} has invalid source")
            for field in ("name", "dependency", "title", "url", "range"):
                _text(advisory_object[field], f"npm advisory {package_name}.{field}")
            if advisory_object["severity"] not in SEVERITY_RANK:
                raise EvidenceError(f"npm advisory for {package_name} has invalid severity")
            if "cvss" in advisory_object:
                cvss = _object(advisory_object["cvss"], f"npm advisory {package_name}.cvss")
                score = _finite_number(cvss.get("score"), f"npm advisory {package_name}.cvss.score")
                if score < 0 or score > 10:
                    raise EvidenceError(f"npm advisory {package_name} CVSS score is outside 0..10")
                _text(cvss.get("vectorString"), f"npm advisory {package_name}.cvss.vectorString")
        for field in ("effects", "nodes"):
            values = _array(record.get(field), f"npm vulnerability {package_name}.{field}")
            for index, value in enumerate(values):
                _text(value, f"npm vulnerability {package_name}.{field}[{index}]")
        _text(record.get("range"), f"npm vulnerability {package_name}.range")
        fix = record.get("fixAvailable")
        if not isinstance(fix, (bool, dict)):
            raise EvidenceError(f"npm vulnerability {package_name}.fixAvailable is invalid")
        if isinstance(fix, dict):
            _text(fix.get("name"), f"npm vulnerability {package_name}.fixAvailable.name")
            _text(fix.get("version"), f"npm vulnerability {package_name}.fixAvailable.version")
            if not isinstance(fix.get("isSemVerMajor"), bool):
                raise EvidenceError(f"npm vulnerability {package_name}.fixAvailable.isSemVerMajor must be boolean")

    reported_counts = {severity: _count(severity_counts.get(severity), f"npm {severity} count") for severity in SEVERITIES}
    reported_total = _count(severity_counts.get("total"), "npm total vulnerability count")
    if reported_total != sum(reported_counts.values()):
        raise EvidenceError("npm severity counts do not sum to the reported total")
    if reported_counts != actual_counts or reported_total != len(inventory):
        raise EvidenceError("npm vulnerability inventory does not reconcile with metadata")

    dependencies = _object(metadata.get("dependencies"), "npm metadata.dependencies")
    for field in ("prod", "dev", "optional", "peer", "peerOptional", "total"):
        _count(dependencies.get(field), f"npm dependency count {field}")

    blocking = [severity for severity in SEVERITIES if SEVERITY_RANK[severity] >= SEVERITY_RANK[threshold] and actual_counts[severity]]
    if blocking:
        raise EvidenceError(f"npm audit contains findings at or above {threshold}: {', '.join(blocking)}")


def _manifest_tests(manifest: Any, framework: str) -> list[dict[str, Any]]:
    root = _object(manifest, f"{framework} manifest")
    if root.get("schemaVersion") != 1 or root.get("framework") != framework:
        raise EvidenceError(f"invalid {framework} manifest identity")
    tests = _array(root.get("tests"), f"{framework} manifest tests")
    if not tests:
        raise EvidenceError(f"{framework} manifest cannot be empty")
    return [_object(test, f"{framework} manifest test") for test in tests]


def _vitest_identity(file: str, ancestors: list[str], title: str) -> str:
    return f"{file}::{'>'.join([*ancestors, title])}"


def validate_vitest(report: Any, manifest: Any) -> None:
    expected: dict[str, str] = {}
    for item in _manifest_tests(manifest, "vitest"):
        file = _normalize_frontend_path(item.get("file"), "Vitest manifest file")
        ancestors = [_text(value, "Vitest manifest ancestor") for value in _array(item.get("ancestors"), "Vitest manifest ancestors")]
        title = _text(item.get("title"), "Vitest manifest title")
        outcome = item.get("outcome")
        if outcome != "passed":
            raise EvidenceError("Vitest manifest permits only passed outcomes")
        identity = _vitest_identity(file, ancestors, title)
        if identity in expected:
            raise EvidenceError(f"duplicate Vitest manifest identity: {identity}")
        expected[identity] = outcome

    root = _object(report, "Vitest report")
    results = _array(root.get("testResults"), "Vitest testResults")
    actual: dict[str, str] = {}
    status_counts: Counter[str] = Counter()
    for file_result in results:
        file_object = _object(file_result, "Vitest file result")
        file = _normalize_frontend_path(file_object.get("name"), "Vitest source file")
        assertions = _array(file_object.get("assertionResults"), "Vitest assertionResults")
        for assertion in assertions:
            assertion_object = _object(assertion, "Vitest assertion")
            ancestors = [_text(value, "Vitest ancestor title") for value in _array(assertion_object.get("ancestorTitles"), "Vitest ancestorTitles")]
            title = _text(assertion_object.get("title"), "Vitest test title")
            status = _text(assertion_object.get("status"), "Vitest test status")
            identity = _vitest_identity(file, ancestors, title)
            if identity in actual:
                raise EvidenceError(f"duplicate Vitest report identity: {identity}")
            actual[identity] = status
            status_counts[status] += 1

    if actual != expected:
        missing = sorted(set(expected) - set(actual))
        extra = sorted(set(actual) - set(expected))
        wrong = sorted(identity for identity in expected.keys() & actual.keys() if expected[identity] != actual[identity])
        raise EvidenceError(f"Vitest identity/outcome mismatch; missing={missing}, extra={extra}, wrong={wrong}")
    if root.get("success") is not True:
        raise EvidenceError("Vitest report success must be true")
    aggregate = {
        "total": _count(root.get("numTotalTests"), "Vitest total"),
        "passed": _count(root.get("numPassedTests"), "Vitest passed"),
        "failed": _count(root.get("numFailedTests"), "Vitest failed"),
        "pending": _count(root.get("numPendingTests"), "Vitest pending"),
        "todo": _count(root.get("numTodoTests"), "Vitest todo"),
    }
    if aggregate != {"total": len(expected), "passed": len(expected), "failed": 0, "pending": 0, "todo": 0}:
        raise EvidenceError("Vitest aggregate statistics do not reconcile with approved identities")
    if status_counts != Counter({"passed": len(expected)}):
        raise EvidenceError("Vitest individual outcomes are not all passed")


def _playwright_manifest(manifest: Any) -> tuple[dict[str, str], str, set[str]]:
    root = _object(manifest, "Playwright manifest")
    tests = _manifest_tests(root, "playwright")
    project = _text(root.get("project"), "Playwright manifest project")
    excluded = {_normalize_frontend_path(value, "Playwright excluded file") for value in _array(root.get("excludedFiles"), "Playwright excludedFiles")}
    expected: dict[str, str] = {}
    for item in tests:
        identity = _text(item.get("identity"), "Playwright manifest identity")
        outcome = item.get("outcome")
        if outcome not in {"passed", "skipped"}:
            raise EvidenceError(f"invalid Playwright manifest outcome for {identity}")
        if identity in expected:
            raise EvidenceError(f"duplicate Playwright manifest identity: {identity}")
        expected[identity] = outcome
    return expected, project, excluded


def validate_playwright_files(manifest: Any, test_dir: Path) -> None:
    expected, _, excluded = _playwright_manifest(manifest)
    expected_files = {identity.split("::", 1)[0] for identity in expected}
    eligible = re.compile(r"^.+\.(?:spec|test)\.[cm]?[jt]sx?$")
    discovered = {
        f"e2e/{path.relative_to(test_dir).as_posix()}"
        for path in test_dir.rglob("*")
        if path.is_file() and eligible.fullmatch(path.name)
    }
    if discovered != expected_files | excluded:
        raise EvidenceError(
            f"Playwright file inventory mismatch; missing={sorted((expected_files | excluded) - discovered)}, "
            f"unexpected={sorted(discovered - expected_files - excluded)}"
        )


def _validate_playwright_evidence_shape(evidence: Any) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    root = _object(evidence, "Playwright evidence")
    if root.get("schemaVersion") != 1:
        raise EvidenceError("invalid Playwright evidence version")
    config = _object(root.get("config"), "Playwright evidence config")
    tests = [_object(value, "Playwright evidence test") for value in _array(root.get("tests"), "Playwright evidence tests")]
    if not tests:
        raise EvidenceError("Playwright evidence tests cannot be empty")
    return config, tests


def _playwright_file(value: Any, label: str) -> str:
    path = _normalize_frontend_path(value, label)
    if not path.startswith("e2e/"):
        path = f"e2e/{path}"
    if not path.startswith("e2e/") or path == "e2e/":
        raise EvidenceError(f"{label} is outside frontend/e2e")
    return path


def _native_summary_status(expected_status: str, outcome: str) -> str:
    if outcome == "skipped":
        return "skipped"
    if outcome == expected_status:
        return "expected"
    return "unexpected"


def _validate_playwright_native_report(
    report: Any,
    expected_records: Counter[tuple[str, str, str, str, int]],
    expected_config: dict[str, Any],
) -> None:
    root = _object(report, "Playwright native report")
    config = _object(root.get("config"), "Playwright native report config")
    if _count(config.get("workers"), "Playwright native workers") != expected_config["workers"]:
        raise EvidenceError("Playwright native report has the wrong worker count")
    projects = _array(config.get("projects"), "Playwright native projects")
    if len(projects) != 1:
        raise EvidenceError("Playwright native report must contain exactly one configured project")
    native_project = _object(projects[0], "Playwright native project")
    project = expected_config["project"]
    if native_project.get("id") != project or native_project.get("name") != project:
        raise EvidenceError("Playwright native report has the wrong configured project")
    if _count(native_project.get("repeatEach"), "Playwright native repeatEach") != expected_config["repeatEach"]:
        raise EvidenceError("Playwright native report has the wrong repeatEach")
    if _count(native_project.get("retries"), "Playwright native retries") != expected_config["retries"]:
        raise EvidenceError("Playwright native report has the wrong retry configuration")

    suites = _array(root.get("suites"), "Playwright native report suites")
    if not suites:
        raise EvidenceError("Playwright native report suites cannot be empty")

    actual_records: Counter[tuple[str, str, str, str, int]] = Counter()
    summary_counts: Counter[str] = Counter()
    native_spec_ids: set[str] = set()
    native_execution_keys: set[tuple[str, str]] = set()

    def validate_spec(raw_spec: Any, file: str, ancestors: list[str]) -> None:
        spec = _object(raw_spec, "Playwright native spec")
        spec_id = _text(spec.get("id"), "Playwright native spec id")
        if spec_id in native_spec_ids:
            raise EvidenceError(f"duplicate Playwright native spec id: {spec_id}")
        native_spec_ids.add(spec_id)
        spec_file = _playwright_file(spec.get("file"), "Playwright native spec file")
        if spec_file != file:
            raise EvidenceError("Playwright native spec file conflicts with its suite")
        title = _text(spec.get("title"), "Playwright native spec title")
        identity = f"{file}::{' > '.join([*ancestors, title])}"
        tests = _array(spec.get("tests"), f"Playwright native tests for {identity}")
        if len(tests) != 1:
            raise EvidenceError(f"Playwright native spec must have exactly one execution: {identity}")
        spec_ok = spec.get("ok")
        if not isinstance(spec_ok, bool):
            raise EvidenceError(f"Playwright native spec ok must be boolean: {identity}")
        for raw_test in tests:
            test = _object(raw_test, f"Playwright native test for {identity}")
            expected_status = test.get("expectedStatus")
            if expected_status not in {"passed", "skipped"}:
                raise EvidenceError(f"invalid Playwright native expected status for {identity}")
            project_id = test.get("projectId")
            project_name = test.get("projectName")
            if project_id != project or project_name != project:
                raise EvidenceError(f"incorrect Playwright native project for {identity}")
            execution_key = (spec_id, project_id)
            if execution_key in native_execution_keys:
                raise EvidenceError(f"duplicate Playwright native execution key: {execution_key}")
            native_execution_keys.add(execution_key)
            results = _array(test.get("results"), f"Playwright native results for {identity}")
            if len(results) != 1:
                raise EvidenceError(f"Playwright native test must have exactly one result: {identity}")
            result = _object(results[0], f"Playwright native result for {identity}")
            outcome = result.get("status")
            if outcome not in {"passed", "skipped", "failed", "timedOut", "interrupted"}:
                raise EvidenceError(f"invalid Playwright native outcome for {identity}")
            retry = _count(result.get("retry"), f"Playwright native retry for {identity}")
            if retry != 0:
                raise EvidenceError(f"Playwright native retry detected for {identity}")
            errors = _array(result.get("errors"), f"Playwright native errors for {identity}")
            if outcome in {"passed", "skipped"} and errors:
                raise EvidenceError(f"successful Playwright native result contains errors: {identity}")
            summary = test.get("status")
            if summary not in {"expected", "skipped", "unexpected", "flaky"}:
                raise EvidenceError(f"invalid Playwright native summary status for {identity}")
            if summary != _native_summary_status(expected_status, outcome):
                raise EvidenceError(f"contradictory Playwright native statuses for {identity}")
            if spec_ok != (summary in {"expected", "skipped"}):
                raise EvidenceError(f"Playwright native spec status conflicts with execution: {identity}")
            actual_records[(identity, project_name, expected_status, outcome, retry)] += 1
            summary_counts[summary] += 1

    def walk_suite(raw_suite: Any, file: str, ancestors: list[str]) -> None:
        suite = _object(raw_suite, "Playwright native nested suite")
        suite_file = _playwright_file(suite.get("file"), "Playwright native nested suite file")
        if suite_file != file:
            raise EvidenceError("Playwright native nested suite file conflicts with its parent")
        title = _text(suite.get("title"), "Playwright native nested suite title")
        nested_ancestors = [*ancestors, title]
        for raw_spec in _array(suite.get("specs", []), "Playwright native nested suite specs"):
            validate_spec(raw_spec, file, nested_ancestors)
        for child in _array(suite.get("suites", []), "Playwright native child suites"):
            walk_suite(child, file, nested_ancestors)

    for raw_suite in suites:
        suite = _object(raw_suite, "Playwright native file suite")
        file = _playwright_file(suite.get("file"), "Playwright native file suite file")
        title = _text(suite.get("title"), "Playwright native file suite title")
        if title != PurePosixPath(file).name:
            raise EvidenceError("Playwright native file suite title does not match its file")
        for raw_spec in _array(suite.get("specs", []), "Playwright native file suite specs"):
            validate_spec(raw_spec, file, [])
        for child in _array(suite.get("suites", []), "Playwright native nested suites"):
            walk_suite(child, file, [])

    if not actual_records:
        raise EvidenceError("Playwright native report contains no test executions")
    if actual_records != expected_records:
        missing = sorted((expected_records - actual_records).elements())
        extra = sorted((actual_records - expected_records).elements())
        raise EvidenceError(f"Playwright native/custom execution mismatch; missing={missing}, extra={extra}")

    stats = _object(root.get("stats"), "Playwright native report stats")
    aggregate = Counter(
        {
            outcome: _count(stats.get(outcome), f"Playwright native {outcome}")
            for outcome in ("expected", "skipped", "unexpected", "flaky")
        }
    )
    if aggregate != summary_counts:
        raise EvidenceError(
            f"Playwright native aggregates do not reconcile: actual={dict(aggregate)}, "
            f"expected={dict(summary_counts)}"
        )


def validate_playwright(evidence: Any, manifest: Any, report: Any) -> None:
    expected, project, _ = _playwright_manifest(manifest)
    config, tests = _validate_playwright_evidence_shape(evidence)
    if _count(config.get("workers"), "Playwright workers") != 1:
        raise EvidenceError("serial Playwright evidence must use one worker")
    if config.get("project") != project:
        raise EvidenceError("serial Playwright evidence has the wrong configured project")
    if _count(config.get("repeatEach"), "Playwright repeatEach") != 1:
        raise EvidenceError("serial Playwright evidence must use repeat-each 1")
    if _count(config.get("retries"), "Playwright retries") != 0:
        raise EvidenceError("serial Playwright evidence must disable retries")
    actual: dict[str, str] = {}
    outcome_counts: Counter[str] = Counter()
    custom_records: Counter[tuple[str, str, str, str, int]] = Counter()
    for item in tests:
        identity = _text(item.get("identity"), "Playwright evidence identity")
        if identity in actual:
            raise EvidenceError(f"duplicate Playwright evidence identity: {identity}")
        if item.get("project") != project:
            raise EvidenceError(f"incorrect Playwright project for {identity}")
        if item.get("expectedStatus") != expected.get(identity):
            raise EvidenceError(f"unexpected Playwright expected status for {identity}")
        outcome = item.get("outcome")
        if outcome not in {"passed", "skipped", "failed", "timedOut", "interrupted"}:
            raise EvidenceError(f"invalid Playwright outcome for {identity}")
        if _count(item.get("retry"), f"Playwright retry for {identity}") != 0:
            raise EvidenceError(f"Playwright retry detected for {identity}")
        if _count(item.get("repeatEachIndex"), f"Playwright repeat index for {identity}") != 0:
            raise EvidenceError(f"unexpected Playwright repeat index for {identity}")
        actual[identity] = outcome
        outcome_counts[outcome] += 1
        custom_records[(identity, project, item.get("expectedStatus"), outcome, 0)] += 1
    if actual != expected:
        missing = sorted(set(expected) - set(actual))
        extra = sorted(set(actual) - set(expected))
        wrong = sorted(identity for identity in expected.keys() & actual.keys() if expected[identity] != actual[identity])
        raise EvidenceError(f"Playwright identity/outcome mismatch; missing={missing}, extra={extra}, wrong={wrong}")
    if outcome_counts != Counter({"passed": 154, "skipped": 6}):
        raise EvidenceError(f"Playwright outcomes do not reconcile: {dict(outcome_counts)}")
    if evidence.get("status") != "passed":
        raise EvidenceError(f"Playwright run status is {evidence.get('status')}")
    _validate_playwright_native_report(report, custom_records, config)


def validate_playwright_stress(evidence: Any, expected_identity: str, report: Any) -> None:
    config, tests = _validate_playwright_evidence_shape(evidence)
    if _count(config.get("workers"), "stress workers") != 5:
        raise EvidenceError("admin stress must use five workers")
    if _count(config.get("repeatEach"), "stress repeatEach") != 20:
        raise EvidenceError("admin stress must use repeat-each 20")
    if _count(config.get("retries"), "stress retries") != 0:
        raise EvidenceError("admin stress must disable retries")
    if len(tests) != 20:
        raise EvidenceError(f"admin stress produced {len(tests)} executions instead of 20")
    indexes: set[int] = set()
    custom_records: Counter[tuple[str, str, str, str, int]] = Counter()
    for item in tests:
        if item.get("identity") != expected_identity:
            raise EvidenceError("admin stress contains an unrelated test identity")
        if item.get("project") != "chromium" or item.get("outcome") != "passed":
            raise EvidenceError("admin stress contains a non-passing Chromium execution")
        if item.get("expectedStatus") != "passed":
            raise EvidenceError("admin stress contains an unexpected expected status")
        if _count(item.get("retry"), "admin stress retry") != 0:
            raise EvidenceError("admin stress used a retry")
        index = _count(item.get("repeatEachIndex"), "admin stress repeat index")
        if index in indexes:
            raise EvidenceError(f"duplicate admin stress repeat index: {index}")
        indexes.add(index)
        custom_records[(expected_identity, "chromium", "passed", "passed", 0)] += 1
    if indexes != set(range(20)):
        raise EvidenceError(f"admin stress repeat indexes do not cover 0..19: {sorted(indexes)}")
    if evidence.get("status") != "passed":
        raise EvidenceError("admin stress run did not pass")
    _validate_playwright_native_report(report, custom_records, config)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser()
    subparsers = parser.add_subparsers(dest="command", required=True)
    npm = subparsers.add_parser("npm-audit")
    npm.add_argument("--report", type=Path, required=True)
    npm.add_argument("--npm-exit-code", type=int, required=True)
    npm.add_argument("--threshold", choices=SEVERITIES, default="high")
    vitest = subparsers.add_parser("vitest")
    vitest.add_argument("--report", type=Path, required=True)
    vitest.add_argument("--manifest", type=Path, required=True)
    playwright = subparsers.add_parser("playwright")
    playwright.add_argument("--evidence", type=Path, required=True)
    playwright.add_argument("--report", type=Path, required=True)
    playwright.add_argument("--manifest", type=Path, required=True)
    files = subparsers.add_parser("playwright-files")
    files.add_argument("--manifest", type=Path, required=True)
    files.add_argument("--test-dir", type=Path, required=True)
    stress = subparsers.add_parser("playwright-stress")
    stress.add_argument("--evidence", type=Path, required=True)
    stress.add_argument("--report", type=Path, required=True)
    stress.add_argument("--identity", required=True)
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        if args.command == "npm-audit":
            validate_npm_audit(load_json(args.report), args.npm_exit_code, args.threshold)
        elif args.command == "vitest":
            validate_vitest(load_json(args.report), load_json(args.manifest))
        elif args.command == "playwright":
            validate_playwright(load_json(args.evidence), load_json(args.manifest), load_json(args.report))
        elif args.command == "playwright-files":
            validate_playwright_files(load_json(args.manifest), args.test_dir)
        elif args.command == "playwright-stress":
            validate_playwright_stress(load_json(args.evidence), args.identity, load_json(args.report))
    except EvidenceError as exc:
        print(f"frontend evidence validation failed: {exc}", file=sys.stderr)
        return 1
    print(f"validated {args.command} evidence")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
