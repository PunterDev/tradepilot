#!/usr/bin/env python3
import contextlib
import copy
import datetime as dt
import hashlib
import importlib.util
import io
import json
import os
import subprocess
import sys
import tempfile
import time
import tracemalloc
import unittest
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[1] / "backup_inventory.py"
UPLOAD_SCRIPT = Path(__file__).resolve().parents[1] / "upload-s3-backup.sh"
SPEC = importlib.util.spec_from_file_location("backup_inventory", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(MODULE)

NOW = dt.datetime(2026, 12, 4, 15, 0, tzinfo=dt.timezone.utc)
PREFIX = "tradepilot/production/postgres"


def complete_evidence(timestamp="20261204T120000Z", modified="2026-12-04T12:05:00Z"):
    name = f"tradepilot-postgres-{timestamp}.dump.age"
    archive = f"{PREFIX}/{name}"
    manifest = f"{archive}.completeness.json.age"
    metadata = f"{archive}.metadata.json"
    archive_sha = hashlib.sha256(b"archive").hexdigest()
    manifest_sha = hashlib.sha256(b"manifest").hexdigest()
    body = {
        "artifact": name,
        "createdAtUtc": timestamp,
        "postgresServerVersionNum": 170006,
        "archiveFormat": "pg_dump custom",
        "archiveTocEntries": 10,
        "encryption": "age asymmetric recipient encryption",
        "encryptedSha256": archive_sha,
        "encryptedBytes": 7,
        "completenessManifest": {
            "artifact": f"{name}.completeness.json.age",
            "encryption": "age asymmetric recipient encryption",
            "encryptedSha256": manifest_sha,
            "encryptedBytes": 8,
        },
    }
    contents = [
        {"Key": archive, "LastModified": modified, "Size": 7},
        {"Key": manifest, "LastModified": modified, "Size": 8},
        {"Key": metadata, "LastModified": modified, "Size": 500},
    ]
    heads = {
        archive: {"ContentLength": 7, "Metadata": {"sha256": archive_sha}},
        manifest: {"ContentLength": 8, "Metadata": {"sha256": manifest_sha}},
        metadata: {"ContentLength": 500, "Metadata": {}},
    }
    return {"Contents": contents, "Heads": heads, "MetadataBodies": {metadata: body}}, archive


def evaluate(evidence):
    return MODULE.evaluate(evidence, NOW)


class BackupInventoryTests(unittest.TestCase):
    @staticmethod
    def write_local_triplet(directory):
        root = Path(directory)
        archive = root / "tradepilot-postgres-20261204T120000Z.dump.age"
        manifest = root / f"{archive.name}.completeness.json.age"
        metadata = root / f"{archive.name}.metadata.json"
        archive.write_bytes(b"archive")
        manifest.write_bytes(b"manifest")
        body = complete_evidence()[0]["MetadataBodies"][
            f"{PREFIX}/{archive.name}.metadata.json"
        ]
        metadata.write_text(json.dumps(body), encoding="utf-8")
        return archive, manifest, metadata

    def test_complete_valid_triplet(self):
        evidence, _ = complete_evidence()
        self.assertTrue(evaluate(evidence)[0].valid)

    def test_archive_only_and_missing_companions_are_invalid(self):
        evidence, archive = complete_evidence()
        evidence["Contents"] = [evidence["Contents"][0]]
        evidence["Heads"] = {archive: evidence["Heads"][archive]}
        self.assertFalse(evaluate(evidence)[0].valid)
        for suffix in (".metadata.json", ".completeness.json.age"):
            evidence, archive = complete_evidence()
            key = archive + suffix
            evidence["Contents"] = [item for item in evidence["Contents"] if item["Key"] != key]
            evidence["Heads"].pop(key)
            self.assertFalse(evaluate(evidence)[0].valid)

    def test_wrong_identity_invalid_schema_size_and_checksum(self):
        evidence, archive = complete_evidence()
        metadata = archive + ".metadata.json"
        mutations = [
            lambda body: body.__setitem__("artifact", "other.dump.age"),
            lambda body: body.__setitem__("encryptedBytes", "7"),
            lambda body: body.__setitem__("encryptedSha256", "0" * 64),
            lambda body: body.__setitem__("archiveFormat", "plain"),
        ]
        for mutate in mutations:
            candidate = copy.deepcopy(evidence)
            mutate(candidate["MetadataBodies"][metadata])
            self.assertFalse(evaluate(candidate)[0].valid)
        candidate = copy.deepcopy(evidence)
        candidate["Heads"][archive]["ContentLength"] = 6
        self.assertFalse(evaluate(candidate)[0].valid)
        candidate = copy.deepcopy(evidence)
        candidate["RequiredActualSha256"] = [archive]
        candidate["Heads"][archive]["ActualSha256"] = "f" * 64
        self.assertFalse(evaluate(candidate)[0].valid)

    def test_invalid_or_truncated_metadata(self):
        evidence, archive = complete_evidence()
        metadata = archive + ".metadata.json"
        evidence["MetadataBodies"][metadata] = {"__invalid__": "truncated"}
        self.assertFalse(evaluate(evidence)[0].valid)

    def test_metadata_schema_is_exact_and_validates_version_and_toc(self):
        evidence, archive = complete_evidence()
        metadata = archive + ".metadata.json"
        for field, value in (
            ("unexpected", "padding"),
            ("postgresServerVersionNum", 160999),
            ("postgresServerVersionNum", "170006"),
            ("archiveTocEntries", 0),
            ("archiveTocEntries", True),
        ):
            candidate = copy.deepcopy(evidence)
            candidate["MetadataBodies"][metadata][field] = value
            self.assertFalse(evaluate(candidate)[0].valid, (field, value))
        candidate = copy.deepcopy(evidence)
        candidate["MetadataBodies"][metadata]["completenessManifest"]["unexpected"] = True
        self.assertFalse(evaluate(candidate)[0].valid)

    def test_duplicate_keys_and_invalid_json_constants_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "malformed"):
            MODULE.parse_json_bytes(b'{"artifact":"a","artifact":"b"}', "metadata document")
        with self.assertRaisesRegex(ValueError, "malformed"):
            MODULE.parse_json_bytes(b'{"encryptedBytes":NaN}', "metadata document")

    def test_metadata_and_object_size_limits_fail_before_download(self):
        item = {"Size": MODULE.MAX_METADATA_BYTES + 1}
        head = {"ContentLength": MODULE.MAX_METADATA_BYTES + 1}
        with self.assertRaisesRegex(RuntimeError, "size limit"):
            MODULE.validate_provider_size("metadata", item, head, MODULE.MAX_METADATA_BYTES)
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "oversized"
            with self.assertRaisesRegex(RuntimeError, "size limit"):
                MODULE.bounded_download(
                    ["false"],
                    destination,
                    MODULE.MAX_ENCRYPTED_ARCHIVE_BYTES + 1,
                    MODULE.MAX_ENCRYPTED_ARCHIVE_BYTES,
                    MODULE.Deadline(),
                )
            self.assertFalse(destination.exists())

        key = f"{PREFIX}/tradepilot-postgres-20261204T120000Z.dump.age.metadata.json"
        args = type(
            "Args",
            (),
            {
                "endpoint_url": None,
                "region": "auto",
                "bucket": "synthetic-backups",
                "prefix": PREFIX,
                "mode": "freshness",
            },
        )()
        listing = {
            "Contents": [
                {
                    "Key": key,
                    "Size": MODULE.MAX_METADATA_BYTES + 1,
                    "LastModified": "2026-12-04T12:01:00Z",
                }
            ],
            "IsTruncated": False,
        }
        head = {"ContentLength": MODULE.MAX_METADATA_BYTES + 1, "Metadata": {}}
        with mock.patch.object(MODULE, "run_json", side_effect=[listing, head]), mock.patch.object(
            MODULE, "bounded_download"
        ) as download:
            with self.assertRaisesRegex(RuntimeError, "size limit"):
                MODULE.collect_evidence(args)
            download.assert_not_called()

    def test_streaming_sha256_has_bounded_memory(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "large-encrypted-object"
            with path.open("wb") as output:
                chunk = b"x" * MODULE.HASH_CHUNK_BYTES
                for _ in range(32):
                    output.write(chunk)
            expected = hashlib.sha256(path.read_bytes()).hexdigest()
            tracemalloc.start()
            actual = MODULE.streaming_sha256(path)
            _, peak = tracemalloc.get_traced_memory()
            tracemalloc.stop()
            self.assertEqual(actual, expected)
            self.assertLess(peak, 4 * MODULE.HASH_CHUNK_BYTES)

    def test_bounded_download_rejects_disk_shortage_partial_and_oversized_response(self):
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "object"
            disk = type("Disk", (), {"free": MODULE.MIN_FREE_DISK_RESERVE_BYTES})()
            with mock.patch.object(MODULE.shutil, "disk_usage", return_value=disk):
                with self.assertRaisesRegex(RuntimeError, "insufficient temporary disk"):
                    MODULE.bounded_download(
                        ["false"], destination, 10, 10, MODULE.Deadline()
                    )
            self.assertFalse(destination.exists())

            for actual_size in (9, 11):
                command = [
                    sys.executable,
                    "-c",
                    "from pathlib import Path; import sys; Path(sys.argv[1]).write_bytes(b'x' * int(sys.argv[2]))",
                    str(destination),
                    str(actual_size),
                ]
                with self.assertRaisesRegex(RuntimeError, "size|large"):
                    MODULE.bounded_download(command, destination, 10, 20, MODULE.Deadline())
                self.assertFalse(destination.exists())

    def test_bounded_download_times_out_and_terminates_child(self):
        with tempfile.TemporaryDirectory() as directory:
            destination = Path(directory) / "timeout"
            command = [sys.executable, "-c", "import time; time.sleep(10)"]
            started = time.monotonic()
            with mock.patch.object(MODULE, "DOWNLOAD_TIMEOUT_SECONDS", 0.1):
                with self.assertRaisesRegex(RuntimeError, "timed out"):
                    MODULE.bounded_download(command, destination, 0, 1, MODULE.Deadline())
            self.assertLess(time.monotonic() - started, 3)
            self.assertFalse(destination.exists())

    @staticmethod
    def provider_json_command(size):
        return [
            sys.executable,
            "-c",
            "import os,sys; size=int(sys.argv[1]); os.write(1, b'{\"pad\":\"' + b'x' * (size - 10) + b'\"}')",
            str(size),
        ]

    def test_provider_stdout_accepts_valid_json_through_exact_limit(self):
        for size in (10, 1024, MODULE.MAX_PROVIDER_JSON_BYTES):
            with self.subTest(size=size):
                value = MODULE.run_json(self.provider_json_command(size), MODULE.Deadline())
                self.assertEqual(len(value["pad"]), size - 10)

    def test_provider_stdout_limit_is_enforced_during_transfer(self):
        real_popen = MODULE.subprocess.Popen
        processes = []

        def recording_popen(*args, **kwargs):
            process = real_popen(*args, **kwargs)
            processes.append(process)
            return process

        command = [
            sys.executable,
            "-c",
            "import os; chunk=b'x'*65536\nwhile True: os.write(1, chunk)",
        ]
        tracemalloc.start()
        with mock.patch.object(MODULE, "MAX_PROVIDER_JSON_BYTES", 128 * 1024), mock.patch.object(
            MODULE.subprocess, "Popen", side_effect=recording_popen
        ):
            with self.assertRaisesRegex(RuntimeError, "stdout exceeds"):
                MODULE.run_json(command, MODULE.Deadline())
        _, peak = tracemalloc.get_traced_memory()
        tracemalloc.stop()
        self.assertLess(peak, 2 * 1024 * 1024)
        self.assertTrue(processes)
        self.assertIsNotNone(processes[0].poll())

    def test_provider_stdout_rejects_limit_plus_one(self):
        with self.assertRaisesRegex(RuntimeError, "stdout exceeds"):
            MODULE.run_json(
                self.provider_json_command(MODULE.MAX_PROVIDER_JSON_BYTES + 1),
                MODULE.Deadline(),
            )

    def test_provider_stderr_is_independently_bounded(self):
        command = [
            sys.executable,
            "-c",
            "import os; os.write(2, b'e' * 1025); os.write(1, b'{}')",
        ]
        with mock.patch.object(MODULE, "MAX_PROVIDER_STDERR_BYTES", 1024):
            with self.assertRaisesRegex(RuntimeError, "stderr exceeds"):
                MODULE.run_json(command, MODULE.Deadline())

    def test_provider_streams_are_drained_concurrently(self):
        command = [
            sys.executable,
            "-c",
            "import os; os.write(2, b'e' * 32768); os.write(1, b'{\"ok\":true}')",
        ]
        self.assertEqual(MODULE.run_json(command, MODULE.Deadline()), {"ok": True})

    def test_provider_command_timeout_is_fail_closed_and_process_is_stopped(self):
        real_popen = MODULE.subprocess.Popen
        processes = []

        def recording_popen(*args, **kwargs):
            process = real_popen(*args, **kwargs)
            processes.append(process)
            return process

        with mock.patch.object(MODULE, "PROVIDER_COMMAND_TIMEOUT_SECONDS", 0.1), mock.patch.object(
            MODULE.subprocess, "Popen", side_effect=recording_popen
        ):
            with self.assertRaisesRegex(RuntimeError, "timed out"):
                MODULE.run_json([sys.executable, "-c", "import time; time.sleep(10)"], MODULE.Deadline())
        self.assertIsNotNone(processes[0].poll())

    def test_provider_malformed_nonzero_and_expired_deadline_fail_closed(self):
        for payload in (b'{', b'{"ok":'):
            with self.subTest(payload=payload):
                command = [sys.executable, "-c", f"import os; os.write(1, {payload!r})"]
                with self.assertRaisesRegex(RuntimeError, "invalid JSON"):
                    MODULE.run_json(command, MODULE.Deadline())
        with self.assertRaisesRegex(RuntimeError, "exit status 7"):
            MODULE.run_json([sys.executable, "-c", "raise SystemExit(7)"], MODULE.Deadline())
        with self.assertRaisesRegex(TimeoutError, "overall"):
            MODULE.run_json([sys.executable, "-c", "print('{}')"], MODULE.Deadline(0))

    def test_provider_output_path_creates_no_temporary_files(self):
        with tempfile.TemporaryDirectory() as directory:
            before = set(Path(directory).iterdir())
            command = [sys.executable, "-c", "print('{}')"]
            with mock.patch.dict(os.environ, {"TMPDIR": directory}):
                MODULE.run_json(command, MODULE.Deadline())
            self.assertEqual(set(Path(directory).iterdir()), before)

    def test_local_upload_validation_accepts_exact_bound_triplet(self):
        with tempfile.TemporaryDirectory() as directory:
            archive, manifest, metadata = self.write_local_triplet(directory)
            args = type(
                "Args",
                (),
                {"archive": str(archive), "manifest": str(manifest), "metadata": str(metadata)},
            )()
            MODULE.validate_local_upload(args)

    def test_upload_rejects_each_oversized_companion_before_provider_access(self):
        cases = (
            ("archive", MODULE.MAX_ENCRYPTED_ARCHIVE_BYTES + 1),
            ("manifest", MODULE.MAX_ENCRYPTED_MANIFEST_BYTES + 1),
            ("metadata", MODULE.MAX_METADATA_BYTES + 1),
        )
        for selected, size in cases:
            with self.subTest(selected=selected), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                archive, manifest, metadata = self.write_local_triplet(directory)
                selected_path = {"archive": archive, "manifest": manifest, "metadata": metadata}[selected]
                with selected_path.open("r+b") as output:
                    output.truncate(size)
                fake_bin = root / "bin"
                fake_bin.mkdir()
                marker = root / "aws-invoked"
                aws = fake_bin / "aws"
                aws.write_text(
                    "#!/usr/bin/env bash\nprintf invoked >\"$TRADEPILOT_TEST_AWS_MARKER\"\nexit 99\n",
                    encoding="utf-8",
                )
                aws.chmod(0o700)
                environment = os.environ.copy()
                environment.update(
                    {
                        "PATH": f"{fake_bin}:{environment['PATH']}",
                        "TRADEPILOT_TEST_AWS_MARKER": str(marker),
                        "TRADEPILOT_BACKUP_S3_BUCKET": "synthetic",
                        "AWS_ACCESS_KEY_ID": "synthetic",
                        "AWS_SECRET_ACCESS_KEY": "synthetic",
                    }
                )
                completed = subprocess.run(
                    ["bash", str(UPLOAD_SCRIPT), str(archive)],
                    text=True,
                    capture_output=True,
                    env=environment,
                    check=False,
                )
                self.assertNotEqual(completed.returncode, 0)
                self.assertIn("size", completed.stderr)
                self.assertFalse(marker.exists())

    def test_local_upload_rejects_missing_inconsistent_and_symlink_companions(self):
        with tempfile.TemporaryDirectory() as directory:
            archive, manifest, metadata = self.write_local_triplet(directory)
            args = type(
                "Args",
                (),
                {"archive": str(archive), "manifest": str(manifest), "metadata": str(metadata)},
            )()
            manifest.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "size|SHA-256"):
                MODULE.validate_local_upload(args)
            manifest.unlink()
            manifest.symlink_to(archive)
            with self.assertRaisesRegex(ValueError, "non-symlink"):
                MODULE.validate_local_upload(args)

    def test_provider_inventory_request_is_bounded_and_non_paginating(self):
        args = type(
            "Args",
            (),
            {
                "endpoint_url": None,
                "region": "auto",
                "bucket": "synthetic-backups",
                "prefix": PREFIX,
                "mode": "freshness",
            },
        )()
        commands = []

        def fake_run(command, _deadline):
            commands.append(command)
            return {"Contents": [], "IsTruncated": False}

        with mock.patch.object(MODULE, "run_json", side_effect=fake_run):
            MODULE.collect_evidence(args)
        self.assertEqual(len(commands), 1)
        self.assertIn("--max-keys", commands[0])
        self.assertIn(str(MODULE.MAX_INVENTORY_OBJECTS), commands[0])
        self.assertIn("--no-paginate", commands[0])

    def test_stale_future_and_touched_old_object(self):
        stale, _ = complete_evidence("20261201T120000Z", "2026-12-04T12:05:00Z")
        args = type("Args", (), {"max_age_hours": 36})()
        with self.assertRaisesRegex(ValueError, "stale"):
            MODULE.freshness(args, stale, NOW)
        future, _ = complete_evidence("20261205T120000Z", "2026-12-05T12:00:00Z")
        with self.assertRaises(ValueError):
            MODULE.freshness(args, future, NOW)

    def test_provider_timestamps_must_be_valid_and_consistent(self):
        for timestamp in ("not-a-date", "2026-12-04T12:00:00", "2026-13-04T12:00:00Z"):
            evidence, _ = complete_evidence()
            evidence["Contents"][0]["LastModified"] = timestamp
            self.assertFalse(evaluate(evidence)[0].valid)
        evidence, _ = complete_evidence("20261204T120000Z", "2026-12-04T11:00:00Z")
        self.assertFalse(evaluate(evidence)[0].valid)

    def test_newer_partial_upload_blocks_older_valid_set(self):
        valid, _ = complete_evidence("20261204T100000Z", "2026-12-04T10:01:00Z")
        partial, archive = complete_evidence("20261204T130000Z", "2026-12-04T13:01:00Z")
        partial["Contents"] = [partial["Contents"][0]]
        partial["Heads"] = {archive: partial["Heads"][archive]}
        for key in ("Contents",):
            valid[key].extend(partial[key])
        valid["Heads"].update(partial["Heads"])
        valid["MetadataBodies"].update(partial["MetadataBodies"])
        args = type("Args", (), {"max_age_hours": 36})()
        with self.assertRaisesRegex(ValueError, "incomplete"):
            MODULE.freshness(args, valid, NOW)

    def test_recent_active_upload_is_not_qualified_or_falsely_failed(self):
        valid, _ = complete_evidence("20261204T100000Z", "2026-12-04T10:01:00Z")
        partial, archive = complete_evidence("20261204T145500Z", "2026-12-04T14:56:00Z")
        partial["Contents"] = [partial["Contents"][0], partial["Contents"][1]]
        partial["Heads"] = {key: value for key, value in partial["Heads"].items() if key != archive + ".metadata.json"}
        valid["Contents"].extend(partial["Contents"])
        valid["Heads"].update(partial["Heads"])
        args = type("Args", (), {"max_age_hours": 27, "partial_upload_grace_minutes": 45})()
        MODULE.freshness(args, valid, NOW)
        self.assertFalse([item for item in evaluate(valid) if item.archive == archive][0].valid)

    def test_collection_verifies_previous_committed_set_during_active_upload(self):
        committed, committed_archive = complete_evidence(
            "20261204T100000Z", "2026-12-04T10:01:00Z"
        )
        metadata_key = committed_archive + ".metadata.json"
        metadata_bytes = json.dumps(committed["MetadataBodies"][metadata_key]).encode("utf-8")
        for item in committed["Contents"]:
            if item["Key"] == metadata_key:
                item["Size"] = len(metadata_bytes)
        committed["Heads"][metadata_key]["ContentLength"] = len(metadata_bytes)
        partial, partial_archive = complete_evidence(
            "20261204T145500Z", "2026-12-04T14:56:00Z"
        )
        partial_item = partial["Contents"][0]
        partial_head = partial["Heads"][partial_archive]
        contents = committed["Contents"] + [partial_item]
        heads = committed["Heads"] | {partial_archive: partial_head}
        args = type(
            "Args",
            (),
            {
                "endpoint_url": None,
                "region": "auto",
                "bucket": "synthetic-backups",
                "prefix": PREFIX,
                "mode": "freshness",
            },
        )()

        def fake_run(command, _deadline):
            if "list-objects-v2" in command:
                return {"Contents": contents, "IsTruncated": False}
            key = command[command.index("--key") + 1]
            return copy.deepcopy(heads[key])

        downloaded = []

        def fake_download(command, destination, _expected, _maximum, _deadline):
            key = command[command.index("--key") + 1]
            downloaded.append(key)
            if key == metadata_key:
                destination.write_bytes(metadata_bytes)
            elif key == committed_archive:
                destination.write_bytes(b"archive")
            else:
                destination.write_bytes(b"manifest")

        with mock.patch.object(MODULE, "run_json", side_effect=fake_run), mock.patch.object(
            MODULE, "bounded_download", side_effect=fake_download
        ):
            evidence = MODULE.collect_evidence(args)
        self.assertIn(committed_archive, evidence["RequiredActualSha256"])
        self.assertIn(
            committed_archive + ".completeness.json.age",
            evidence["RequiredActualSha256"],
        )
        self.assertNotIn(partial_archive, downloaded)

    def test_abandoned_partial_upload_still_fails_monitoring(self):
        valid, _ = complete_evidence("20261204T100000Z", "2026-12-04T10:01:00Z")
        partial, archive = complete_evidence("20261204T130000Z", "2026-12-04T13:01:00Z")
        partial["Contents"] = [partial["Contents"][0]]
        partial["Heads"] = {archive: partial["Heads"][archive]}
        valid["Contents"].extend(partial["Contents"])
        valid["Heads"].update(partial["Heads"])
        args = type("Args", (), {"max_age_hours": 27, "partial_upload_grace_minutes": 45})()
        with self.assertRaisesRegex(ValueError, "incomplete"):
            MODULE.freshness(args, valid, NOW)

    def test_truncated_or_invalid_provider_inventory_fails(self):
        evidence, _ = complete_evidence()
        evidence["IsTruncated"] = True
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "evidence.json"
            path.write_text(json.dumps(evidence), encoding="utf-8")
            args = type("Args", (), {"evidence": str(path)})()
            with self.assertRaisesRegex(ValueError, "truncated"):
                MODULE.load_evidence(args)
        evidence, _ = complete_evidence()
        evidence["Contents"].append(copy.deepcopy(evidence["Contents"][0]))
        with self.assertRaisesRegex(ValueError, "duplicate"):
            evaluate(evidence)

    def test_retention_rejects_unapproved_days(self):
        for days in ("", "14", "21", "29", "31", "30.0", "030", "+30", "30 ", "-1", "invalid"):
            with self.subTest(days=days), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                MODULE.parser().parse_args(
                    ["retention", "--bucket", "synthetic", "--prefix", PREFIX, "--retention-days", days]
                )

    @staticmethod
    def retention_fixture(*timestamps):
        args = MODULE.parser().parse_args(
            ["retention", "--bucket", "synthetic", "--prefix", PREFIX, "--retention-days", "30"]
        )
        combined = dict(Name=args.bucket, Prefix=PREFIX + "/", KeyCount=3 * len(timestamps),
                        IsTruncated=False, Contents=[], Heads={}, MetadataBodies={}, RequiredActualSha256=[])
        for stamp in timestamps:
            part, archive = complete_evidence(stamp, NOW.isoformat())
            body = part["MetadataBodies"][archive + ".metadata.json"]
            for item in part["Contents"]:
                key = item["Key"]
                head = part["Heads"][key]
                item["ETag"] = hashlib.sha256(key.encode()).hexdigest()
                head.update(ETag=item["ETag"], LastModified=item["LastModified"])
                if key.endswith(".metadata.json"):
                    raw = json.dumps(body).encode()
                    item["Size"] = head["ContentLength"] = len(raw)
                    head["ActualSha256"] = hashlib.sha256(raw).hexdigest()
                else:
                    binding = body if key == archive else body["completenessManifest"]
                    digest = hashlib.sha256(key.encode()).hexdigest()
                    head["Metadata"]["sha256"] = binding["encryptedSha256"] = digest
                    if stamp in sorted(timestamps)[-2:]:
                        head["ActualSha256"] = digest
                        combined["RequiredActualSha256"].append(key)
            combined["Contents"].extend(part["Contents"])
            combined["Heads"].update(part["Heads"])
            combined["MetadataBodies"].update(part["MetadataBodies"])
        return args, combined

    def test_report_protects_exact_cutoff_newest_two_and_history(self):
        for stamps, expected in (
            (["20261104T145959Z", "20261104T150000Z", "20261104T150001Z",
              "20261109T150000Z", "20261203T120000Z", "20261204T120000Z"], ["20261104T145959Z"]),
            (["20261102T120000Z", "20261030T120000Z", "20261103T120000Z", "20261104T100000Z"],
             ["20261030T120000Z"]),
            (["20261001T120000Z"], []),
        ):
            args, data = self.retention_fixture(*stamps)
            data["Contents"].append(dict(Key=PREFIX + "/unrelated.dump.age", Size=0,
                                         LastModified=NOW.isoformat(), ETag="unrelated"))
            data["KeyCount"] += 1
            with self.subTest(stamps=stamps), contextlib.redirect_stdout(io.StringIO()) as output:
                MODULE.retention(args, data, NOW)
            report = json.loads(output.getvalue())
            self.assertIs(report["deletion_authorized"], False)
            self.assertEqual(report["informational_expiration_candidates_utc"], expected)
            self.assertNotIn("delete", report)
            self.assertNotIn(PREFIX, output.getvalue())

    def test_report_rejects_ambiguous_or_incomplete_evidence_without_output(self):
        args, original = self.retention_fixture("20261102T120000Z", "20261103T120000Z",
                                                 "20261203T120000Z", "20261204T120000Z")
        keys = list(original["Heads"])
        args.current_archive = keys[-3]
        args.marker_sha256 = original["Heads"][keys[-1]]["ActualSha256"]
        def missing(data, index):
            item = data["Contents"].pop(index)
            data["Heads"].pop(item["Key"])
            data["MetadataBodies"].pop(item["Key"], None)
            data["KeyCount"] -= 1

        for mutate in (
            lambda d: d.update(Name="other"), lambda d: d.update(Prefix="other/"),
            lambda d: d.update(KeyCount=11), lambda d: d.update(MaxKeys=10),
            lambda d: d.pop("IsTruncated"), lambda d: d.update(IsTruncated=True),
            lambda d: d.update(NextContinuationToken="more"), lambda d: d.update(StartAfter="old"),
            lambda d: d.update(Contents=[]), lambda d: d.update(RequiredActualSha256=[]),
            lambda d: d["Contents"][3].update(Key=keys[0]),
            lambda d: d["Contents"][3].update(Key=keys[3].replace("2026", "２０２６")),
            lambda d: d["Contents"][3].update(Key=PREFIX + "/nested/" + keys[3].split("/")[-1]),
            lambda d: d["Heads"][keys[3]].update(ETag="changed"),
            lambda d: d["Heads"][keys[4]].update(LastModified="2026-12-03T12:00:00Z"),
            lambda d: d["Heads"][keys[3]]["Metadata"].update(sha256="a" * 64),
            lambda d: d["Heads"][keys[-1]].update(ActualSha256="a" * 64),
            lambda d: d["MetadataBodies"][keys[2]].update(legacyField=True),
            lambda d: missing(d, 3), lambda d: missing(d, 4), lambda d: missing(d, 5),
            lambda d: (missing(d, 3), missing(d, 3)), lambda d: missing(d, -1),
        ):
            data = copy.deepcopy(original)
            mutate(data)
            with self.subTest(mutation=mutate.__code__.co_firstlineno), \
                    contextlib.redirect_stdout(io.StringIO()) as output, self.assertRaises(ValueError):
                MODULE.retention(args, data, NOW)
            self.assertEqual(output.getvalue(), "")

    def test_duplicated_archive_does_not_establish_a_distinct_point(self):
        args, data = self.retention_fixture("20261101T120000Z", "20261203T120000Z", "20261204T120000Z")
        old, new = list(data["Heads"])[3::3]
        digest = data["Heads"][old]["ActualSha256"]
        data["Heads"][new]["Metadata"]["sha256"] = data["Heads"][new]["ActualSha256"] = digest
        data["MetadataBodies"][new + ".metadata.json"]["encryptedSha256"] = digest
        with self.assertRaisesRegex(ValueError, "distinct"):
            MODULE.retention(args, data, NOW)

    def test_publish_report_rejects_partial_invalid_and_duplicate_fields(self):
        stamps = ["20261001T120000Z", "20261102T120000Z", "20261204T120000Z"]
        expected = MODULE.retention_report(stamps, NOW)
        command = [sys.executable, str(SCRIPT), "publish-report", "--current-archive",
                   f"tradepilot-postgres-{stamps[-1]}.dump.age"]
        valid = json.dumps(expected)
        for payload in (
            "", "{", "{}", '{"mode":"report-only",' + valid[1:],
            json.dumps(expected | {"point_count": 4}),
            json.dumps(expected | {"deletion_authorized": 0}),
            json.dumps(expected | {"informational_expiration_candidates_utc": [stamps[0], {}]}),
            json.dumps(expected | {"recovery_points_utc": stamps + [stamps[-1]]}),
            json.dumps(expected | {"recovery_points_utc": stamps + ["２０２６1204T120000Z"]}),
        ):
            result = subprocess.run(command, input=payload, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")
        result = subprocess.run(command, input=valid, capture_output=True, text=True, check=True)
        self.assertEqual(json.loads(result.stdout), expected)

    def test_no_uploader_deletion_and_invalid_modes_fail_before_storage(self):
        script = UPLOAD_SCRIPT.read_text()
        for forbidden in ("delete-object", "s3 rm", "s3 sync", "--delete", "retention.py"):
            self.assertNotIn(forbidden, script)
        with tempfile.TemporaryDirectory() as directory:
            archive, _, _ = self.write_local_triplet(directory)
            marker = Path(directory) / "called"
            fake = Path(directory) / "aws"
            fake.write_text('#!/bin/bash\ntouch "$MARKER"\nexit 91\n')
            fake.chmod(0o700)
            for mode in ("", "enforce", "ENFORCE", " disabled", "unexpected"):
                env = dict(PATH=directory + ":" + os.environ["PATH"], MARKER=str(marker),
                           TRADEPILOT_BACKUP_RETENTION_MODE=mode, TRADEPILOT_BACKUP_S3_BUCKET="synthetic",
                           AWS_ACCESS_KEY_ID="synthetic", AWS_SECRET_ACCESS_KEY="synthetic")
                result = subprocess.run(["bash", str(UPLOAD_SCRIPT), str(archive)], env=env, capture_output=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(b"RETENTION_MODE", result.stderr)
                self.assertFalse(marker.exists())


if __name__ == "__main__":
    unittest.main()
