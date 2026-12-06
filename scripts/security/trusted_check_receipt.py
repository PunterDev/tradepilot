#!/usr/bin/env python3
"""Validate a trusted scanner check and emit a run-bound publication receipt."""

from __future__ import annotations

import argparse
import json
import os
import re
from datetime import datetime, timezone
from pathlib import Path
from typing import Any


GIT_SHA = re.compile(r"^[0-9a-f]{40}$")
SHA256 = re.compile(r"^(?:sha256:)?([0-9a-f]{64})$")
EXTERNAL_ID = re.compile(
    r"^trusted-scan:([1-9][0-9]*):attempt:([1-9][0-9]*):head:([0-9a-f]{40})$"
)
RECEIPT_SCHEMA = "tradepilot.trusted-check-publication-receipt/v1"
PROVIDER_TIMESTAMP = re.compile(
    r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}"
    r"(?:\.[0-9]{1,6})?(?:Z|[+-][0-9]{2}:[0-9]{2})$"
)


class ReceiptError(ValueError):
    """Raised when provider evidence cannot produce a trusted receipt."""


def _mapping(value: Any, label: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise ReceiptError(f"{label} is invalid")
    return value


def _positive_int(value: Any, label: str) -> int:
    if not isinstance(value, int) or isinstance(value, bool) or value <= 0:
        raise ReceiptError(f"{label} is invalid")
    return value


def _positive_int_string(value: str, label: str) -> int:
    if not value.isascii() or not value.isdigit():
        raise ReceiptError(f"{label} is invalid")
    parsed = _positive_int(int(value), label)
    if str(parsed) != value:
        raise ReceiptError(f"{label} is invalid")
    return parsed


def _sha(value: str, label: str) -> str:
    if not GIT_SHA.fullmatch(value):
        raise ReceiptError(f"{label} is invalid")
    return value


def _digest(value: str, label: str) -> str:
    match = SHA256.fullmatch(value)
    if not match:
        raise ReceiptError(f"{label} is invalid")
    return "sha256:" + match.group(1)


def _load_json(path: Path, label: str) -> dict[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise ReceiptError(f"{label} is invalid") from error
    return _mapping(value, label)


def _expect(value: Any, expected: Any, label: str) -> None:
    if value != expected:
        raise ReceiptError(f"{label} does not match")


def _timestamp(value: Any, label: str) -> datetime:
    if not isinstance(value, str) or not PROVIDER_TIMESTAMP.fullmatch(value):
        raise ReceiptError(f"{label} is invalid")
    try:
        parsed = datetime.fromisoformat(value[:-1] + "+00:00" if value.endswith("Z") else value)
        if parsed.tzinfo is None or parsed.utcoffset() is None:
            raise ValueError("timestamp is missing timezone information")
        return parsed.astimezone(timezone.utc)
    except (OverflowError, ValueError) as error:
        raise ReceiptError(f"{label} is invalid") from error


def _validate_pr(
    pr: dict[str, Any], *, repository: str, repository_id: int, pull_request: int,
    head_sha: str, base_sha: str,
) -> None:
    _expect(pr.get("number"), pull_request, "pull request number")
    _expect(pr.get("state"), "open", "pull request state")
    head = _mapping(pr.get("head"), "pull request head")
    base = _mapping(pr.get("base"), "pull request base")
    head_repo = _mapping(head.get("repo"), "pull request head repository")
    base_repo = _mapping(base.get("repo"), "pull request base repository")
    _expect(head.get("sha"), head_sha, "pull request head")
    _expect(base.get("sha"), base_sha, "pull request base")
    _expect(base.get("ref"), "master", "pull request base ref")
    for label, repo in (("head", head_repo), ("base", base_repo)):
        _expect(repo.get("full_name"), repository, f"pull request {label} repository")
        _expect(repo.get("id"), repository_id, f"pull request {label} repository id")


def _allowed_details_urls(repository: str, run_id: int, check_id: int) -> set[str]:
    return {
        f"https://github.com/{repository}/actions/runs/{run_id}",
        f"https://github.com/{repository}/runs/{check_id}",
    }


def _validate_check(
    check: dict[str, Any], *, repository: str, pull_request: int, head_sha: str,
    run_id: int, check_name: str, app_id: int, app_slug: str,
    external_id: str, conclusion: str,
) -> dict[str, Any]:
    check_id = _positive_int(check.get("id"), "provider check id")
    _expect(
        check.get("url"),
        f"https://api.github.com/repos/{repository}/check-runs/{check_id}",
        "provider check API URL",
    )
    _expect(check.get("name"), check_name, "provider check name")
    _expect(check.get("head_sha"), head_sha, "provider check head")
    _expect(check.get("external_id"), external_id, "provider check external id")
    _expect(check.get("status"), "completed", "provider check status")
    _expect(check.get("conclusion"), conclusion, "provider check conclusion")
    app = _mapping(check.get("app"), "provider check app")
    _expect(app.get("id"), app_id, "provider check app id")
    _expect(app.get("slug"), app_slug, "provider check app slug")
    suite_id = _positive_int(
        _mapping(check.get("check_suite"), "provider check suite").get("id"),
        "provider check suite id",
    )
    details_url = check.get("details_url")
    if details_url not in _allowed_details_urls(repository, run_id, check_id):
        raise ReceiptError("provider check details URL is invalid")
    pull_requests = check.get("pull_requests")
    if not isinstance(pull_requests, list) or len(pull_requests) != 1:
        raise ReceiptError("provider check pull request association is invalid")
    check_pr = _mapping(pull_requests[0], "provider check pull request")
    _expect(check_pr.get("number"), pull_request, "provider check pull request number")
    _expect(
        _mapping(check_pr.get("head"), "provider check pull request head").get("sha"),
        head_sha,
        "provider check pull request head",
    )
    output = _mapping(check.get("output"), "provider check output")
    _expect(output.get("title"), "Trusted Dependency-Check", "provider check title")
    _expect(
        output.get("summary"),
        f"Credential-free scan result: {conclusion}",
        "provider check summary",
    )
    started_at = _timestamp(check.get("started_at"), "provider check started_at")
    completed_at = _timestamp(check.get("completed_at"), "provider check completed_at")
    if completed_at < started_at:
        raise ReceiptError("provider check timestamps are invalid")
    return {
        "id": check_id,
        "suiteId": suite_id,
        "detailsUrl": details_url,
        "startedAt": started_at.isoformat().replace("+00:00", "Z"),
        "completedAt": completed_at.isoformat().replace("+00:00", "Z"),
    }


def build_receipt(
    *, creation: dict[str, Any], readback: dict[str, Any], pr: dict[str, Any],
    repository: str, repository_id: int, pull_request: int, workflow_path: str,
    workflow_source_sha: str, workflow_sha256: str, run_id: int, run_attempt: int,
    event_name: str, publication_job: str, helper_sha256: str, head_sha: str,
    check_name: str, app_id: int, app_slug: str, external_id: str,
    conclusion: str, report_artifact_id: int, report_artifact_name: str,
    report_artifact_digest: str, helper_artifact_id: int,
    helper_artifact_name: str, helper_artifact_digest: str,
) -> dict[str, Any]:
    if repository != "PunterDev/tradepilot" or repository_id != 1228343814:
        raise ReceiptError("repository identity is invalid")
    if workflow_path != ".github/workflows/trusted-pr-dependency-check.yml":
        raise ReceiptError("protected workflow identity is invalid")
    source_sha = _sha(workflow_source_sha, "workflow source SHA")
    head = _sha(head_sha, "scanner head SHA")
    workflow_digest = _digest(workflow_sha256, "workflow digest")
    helper_digest = _digest(helper_sha256, "helper digest")
    run = _positive_int(run_id, "workflow run id")
    attempt = _positive_int(run_attempt, "workflow run attempt")
    if event_name not in {"pull_request_target", "workflow_dispatch"}:
        raise ReceiptError("workflow event is invalid")
    if publication_job != "publish-commit-specific-check":
        raise ReceiptError("publication job identity is invalid")
    if conclusion not in {"success", "failure", "cancelled"}:
        raise ReceiptError("check conclusion is invalid")
    expected_external_id = f"trusted-scan:{run}:attempt:{attempt}:head:{head}"
    if external_id != expected_external_id or not EXTERNAL_ID.fullmatch(external_id):
        raise ReceiptError("external id is invalid")
    expected_helper_name = f"trusted-check-publication-helper-{run}-{attempt}"
    if helper_artifact_name != expected_helper_name:
        raise ReceiptError("helper artifact name is invalid")
    if report_artifact_name != "trusted-dependency-check-report":
        raise ReceiptError("scanner report artifact name is invalid")
    _validate_pr(
        pr, repository=repository, repository_id=repository_id,
        pull_request=pull_request, head_sha=head, base_sha=source_sha,
    )
    created = _validate_check(
        creation, repository=repository, pull_request=pull_request, head_sha=head,
        run_id=run, check_name=check_name, app_id=app_id, app_slug=app_slug,
        external_id=external_id, conclusion=conclusion,
    )
    observed = _validate_check(
        readback, repository=repository, pull_request=pull_request, head_sha=head,
        run_id=run, check_name=check_name, app_id=app_id, app_slug=app_slug,
        external_id=external_id, conclusion=conclusion,
    )
    if created["id"] != observed["id"] or created["suiteId"] != observed["suiteId"]:
        raise ReceiptError("provider check response and readback contradict each other")

    return {
        "schema": RECEIPT_SCHEMA,
        "repository": {"fullName": repository, "id": repository_id},
        "protectedWorkflow": {
            "path": workflow_path,
            "sourceRevision": source_sha,
            "sha256": workflow_digest,
        },
        "workflowRun": {"id": run, "attempt": attempt, "event": event_name},
        "publicationJob": {
            "name": publication_job,
            "helperSha256": helper_digest,
            "helperArtifact": {
                "id": _positive_int(helper_artifact_id, "helper artifact id"),
                "name": helper_artifact_name,
                "digest": _digest(helper_artifact_digest, "helper artifact digest"),
            },
        },
        "pullRequest": {
            "number": pull_request,
            "baseRef": "master",
            "baseSha": source_sha,
            "headSha": head,
        },
        "providerCheck": {
            "id": observed["id"],
            "suiteId": observed["suiteId"],
            "name": check_name,
            "app": {"id": app_id, "slug": app_slug},
            "externalId": external_id,
            "status": "completed",
            "conclusion": conclusion,
            "detailsUrl": observed["detailsUrl"],
            "startedAt": observed["startedAt"],
            "completedAt": observed["completedAt"],
        },
        "scannerReportArtifact": {
            "id": _positive_int(report_artifact_id, "scanner report artifact id"),
            "name": report_artifact_name,
            "digest": _digest(report_artifact_digest, "scanner report artifact digest"),
            "runId": run,
            "runAttempt": attempt,
        },
        "publicationReceipt": {
            "artifactName": f"trusted-check-publication-receipt-{run}-{attempt}",
        },
    }


def _canonical(receipt: dict[str, Any]) -> bytes:
    return (json.dumps(receipt, sort_keys=True, separators=(",", ":")) + "\n").encode()


def write_receipt(path: Path, receipt: dict[str, Any]) -> None:
    data = _canonical(receipt)
    try:
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, "wb") as output:
            output.write(data)
        validate_receipt_file(path, receipt)
    except ReceiptError:
        raise
    except OSError as error:
        raise ReceiptError("publication receipt could not be created") from error


def validate_receipt_file(path: Path, receipt: dict[str, Any]) -> None:
    try:
        observed = path.read_bytes()
    except OSError as error:
        raise ReceiptError("publication receipt could not be read") from error
    if observed != _canonical(receipt):
        raise ReceiptError("publication receipt changed after creation")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--creation-response", type=Path, required=True)
    parser.add_argument("--readback-response", type=Path, required=True)
    parser.add_argument("--pull-request-metadata", type=Path, required=True)
    parser.add_argument("--receipt", type=Path, required=True)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--repository-id", type=int, required=True)
    parser.add_argument("--pull-request", type=int, required=True)
    parser.add_argument("--workflow-path", required=True)
    parser.add_argument("--workflow-source-sha", required=True)
    parser.add_argument("--workflow-sha256", required=True)
    parser.add_argument("--run-id", type=int, required=True)
    parser.add_argument("--run-attempt", type=int, required=True)
    parser.add_argument("--event-name", required=True)
    parser.add_argument("--publication-job", required=True)
    parser.add_argument("--helper-sha256", required=True)
    parser.add_argument("--head-sha", required=True)
    parser.add_argument("--check-name", required=True)
    parser.add_argument("--app-id", type=int, required=True)
    parser.add_argument("--app-slug", required=True)
    parser.add_argument("--external-id", required=True)
    parser.add_argument("--conclusion", required=True)
    parser.add_argument("--report-artifact-id", required=True)
    parser.add_argument("--report-artifact-name", required=True)
    parser.add_argument("--report-artifact-digest", required=True)
    parser.add_argument("--helper-artifact-id", required=True)
    parser.add_argument("--helper-artifact-name", required=True)
    parser.add_argument("--helper-artifact-digest", required=True)
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    try:
        receipt = build_receipt(
            creation=_load_json(args.creation_response, "check creation response"),
            readback=_load_json(args.readback_response, "check provider readback"),
            pr=_load_json(args.pull_request_metadata, "pull request metadata"),
            repository=args.repository,
            repository_id=args.repository_id,
            pull_request=args.pull_request,
            workflow_path=args.workflow_path,
            workflow_source_sha=args.workflow_source_sha,
            workflow_sha256=args.workflow_sha256,
            run_id=args.run_id,
            run_attempt=args.run_attempt,
            event_name=args.event_name,
            publication_job=args.publication_job,
            helper_sha256=args.helper_sha256,
            head_sha=args.head_sha,
            check_name=args.check_name,
            app_id=args.app_id,
            app_slug=args.app_slug,
            external_id=args.external_id,
            conclusion=args.conclusion,
            report_artifact_id=_positive_int_string(args.report_artifact_id, "scanner report artifact id"),
            report_artifact_name=args.report_artifact_name,
            report_artifact_digest=args.report_artifact_digest,
            helper_artifact_id=_positive_int_string(args.helper_artifact_id, "helper artifact id"),
            helper_artifact_name=args.helper_artifact_name,
            helper_artifact_digest=args.helper_artifact_digest,
        )
        write_receipt(args.receipt, receipt)
    except ReceiptError as error:
        raise SystemExit(f"TRUSTED_CHECK_RECEIPT=REJECTED:{error}") from error
    print(f"TRUSTED_CHECK_RECEIPT=CREATED:{args.receipt}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
