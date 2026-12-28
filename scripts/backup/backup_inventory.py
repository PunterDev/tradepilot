#!/usr/bin/env python3
"""Validate complete encrypted backup sets and report retention ages without deletion.

The public metadata is a commit marker. This module proves metadata-level
completeness and encrypted-object binding; it cannot decrypt either object and
does not claim restore validity.
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import os
import re
import resource
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
from dataclasses import dataclass
from pathlib import Path


ARCHIVE_RE = re.compile(r"^tradepilot-postgres-([0-9]{8}T[0-9]{6}Z)\.dump\.age$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
CREATED_RE = re.compile(r"^[0-9]{8}T[0-9]{6}Z$")
PROTECTED_HISTORICAL_PREFIX = "20261102T"
PROVIDER_CLOCK_TOLERANCE = dt.timedelta(minutes=5)
RETENTION_DAYS = 30
MAX_METADATA_BYTES = 16 * 1024
MAX_ENCRYPTED_ARCHIVE_BYTES = 6 * 1024 * 1024 * 1024
MAX_ENCRYPTED_MANIFEST_BYTES = 64 * 1024 * 1024
MIN_FREE_DISK_RESERVE_BYTES = 2 * 1024 * 1024 * 1024
HASH_CHUNK_BYTES = 1024 * 1024
MAX_PROVIDER_JSON_BYTES = 4 * 1024 * 1024
MAX_PROVIDER_STDERR_BYTES = 64 * 1024
PROVIDER_STREAM_CHUNK_BYTES = 64 * 1024
MAX_INVENTORY_OBJECTS = 1000
AWS_CONNECT_TIMEOUT_SECONDS = 10
AWS_READ_TIMEOUT_SECONDS = 120
PROVIDER_COMMAND_TIMEOUT_SECONDS = 135
DOWNLOAD_TIMEOUT_SECONDS = 300
OVERALL_DEADLINE_SECONDS = 480
TOP_LEVEL_METADATA_FIELDS = frozenset(
    {
        "artifact",
        "createdAtUtc",
        "postgresServerVersionNum",
        "archiveFormat",
        "archiveTocEntries",
        "encryption",
        "encryptedSha256",
        "encryptedBytes",
        "completenessManifest",
    }
)
MANIFEST_METADATA_FIELDS = frozenset({"artifact", "encryption", "encryptedSha256", "encryptedBytes"})


class Deadline:
    def __init__(self, seconds: int = OVERALL_DEADLINE_SECONDS) -> None:
        self.expires = time.monotonic() + seconds

    def remaining(self, maximum: int) -> float:
        remaining = self.expires - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("overall backup verification deadline exceeded")
        return min(float(maximum), remaining)


def utc_now() -> dt.datetime:
    return dt.datetime.now(dt.timezone.utc)


def parse_provider_time(value: object) -> dt.datetime:
    if not isinstance(value, str) or not value:
        raise ValueError("provider timestamp is missing")
    parsed = dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.tzinfo is None:
        raise ValueError("provider timestamp is not timezone-qualified")
    return parsed.astimezone(dt.timezone.utc)


def parse_created(value: object) -> dt.datetime:
    if not isinstance(value, str) or not CREATED_RE.fullmatch(value):
        raise ValueError("createdAtUtc must use YYYYMMDDTHHMMSSZ")
    parsed = dt.datetime.strptime(value, "%Y%m%dT%H%M%SZ").replace(tzinfo=dt.timezone.utc)
    if parsed.strftime("%Y%m%dT%H%M%SZ") != value:
        raise ValueError("noncanonical backup timestamp")
    return parsed


def require_positive_int(value: object, field: str) -> int:
    if not isinstance(value, int) or isinstance(value, bool) or value <= 0:
        raise ValueError(f"{field} must be a positive integer")
    return value


def require_sha256(value: object, field: str) -> str:
    if not isinstance(value, str) or not SHA256_RE.fullmatch(value):
        raise ValueError(f"{field} must be a lowercase SHA-256 value")
    return value


def reject_duplicate_keys(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"metadata contains duplicate key: {key}")
        result[key] = value
    return result


def parse_json_bytes(value: bytes, description: str) -> dict:
    try:
        parsed = json.loads(
            value.decode("utf-8"),
            object_pairs_hook=reject_duplicate_keys,
            parse_constant=lambda constant: (_ for _ in ()).throw(
                ValueError(f"invalid JSON constant: {constant}")
            ),
        )
    except (UnicodeError, json.JSONDecodeError, ValueError) as error:
        raise ValueError(f"{description} is malformed") from error
    if not isinstance(parsed, dict):
        raise ValueError(f"{description} must be a JSON object")
    return parsed


def validate_metadata_schema(
    metadata: object, basename: str, manifest_basename: str
) -> tuple[int, str, int, str]:
    if not isinstance(metadata, dict) or "__invalid__" in metadata:
        raise ValueError("metadata document is invalid or truncated")
    if set(metadata) != TOP_LEVEL_METADATA_FIELDS:
        raise ValueError("metadata document has missing or unknown top-level fields")
    if metadata.get("artifact") != basename:
        raise ValueError("metadata backup identity does not match its object key")
    version = require_positive_int(metadata.get("postgresServerVersionNum"), "postgresServerVersionNum")
    if not 170000 <= version < 180000:
        raise ValueError("postgresServerVersionNum must identify PostgreSQL 17")
    require_positive_int(metadata.get("archiveTocEntries"), "archiveTocEntries")
    archive_size = require_positive_int(metadata.get("encryptedBytes"), "encryptedBytes")
    if archive_size > MAX_ENCRYPTED_ARCHIVE_BYTES:
        raise ValueError("encrypted archive exceeds the supported verification limit")
    archive_sha = require_sha256(metadata.get("encryptedSha256"), "encryptedSha256")
    if metadata.get("archiveFormat") != "pg_dump custom":
        raise ValueError("metadata archiveFormat is unsupported")
    if metadata.get("encryption") != "age asymmetric recipient encryption":
        raise ValueError("metadata encryption contract is unsupported")
    manifest_data = metadata.get("completenessManifest")
    if not isinstance(manifest_data, dict) or set(manifest_data) != MANIFEST_METADATA_FIELDS:
        raise ValueError("metadata completenessManifest has missing or unknown fields")
    if manifest_data.get("artifact") != manifest_basename:
        raise ValueError("metadata completeness-manifest identity does not match")
    if manifest_data.get("encryption") != "age asymmetric recipient encryption":
        raise ValueError("completeness-manifest encryption contract is unsupported")
    manifest_size = require_positive_int(
        manifest_data.get("encryptedBytes"), "completenessManifest.encryptedBytes"
    )
    if manifest_size > MAX_ENCRYPTED_MANIFEST_BYTES:
        raise ValueError("encrypted completeness manifest exceeds the supported verification limit")
    manifest_sha = require_sha256(
        manifest_data.get("encryptedSha256"), "completenessManifest.encryptedSha256"
    )
    return archive_size, archive_sha, manifest_size, manifest_sha


def streaming_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while chunk := source.read(HASH_CHUNK_BYTES):
            digest.update(chunk)
    return digest.hexdigest()


def protected_historical_key(key: str) -> bool:
    return key.rsplit("/", 1)[-1].startswith(
        f"tradepilot-postgres-{PROTECTED_HISTORICAL_PREFIX}"
    )


def aws_command(args: argparse.Namespace, *parts: str) -> list[str]:
    command = [
        "aws",
        "--cli-connect-timeout",
        str(AWS_CONNECT_TIMEOUT_SECONDS),
        "--cli-read-timeout",
        str(AWS_READ_TIMEOUT_SECONDS),
    ]
    if args.endpoint_url:
        command.extend(["--endpoint-url", args.endpoint_url])
    command.extend(["--region", args.region, *parts])
    return command


def provider_environment() -> dict[str, str]:
    environment = os.environ.copy()
    environment["AWS_EC2_METADATA_DISABLED"] = "true"
    environment["AWS_RETRY_MODE"] = "standard"
    environment["AWS_MAX_ATTEMPTS"] = "3"
    return environment


def drain_bounded_stream(
    stream: object,
    destination: bytearray,
    maximum: int,
    stream_name: str,
    violation: list[str],
    violation_event: threading.Event,
) -> None:
    try:
        while True:
            chunk = stream.read(PROVIDER_STREAM_CHUNK_BYTES)  # type: ignore[attr-defined]
            if not chunk:
                return
            remaining = maximum - len(destination)
            if len(chunk) > remaining:
                if remaining > 0:
                    destination.extend(chunk[:remaining])
                violation.append(stream_name)
                violation_event.set()
                return
            destination.extend(chunk)
    except (OSError, ValueError):
        violation.append(f"{stream_name}-read")
        violation_event.set()


def close_process_streams(process: subprocess.Popen) -> None:
    for stream in (process.stdout, process.stderr):
        if stream is not None:
            try:
                stream.close()
            except OSError:
                pass


def run_json(command: list[str], deadline: Deadline) -> dict:
    command_expires = time.monotonic() + deadline.remaining(PROVIDER_COMMAND_TIMEOUT_SECONDS)
    process = subprocess.Popen(
        command,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        env=provider_environment(),
        start_new_session=True,
    )
    assert process.stdout is not None and process.stderr is not None
    stdout = bytearray()
    stderr = bytearray()
    violation: list[str] = []
    violation_event = threading.Event()
    drains = (
        threading.Thread(
            target=drain_bounded_stream,
            args=(process.stdout, stdout, MAX_PROVIDER_JSON_BYTES, "stdout", violation, violation_event),
        ),
        threading.Thread(
            target=drain_bounded_stream,
            args=(process.stderr, stderr, MAX_PROVIDER_STDERR_BYTES, "stderr", violation, violation_event),
        ),
    )
    for drain in drains:
        drain.start()
    try:
        while process.poll() is None:
            if violation_event.is_set():
                raise RuntimeError(f"provider {violation[0]} exceeds the supported limit")
            if time.monotonic() >= command_expires:
                raise RuntimeError("provider command timed out")
            time.sleep(0.01)
        for drain in drains:
            drain.join(timeout=1)
        if any(drain.is_alive() for drain in drains):
            raise RuntimeError("provider output stream did not close")
        if violation:
            raise RuntimeError(f"provider {violation[0]} exceeds the supported limit")
        if process.returncode != 0:
            raise RuntimeError(f"provider command failed with exit status {process.returncode}")
    except BaseException:
        stop_process(process)
        for drain in drains:
            drain.join(timeout=1)
        close_process_streams(process)
        raise
    close_process_streams(process)
    try:
        return parse_json_bytes(stdout, "provider response")
    except ValueError as error:
        raise RuntimeError("provider returned invalid JSON") from error


def validate_provider_size(key: str, item: dict, head: dict, maximum: int) -> int:
    listed_size = item.get("Size")
    head_size = head.get("ContentLength")
    if (
        not isinstance(listed_size, int)
        or listed_size < 0
        or not isinstance(head_size, int)
        or head_size < 0
    ):
        raise RuntimeError(f"provider size metadata is invalid for {key}")
    if listed_size != head_size:
        raise RuntimeError(f"provider size metadata disagrees for {key}")
    if head_size > maximum:
        raise RuntimeError(f"provider object exceeds the supported size limit: {key}")
    return head_size


def stop_process(process: subprocess.Popen[str]) -> None:
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        pass
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait()
    close_process_streams(process)


def bounded_download(
    command: list[str],
    destination: Path,
    expected_size: int,
    maximum: int,
    deadline: Deadline,
) -> None:
    if expected_size > maximum:
        raise RuntimeError("provider object exceeds the supported size limit")
    free = shutil.disk_usage(destination.parent).free
    if free < expected_size + MIN_FREE_DISK_RESERVE_BYTES:
        raise RuntimeError("insufficient temporary disk for bounded backup verification")
    destination.touch(mode=0o600, exist_ok=False)
    os.chmod(destination, 0o600)

    def limit_child_file_size() -> None:
        # The AWS process writes the response file. RLIMIT_FSIZE enforces the
        # provider-declared bound in the kernel even if polling is delayed.
        resource.setrlimit(resource.RLIMIT_FSIZE, (expected_size, expected_size))

    process = subprocess.Popen(
        command,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        env=provider_environment(),
        start_new_session=True,
        preexec_fn=limit_child_file_size,
    )
    transfer_expires = min(deadline.expires, time.monotonic() + DOWNLOAD_TIMEOUT_SECONDS)
    try:
        while process.poll() is None:
            actual_size = destination.stat().st_size
            if actual_size > expected_size or actual_size > maximum:
                raise RuntimeError("download exceeded its declared or supported size")
            if time.monotonic() > transfer_expires:
                raise RuntimeError("provider download timed out")
            time.sleep(0.05)
        stdout, stderr = process.communicate(timeout=5)
        if process.returncode != 0:
            raise RuntimeError(stderr.strip() or stdout.strip() or "provider download failed")
        actual_size = destination.stat().st_size
        if actual_size != expected_size:
            raise RuntimeError("downloaded object size does not match provider metadata")
    except BaseException:
        stop_process(process)
        destination.unlink(missing_ok=True)
        raise


def collect_evidence(args: argparse.Namespace) -> dict:
    deadline = Deadline()
    listing = run_json(
        aws_command(
            args,
            "s3api",
            "list-objects-v2",
            "--bucket",
            args.bucket,
            "--prefix",
            f"{args.prefix}/",
            "--max-keys",
            str(MAX_INVENTORY_OBJECTS),
            "--no-paginate",
            "--output",
            "json",
        ),
        deadline,
    )
    if args.mode == "retention":
        validate_listing(listing, args.bucket, f"{args.prefix}/")
    if listing.get("IsTruncated") is True:
        raise RuntimeError("provider listing is truncated; complete inventory is unavailable")
    contents = listing.get("Contents", [])
    if not isinstance(contents, list):
        raise RuntimeError("provider listing has no valid Contents array")
    if len(contents) > MAX_INVENTORY_OBJECTS:
        raise RuntimeError("provider inventory exceeds the supported object limit")

    evidence: dict[str, object] = {
        "Contents": contents,
        "Heads": {},
        "MetadataBodies": {},
        "RequiredActualSha256": [],
    }
    if args.mode == "retention":
        # Preserve the listing fields for the same checks on collected and offline evidence.
        evidence.update({k: listing[k] for k in ("Name", "Prefix", "IsTruncated", "KeyCount")})
    heads: dict[str, object] = evidence["Heads"]  # type: ignore[assignment]
    bodies: dict[str, object] = evidence["MetadataBodies"]  # type: ignore[assignment]
    for item in contents:
        if not isinstance(item, dict) or not isinstance(item.get("Key"), str):
            raise RuntimeError("provider listing contains an invalid object record")
        key = item["Key"]
        basename = key.rsplit("/", 1)[-1]
        if args.mode == "retention" and not basename.startswith("tradepilot-postgres-"):
            continue
        if not (
            ARCHIVE_RE.fullmatch(basename)
            or basename.endswith(".dump.age.metadata.json")
            or basename.endswith(".dump.age.completeness.json.age")
        ):
            continue
        heads[key] = run_json(
            aws_command(
                args,
                "s3api",
                "head-object",
                "--bucket",
                args.bucket,
                "--key",
                key,
                "--output",
                "json",
            ),
            deadline,
        )
        if basename.endswith(".dump.age.metadata.json"):
            head = heads[key]
            if not isinstance(head, dict):
                raise RuntimeError("metadata provider response is invalid")
            try:
                metadata_size = validate_provider_size(key, item, head, MAX_METADATA_BYTES)
            except RuntimeError as error:
                if protected_historical_key(key):
                    bodies[key] = {"__invalid__": str(error)}
                    continue
                raise
            with tempfile.TemporaryDirectory(prefix="tradepilot-backup-metadata-") as directory:
                destination = Path(directory) / "metadata.json"
                command = aws_command(
                    args,
                    "s3api",
                    "get-object",
                    "--bucket",
                    args.bucket,
                    "--key",
                    key,
                    str(destination),
                )
                try:
                    bounded_download(command, destination, metadata_size, MAX_METADATA_BYTES, deadline)
                    actual = destination.read_bytes()
                    if len(actual) != metadata_size or len(actual) > MAX_METADATA_BYTES:
                        raise ValueError("metadata downloaded size is invalid")
                    bodies[key] = parse_json_bytes(actual, "metadata document")
                    if args.mode == "retention":
                        head["ActualSha256"] = hashlib.sha256(actual).hexdigest()
                except (OSError, ValueError, RuntimeError) as error:
                    bodies[key] = {"__invalid__": str(error)}

    # Freshness downloads the newest encrypted pair and verifies its bytes.
    # Retention additionally verifies the newest two identities it protects.
    identities = sorted(
        {
            key[: -len(key.rsplit("/", 1)[-1])] + ARCHIVE_RE.fullmatch(
                key.rsplit("/", 1)[-1].removesuffix(".metadata.json").removesuffix(".completeness.json.age")
            ).group(0)
            for key in (item["Key"] for item in contents if isinstance(item, dict) and isinstance(item.get("Key"), str))
            if ARCHIVE_RE.fullmatch(
                key.rsplit("/", 1)[-1].removesuffix(".metadata.json").removesuffix(".completeness.json.age")
            )
        }
    )
    listed_keys = {item["Key"] for item in contents if isinstance(item, dict) and isinstance(item.get("Key"), str)}
    committed_identities = [
        archive for archive in identities if f"{archive}.metadata.json" in listed_keys
    ]
    selected = committed_identities[-(2 if args.mode == "retention" else 1) :]
    required_actual: list[str] = evidence["RequiredActualSha256"]  # type: ignore[assignment]
    for archive in selected:
        # Metadata is the commit marker. Selection deliberately ignores normal
        # metadata-last uploads and verifies the newest committed recovery set.
        for key in (archive, f"{archive}.completeness.json.age"):
            if key not in listed_keys:
                continue
            with tempfile.TemporaryDirectory(prefix="tradepilot-backup-integrity-") as directory:
                destination = Path(directory) / "encrypted-object"
                command = aws_command(
                    args,
                    "s3api",
                    "get-object",
                    "--bucket",
                    args.bucket,
                    "--key",
                    key,
                    str(destination),
                )
                head = heads.get(key)
                if not isinstance(head, dict):
                    raise RuntimeError("encrypted-object provider metadata is missing")
                item = next(candidate for candidate in contents if candidate.get("Key") == key)
                maximum = (
                    MAX_ENCRYPTED_MANIFEST_BYTES
                    if key.endswith(".completeness.json.age")
                    else MAX_ENCRYPTED_ARCHIVE_BYTES
                )
                expected_size = validate_provider_size(key, item, head, maximum)
                bounded_download(command, destination, expected_size, maximum, deadline)
                head["ActualSha256"] = streaming_sha256(destination)
                required_actual.append(key)
    return evidence


def verified_download(args: argparse.Namespace) -> None:
    deadline = Deadline()
    object_key = args.object_key
    basename = object_key.rsplit("/", 1)[-1]
    if not ARCHIVE_RE.fullmatch(basename):
        raise ValueError("object key is not a supported backup identity")
    destination_dir = Path(args.destination_dir)
    destination_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    if not destination_dir.is_dir():
        raise ValueError("verified download destination is not a directory")
    os.chmod(destination_dir, 0o700)

    manifest_key = f"{object_key}.completeness.json.age"
    metadata_key = f"{object_key}.metadata.json"
    keys = (object_key, manifest_key, metadata_key)
    heads: dict[str, dict] = {}
    for key in keys:
        head = run_json(
            aws_command(
                args,
                "s3api",
                "head-object",
                "--bucket",
                args.bucket,
                "--key",
                key,
                "--output",
                "json",
            ),
            deadline,
        )
        heads[key] = head

    metadata_size = heads[metadata_key].get("ContentLength")
    if not isinstance(metadata_size, int) or metadata_size <= 0 or metadata_size > MAX_METADATA_BYTES:
        raise ValueError("metadata object size is invalid or exceeds the supported limit")
    metadata_path = destination_dir / metadata_key.rsplit("/", 1)[-1]
    prospective_paths = [
        metadata_path,
        destination_dir / basename,
        destination_dir / manifest_key.rsplit("/", 1)[-1],
    ]
    if any(path.exists() for path in prospective_paths):
        raise ValueError("verified download destination already contains a backup companion")
    created_paths: list[Path] = []
    try:
        created_paths.append(metadata_path)
        bounded_download(
            aws_command(
                args,
                "s3api",
                "get-object",
                "--bucket",
                args.bucket,
                "--key",
                metadata_key,
                str(metadata_path),
            ),
            metadata_path,
            metadata_size,
            MAX_METADATA_BYTES,
            deadline,
        )
        metadata_bytes = metadata_path.read_bytes()
        if len(metadata_bytes) != metadata_size:
            raise ValueError("downloaded metadata length changed during transfer")
        metadata = parse_json_bytes(metadata_bytes, "metadata document")
        archive_size, archive_sha, manifest_size, manifest_sha = validate_metadata_schema(
            metadata, basename, manifest_key.rsplit("/", 1)[-1]
        )
        if parse_created(metadata.get("createdAtUtc")) != parse_created(ARCHIVE_RE.fullmatch(basename).group(1)):
            raise ValueError("metadata creation timestamp does not match its backup identity")

        specifications = (
            (object_key, archive_size, archive_sha, MAX_ENCRYPTED_ARCHIVE_BYTES),
            (manifest_key, manifest_size, manifest_sha, MAX_ENCRYPTED_MANIFEST_BYTES),
        )
        for key, expected_size, expected_sha, maximum in specifications:
            head = heads[key]
            head_size = head.get("ContentLength")
            if not isinstance(head_size, int) or head_size != expected_size:
                raise ValueError(f"provider size does not match metadata for {key}")
            provider_metadata = head.get("Metadata")
            if not isinstance(provider_metadata, dict) or provider_metadata.get("sha256") != expected_sha:
                raise ValueError(f"provider SHA-256 metadata does not match for {key}")
            destination = destination_dir / key.rsplit("/", 1)[-1]
            created_paths.append(destination)
            bounded_download(
                aws_command(
                    args,
                    "s3api",
                    "get-object",
                    "--bucket",
                    args.bucket,
                    "--key",
                    key,
                    str(destination),
                ),
                destination,
                expected_size,
                maximum,
                deadline,
            )
            if streaming_sha256(destination) != expected_sha:
                raise ValueError(f"downloaded object SHA-256 does not match for {key}")
        print(json.dumps({"archive": basename, "manifest": manifest_key.rsplit("/", 1)[-1], "metadata": metadata_key.rsplit("/", 1)[-1]}, sort_keys=True))
    except BaseException:
        for path in created_paths:
            path.unlink(missing_ok=True)
        raise


def validate_local_upload(args: argparse.Namespace) -> None:
    archive_path = Path(args.archive)
    manifest_path = Path(args.manifest)
    metadata_path = Path(args.metadata)
    for path, description in (
        (archive_path, "encrypted archive"),
        (manifest_path, "encrypted completeness manifest"),
        (metadata_path, "metadata"),
    ):
        if path.is_symlink() or not path.is_file():
            raise ValueError(f"{description} must be a regular non-symlink file")

    archive_size = archive_path.stat().st_size
    manifest_size = manifest_path.stat().st_size
    metadata_size = metadata_path.stat().st_size
    if archive_size <= 0 or archive_size > MAX_ENCRYPTED_ARCHIVE_BYTES:
        raise ValueError("encrypted archive size is invalid or exceeds the supported limit")
    if manifest_size <= 0 or manifest_size > MAX_ENCRYPTED_MANIFEST_BYTES:
        raise ValueError("encrypted completeness manifest size is invalid or exceeds the supported limit")
    if metadata_size <= 0 or metadata_size > MAX_METADATA_BYTES:
        raise ValueError("metadata size is invalid or exceeds the supported limit")

    archive_match = ARCHIVE_RE.fullmatch(archive_path.name)
    if archive_match is None:
        raise ValueError("encrypted archive name is not a supported backup identity")
    metadata_bytes = metadata_path.read_bytes()
    if len(metadata_bytes) != metadata_size:
        raise ValueError("metadata size changed during local validation")
    metadata = parse_json_bytes(metadata_bytes, "metadata document")
    expected_archive_size, archive_sha, expected_manifest_size, manifest_sha = validate_metadata_schema(
        metadata,
        archive_path.name,
        manifest_path.name,
    )
    if parse_created(metadata.get("createdAtUtc")) != parse_created(archive_match.group(1)):
        raise ValueError("metadata creation timestamp does not match its backup identity")
    if archive_size != expected_archive_size or manifest_size != expected_manifest_size:
        raise ValueError("local companion size does not match metadata")
    if streaming_sha256(archive_path) != archive_sha:
        raise ValueError("local encrypted archive SHA-256 does not match metadata")
    if streaming_sha256(manifest_path) != manifest_sha:
        raise ValueError("local encrypted completeness manifest SHA-256 does not match metadata")


@dataclass(frozen=True)
class BackupSet:
    archive: str
    manifest: str
    metadata: str
    created: dt.datetime
    valid: bool
    error: str | None
    present: frozenset[str]
    latest_modified: dt.datetime | None


def content_map(evidence: dict) -> dict[str, dict]:
    contents = evidence.get("Contents")
    if not isinstance(contents, list):
        raise ValueError("inventory Contents is missing")
    result: dict[str, dict] = {}
    for item in contents:
        if not isinstance(item, dict) or not isinstance(item.get("Key"), str):
            raise ValueError("inventory contains an invalid object")
        key = item["Key"]
        if key in result:
            raise ValueError(f"inventory contains duplicate key: {key}")
        result[key] = item
    return result


def validate_head(
    key: str,
    item: dict,
    head: object,
    expected_size: int | None,
    expected_sha: str | None,
    require_actual: bool,
) -> None:
    if not isinstance(head, dict):
        raise ValueError(f"provider metadata is missing for {key}")
    listed_size = item.get("Size")
    head_size = head.get("ContentLength")
    if not isinstance(listed_size, int) or listed_size < 0 or not isinstance(head_size, int) or head_size < 0:
        raise ValueError(f"provider size metadata is invalid for {key}")
    if listed_size != head_size:
        raise ValueError(f"provider size metadata disagrees for {key}")
    if expected_size is not None and head_size != expected_size:
        raise ValueError(f"expected object size does not match for {key}")
    if expected_sha is not None:
        provider_metadata = head.get("Metadata")
        if not isinstance(provider_metadata, dict) or provider_metadata.get("sha256") != expected_sha:
            raise ValueError(f"provider SHA-256 metadata does not match for {key}")
        if require_actual and head.get("ActualSha256") != expected_sha:
            raise ValueError(f"downloaded object SHA-256 does not match for {key}")


def evaluate(evidence: dict, now: dt.datetime) -> list[BackupSet]:
    objects = content_map(evidence)
    heads = evidence.get("Heads", {})
    bodies = evidence.get("MetadataBodies", {})
    if not isinstance(heads, dict) or not isinstance(bodies, dict):
        raise ValueError("inventory evidence maps are invalid")
    required_actual = evidence.get("RequiredActualSha256", [])
    if not isinstance(required_actual, list) or not all(isinstance(item, str) for item in required_actual):
        raise ValueError("required checksum evidence is invalid")

    identities: set[str] = set()
    for key in objects:
        basename = key.rsplit("/", 1)[-1]
        for suffix in (".metadata.json", ".completeness.json.age"):
            if basename.endswith(suffix):
                basename = basename[: -len(suffix)]
                break
        if ARCHIVE_RE.fullmatch(basename):
            identities.add(key[: -(len(key.rsplit("/", 1)[-1]))] + basename)

    result: list[BackupSet] = []
    for archive in sorted(identities):
        basename = archive.rsplit("/", 1)[-1]
        match = ARCHIVE_RE.fullmatch(basename)
        assert match
        manifest = f"{archive}.completeness.json.age"
        metadata_key = f"{archive}.metadata.json"
        expected = {archive, manifest, metadata_key}
        present = frozenset(expected.intersection(objects))
        created = parse_created(match.group(1))
        latest_modified: dt.datetime | None = None
        error: str | None = None
        try:
            modified_values = [parse_provider_time(objects[key].get("LastModified")) for key in present]
            latest_modified = max(modified_values) if modified_values else None
            if metadata_key not in objects:
                raise ValueError("metadata commit marker is missing")
            metadata = bodies.get(metadata_key)
            archive_size, archive_sha, manifest_size, manifest_sha = validate_metadata_schema(
                metadata, basename, manifest.rsplit("/", 1)[-1]
            )
            assert isinstance(metadata, dict)
            metadata_created = parse_created(metadata.get("createdAtUtc"))
            if metadata_created != created:
                raise ValueError("metadata creation timestamp does not match its backup identity")
            if archive not in objects or manifest not in objects:
                raise ValueError("encrypted archive or completeness manifest is missing")
            validate_head(archive, objects[archive], heads.get(archive), archive_size, archive_sha, archive in required_actual)
            validate_head(manifest, objects[manifest], heads.get(manifest), manifest_size, manifest_sha, manifest in required_actual)
            validate_head(metadata_key, objects[metadata_key], heads.get(metadata_key), None, None, False)
            for key in expected:
                modified = parse_provider_time(objects[key].get("LastModified"))
                if modified < created - PROVIDER_CLOCK_TOLERANCE:
                    raise ValueError(f"provider timestamp predates backup creation for {key}")
                if modified > now + PROVIDER_CLOCK_TOLERANCE:
                    raise ValueError(f"provider timestamp is in the future for {key}")
            if created > now + PROVIDER_CLOCK_TOLERANCE:
                raise ValueError("backup creation timestamp is in the future")
        except (ValueError, TypeError) as exception:
            error = str(exception)
        result.append(
            BackupSet(
                archive,
                manifest,
                metadata_key,
                created,
                error is None,
                error,
                present,
                latest_modified,
            )
        )
    return result


def load_evidence(args: argparse.Namespace) -> dict:
    if args.evidence:
        value = parse_json_bytes(Path(args.evidence).read_bytes(), "inventory evidence")
        if value.get("IsTruncated") is True:
            raise ValueError("provider listing is truncated; complete inventory is unavailable")
        return value
    return collect_evidence(args)


def newest_valid(sets: list[BackupSet]) -> BackupSet:
    valid = [item for item in sets if item.valid]
    if not valid:
        raise ValueError("no valid complete encrypted backup set is available")
    latest_created = max(item.created for item in valid)
    latest = [item for item in valid if item.created == latest_created]
    if len(latest) != 1:
        raise ValueError("backup inventory has an ambiguous latest complete set")
    return latest[0]


def freshness(args: argparse.Namespace, evidence: dict, now: dt.datetime) -> None:
    sets = evaluate(evidence, now)
    latest = newest_valid(sets)
    grace = dt.timedelta(minutes=getattr(args, "partial_upload_grace_minutes", 0))
    active_uploads = [
        item
        for item in sets
        if not item.valid
        and item.created >= latest.created
        and item.metadata not in item.present
        and bool(item.present)
        and item.present.issubset({item.archive, item.manifest})
        and item.latest_modified is not None
        and now - grace <= item.created <= now + PROVIDER_CLOCK_TOLERANCE
        and dt.timedelta(0) <= now - item.latest_modified <= grace
    ]
    newer_invalid = [
        item
        for item in sets
        if not item.valid and item.created >= latest.created and item not in active_uploads
    ]
    if newer_invalid:
        raise ValueError(f"latest backup identity is incomplete or invalid: {newer_invalid[-1].error}")
    age = now - latest.created
    if age < dt.timedelta(0):
        raise ValueError("latest backup creation timestamp is in the future")
    if age > dt.timedelta(hours=args.max_age_hours):
        raise ValueError(f"newest valid complete backup is stale: {age}")
    if active_uploads:
        print(
            f"active metadata-last upload observed; it is not a recovery point: {active_uploads[-1].archive}",
            file=sys.stderr,
        )
    print(f"backup freshness check passed: newest complete backup is {age} old ({latest.archive})")


def validate_listing(listing: dict, bucket: str, prefix: str) -> dict[str, dict]:
    objects = content_map(listing)
    if not bucket or listing.get("Name") != bucket or listing.get("Prefix") != prefix:
        raise ValueError("inventory destination mismatch")
    if (
        listing.get("IsTruncated") is not False
        or type(listing.get("KeyCount")) is not int
        or listing["KeyCount"] != len(objects)
        or len(objects) > MAX_INVENTORY_OBJECTS
        or listing.get("CommonPrefixes", []) != []
        or listing.get("EncodingType", "url") != "url"
        or any(field in listing for field in (
            "ContinuationToken", "NextContinuationToken", "NextToken", "StartAfter",
            "Delimiter", "NextMarker", "Marker", "NextKeyMarker", "NextVersionIdMarker",
        ))
    ):
        raise ValueError("single complete inventory page required")
    limit = listing.get("MaxKeys", MAX_INVENTORY_OBJECTS)
    if type(limit) is not int or not len(objects) <= limit <= MAX_INVENTORY_OBJECTS:
        raise ValueError("inventory page limit is inconsistent")
    for key, item in objects.items():
        if not key.startswith(prefix) or "%" in key:
            raise ValueError("unexpected or ambiguous inventory key")
        if type(item.get("Size")) is not int or item["Size"] < 0:
            raise ValueError("invalid inventory object size")
        if not isinstance(item.get("ETag"), str) or not item["ETag"].strip():
            raise ValueError("missing inventory object identity")
        parse_provider_time(item.get("LastModified"))
        name = key.rsplit("/", 1)[-1]
        if prefix.endswith("/") and name.startswith("tradepilot-postgres-"):
            archive = name.split(".dump.age", 1)[0] + ".dump.age"
            if (
                key != prefix + name
                or not ARCHIVE_RE.fullmatch(archive)
                or name not in (archive, archive + ".metadata.json", archive + ".completeness.json.age")
            ):
                raise ValueError("ambiguous backup key")
    return objects


def retention(args: argparse.Namespace, evidence: dict, now: dt.datetime) -> None:
    if str(args.retention_days) != str(RETENTION_DAYS):
        raise ValueError("retention must be exactly 30 days")
    if not re.fullmatch(r"[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*", args.prefix):
        raise ValueError("retention refused: invalid object prefix")
    objects = validate_listing(evidence, args.bucket, f"{args.prefix}/")
    sets = sorted(evaluate(evidence, now), key=lambda item: item.created)
    if not sets or any(not item.valid for item in sets):
        raise ValueError("complete, valid recovery points required")
    heads = evidence["Heads"]
    if set(heads) != {key for item in sets for key in item.present}:
        raise ValueError("inconsistent object evidence")
    if set(evidence["MetadataBodies"]) != {item.metadata for item in sets}:
        raise ValueError("inconsistent marker evidence")
    verified = [key for item in sets[-2:] for key in (item.archive, item.manifest)]
    if sorted(evidence.get("RequiredActualSha256", [])) != sorted(verified):
        raise ValueError("missing or inconsistent protected pair verification")
    for key, head in heads.items():
        listed = objects[key]
        if (
            type(head.get("ContentLength")) is not int or head["ContentLength"] <= 0
            or (key.endswith(".metadata.json") and head["ContentLength"] > MAX_METADATA_BYTES)
            or head.get("Key", key) != key or head.get("Bucket", args.bucket) != args.bucket
            or head.get("ETag") != listed["ETag"]
            or parse_provider_time(head.get("LastModified")) != parse_provider_time(listed["LastModified"])
            or head.get("DeleteMarker", False) is not False
        ):
            raise ValueError("LIST and HEAD disagree")
    digests = {
        heads[key]["Metadata"]["sha256"]
        for item in sets for key in (item.archive, item.manifest)
    }
    if len(digests) != 2 * len(sets):
        raise ValueError("recovery points must have distinct encrypted companions")

    newest = sets[-1]
    if args.current_archive is not None or args.marker_sha256 is not None:
        if (
            newest.archive != args.current_archive
            or require_sha256(args.marker_sha256, "current marker") != heads[newest.metadata].get("ActualSha256")
        ):
            raise ValueError("current upload is absent, substituted or not the newest verified triplet")

    # A complete, ordered list of UTC identities is sufficient. Never publish storage keys.
    stamps = [item.created.strftime("%Y%m%dT%H%M%SZ") for item in sets]
    print(json.dumps(retention_report(stamps, now), sort_keys=True))


def retention_report(stamps: list[str], now: dt.datetime) -> dict:
    if not isinstance(stamps, list) or not 1 <= len(stamps) <= MAX_INVENTORY_OBJECTS // 3:
        raise ValueError("missing or invalid recovery points")
    times = [parse_created(stamp) for stamp in stamps]
    if times != sorted(set(times)) or times[-1] > now + PROVIDER_CLOCK_TOLERANCE:
        raise ValueError("ambiguous or misordered recovery points")
    cutoff = now - dt.timedelta(days=RETENTION_DAYS)
    candidates = [
        stamp for stamp, created in zip(stamps[:-2], times[:-2])
        if created < cutoff and not stamp.startswith(PROTECTED_HISTORICAL_PREFIX)
    ]
    return {
        "mode": "report-only", "deletion_authorized": False,
        "retention_days": RETENTION_DAYS, "as_of_utc": now.isoformat(),
        "point_count": len(stamps), "recovery_points_utc": stamps,
        "informational_expiration_candidates_utc": candidates,
        "candidate_integrity": "metadata only, encrypted bytes unverified",
    }


def read_document(description: str) -> dict:
    raw = sys.stdin.buffer.read(MAX_PROVIDER_JSON_BYTES + 1)
    if len(raw) > MAX_PROVIDER_JSON_BYTES:
        raise ValueError(f"oversized {description}")
    return parse_json_bytes(raw, description)


def publish_report(current_archive: str) -> None:
    # Buffer and validate every field before accepting any producer output.
    report = read_document("retention report")
    now = parse_provider_time(report.get("as_of_utc"))
    checked = retention_report(report.get("recovery_points_utc"), now)
    encoded = json.dumps(checked, sort_keys=True)
    if (
        json.dumps(report, sort_keys=True) != encoded
        or current_archive != f"tradepilot-postgres-{checked['recovery_points_utc'][-1]}.dump.age"
    ):
        raise ValueError("inconsistent retention report")
    print(encoded)


def check_destination(args: argparse.Namespace) -> None:
    """Check the complete collision listing before the first upload."""
    listing = read_document("destination listing")
    # S3 omits Contents for an empty response. Require an explicit zero count.
    if listing.get("KeyCount") == 0:
        listing.setdefault("Contents", [])
    if validate_listing(listing, args.bucket, args.object_key):
        raise ValueError("refusing to overwrite an existing backup object")


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser()
    subparsers = result.add_subparsers(dest="mode", required=True)
    for name in ("freshness", "retention"):
        command = subparsers.add_parser(name)
        command.add_argument("--bucket", required=True)
        command.add_argument("--prefix", required=True)
        command.add_argument("--region", default="auto")
        command.add_argument("--endpoint-url")
        command.add_argument("--cli-connect-timeout", help=argparse.SUPPRESS)
        command.add_argument("--cli-read-timeout", help=argparse.SUPPRESS)
        command.add_argument("--evidence", help="read pre-collected synthetic evidence")
        command.add_argument("--now", help="explicit UTC clock for deterministic tests")
        if name == "freshness":
            command.add_argument("--max-age-hours", type=int, default=36)
            command.add_argument("--partial-upload-grace-minutes", type=int, default=0)
        else:
            command.add_argument("--current-archive")
            command.add_argument("--marker-sha256")
            command.add_argument("--retention-days", choices=(str(RETENTION_DAYS),), required=True)
    publish = subparsers.add_parser("publish-report")
    publish.add_argument("--current-archive", required=True)
    collision = subparsers.add_parser("check-destination")
    collision.add_argument("--bucket", required=True)
    collision.add_argument("--object-key", required=True)
    download = subparsers.add_parser("verified-download")
    download.add_argument("--bucket", required=True)
    download.add_argument("--object-key", required=True)
    download.add_argument("--destination-dir", required=True)
    download.add_argument("--region", default="auto")
    download.add_argument("--endpoint-url")
    download.add_argument("--cli-connect-timeout", help=argparse.SUPPRESS)
    download.add_argument("--cli-read-timeout", help=argparse.SUPPRESS)
    local_upload = subparsers.add_parser("validate-local-upload")
    local_upload.add_argument("--archive", required=True)
    local_upload.add_argument("--manifest", required=True)
    local_upload.add_argument("--metadata", required=True)
    return result


def main() -> None:
    args = parser().parse_args()
    if getattr(args, "max_age_hours", 1) < 1:
        raise SystemExit("maximum age must be positive")
    if getattr(args, "partial_upload_grace_minutes", 0) < 0:
        raise SystemExit("partial upload grace must not be negative")
    explicit_now = getattr(args, "now", None)
    now = parse_provider_time(explicit_now) if explicit_now else utc_now()
    try:
        if args.mode == "publish-report":
            publish_report(args.current_archive)
        elif args.mode == "check-destination":
            check_destination(args)
        elif args.mode == "verified-download":
            verified_download(args)
        elif args.mode == "validate-local-upload":
            validate_local_upload(args)
        else:
            evidence = load_evidence(args)
        if args.mode == "freshness":
            freshness(args, evidence, now)
        elif args.mode == "retention":
            retention(args, evidence, now)
    except (OSError, TimeoutError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        raise SystemExit(f"backup inventory validation failed: {error}") from error


if __name__ == "__main__":
    main()
