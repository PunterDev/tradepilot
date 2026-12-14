# TradePilot Production PostgreSQL Backup and Recovery

## Status

**Manual dispatch only.** The backup and monitor workflows have no recurring,
push or merge triggers. Existing activation variables cannot schedule them.
Every run needs separate authorization. The uploader cannot delete objects.
A prior one-time recovery verified application-scope structure only. Full
Supabase recovery remains unqualified.

## Architecture

Authorized manual GitHub Actions execution on `master` uses PostgreSQL 17 `pg_dump` to make
a custom-format (`-Fc`) logical backup. A long-lived read-only PostgreSQL
transaction exports one snapshot. The dump and every `public` table count each
import that exact snapshot before the holder commits. The runner verifies the
custom archive with `pg_restore --list`, encrypts it with an `age` public
recipient, and uploads the encrypted archive plus an encrypted table-count
manifest. The non-sensitive metadata binds both encrypted object SHA-256 values
to the exact archive; it never contains table names or counts. The workflow
verifies object size and checksum metadata after upload. A set is committed
only when the archive, encrypted completeness manifest, and metadata document
all exist. Metadata is uploaded last and binds the object names, sizes,
SHA-256 values, and immutable creation identity. Freshness checks download the
newest encrypted pair and recompute those SHA-256 values. They have only the
public age recipient, cannot inspect encrypted manifest contents, and are not a
substitute for decryption and restore verification.

```text
Supabase PostgreSQL --TLS verify-full--> GitHub Actions runner
  --pg_dump custom archive--> ephemeral runner storage
  --age public-key encryption--> encrypted .dump.age + encrypted completeness manifest
  --private S3-compatible upload + independent checksum verification--> off-site storage
```

The proposed default prefix is `tradepilot/production/postgres/`. Objects must
be private. The uploader needs list, put and get access only
in the dedicated `tradepilot-production-backups` bucket. Provider write tokens
may also confer delete access. No operator or workflow may exercise it under
this procedure. Prefix isolation is an application convention. The token must
exclude public ACL, bucket policy, account and unrelated bucket access.

## Included and excluded data

The logical dump is a full database dump visible to the configured PostgreSQL
role. It is not limited with `--schema`. A stock PostgreSQL 17 image is not a
complete Supabase recovery target because the dump can include Supabase-managed
schemas and extensions such as `supabase_vault`. For this environment, the
supported isolated verification is therefore an **APPLICATION-SCOPE RESTORE**:
only `public` is restored after the archive's `public` DDL is checked to prove
it has no reference to a managed Supabase schema or extension. The process
fails before target mutation when that proof fails.

The application-owned `public` scope includes rows, indexes, constraints,
sequences, functions, RLS configuration/policies, and Flyway history; it
protects user accounts, trading accounts, trades, imports, journals, billing
records, and Account Survival records. It does **not** recover Supabase
platform schemas (`auth`, `extensions`, `graphql`, `graphql_public`,
`pgbouncer`, `realtime`, `storage`, `supabase_migrations`, and `vault`), their
extension definitions, cluster roles, platform configuration, or service
behavior. A complete Supabase-platform restore requires a verified
Supabase-compatible recovery target and separate approval.

It does not include PostgreSQL cluster roles, Supabase-managed platform
configuration, Auth/Storage objects outside the dumped database, Stripe data,
Render/Vercel configuration, GitHub data, or other third-party service data.
This is a logical backup, not Supabase point-in-time recovery.

TradePilot currently authenticates through application-owned `public.users`,
password hashes, token records, and application JWT configuration rather than
Supabase Auth. Public-schema recovery includes the database state for that
customer identity model, but the JWT signing secret and Render configuration
must be recovered separately. If Supabase Auth is adopted, `auth` becomes a
separate mandatory recovery component; this backup does not cover it.

## Activation and retention

- Both workflows support manual dispatch only. The backup workflow always
  sets `TRADEPILOT_BACKUP_RETENTION_MODE=disabled` and
  `TRADEPILOT_BACKUP_RETENTION_DAYS=30`. The one-time routine package also
  requires disabled mode. No retention variable enables remote deletion.
- Direct uploader use defaults to `disabled` and 30 days when unset. Explicit
  empty values, `enforce`, unknown modes and day values other than `30` fail
  before any storage request. Direct `report-only` still uploads a backup and
  needs separate approval. For an assessment without upload, the inventory
  helper supports `retention` with a bucket, canonical prefix and 30-day policy.
  Set the prefix to `tradepilot/production/postgres` without a trailing slash.
  Reading stored objects also requires separate authorization.
- Informational candidates are strictly older than 30 × 24 hours from the
  canonical UTC creation time. Exactly 30 days remains protected. Always
  exclude the newest two distinct complete points and November 2, 2026.
  Reports contain UTC identities only and never authorize deletion.
- Require one complete page with matching bucket, prefix, count, object
  identities, sizes and timestamps. Require distinct encrypted companion digests.
  Reject duplicate fields, timestamp aliases,
  nested backup keys, incomplete sets and invalid markers, including incompatible
  historical metadata. Preserve the original objects for manual reconciliation.
  Ordinary unrelated keys cannot become expiration candidates.
- Reporting after upload requires the exact new marker and both companions
  in the newest verified triplet. Only the newest two complete points receive
  encrypted-pair byte checks. Candidate integrity is metadata-only. Same-size
  corruption can go undetected. A report describes observations during collection,
  with no guarantee about later changes. A failed report can follow an upload.
  Stop and reconcile the destination before any further operation.
- Upload checks for collisions before writing. This check cannot exclude
  a competing writer. Keep exclusive destination control and independent
  readback as operational prerequisites.
- Freshness fails unless a complete, identity-consistent triplet exists and its
  trusted creation time is no older than 36 hours. Touching or copying an old
  object does not change that creation time. A newer partial or invalid
  identity also fails the check.
- Verification accepts metadata documents no larger than 16 KiB, encrypted
  archives no larger than 6 GiB, and encrypted completeness manifests no larger
  than 64 MiB. It keeps a 2 GiB temporary-disk reserve, hashes in 1 MiB chunks,
  uses a 10-second connection timeout, 120-second provider read timeout, three
  bounded provider attempts, five-minute per-download limit, and eight-minute
  overall inventory-verification deadline. Provider JSON stdout is drained
  concurrently with stderr and is limited during execution to 4 MiB; diagnostic
  stderr is independently limited to 64 KiB. Exceeding either bound terminates
  the provider process group without retaining provider response contents.
  Before the first provider upload, the same verifier rejects an archive,
  manifest, or metadata file over its established limit and proves the metadata
  size and SHA-256 bindings. These bounds fit inside the 30-minute workflow
  limit and bound provider memory and temporary-disk use. They are activation
  limits, not claims about the unknown production database size or the extra
  space needed to create, decrypt, and restore a backup. A larger legitimate
  backup requires a separately reviewed limit/runner-storage change and a
  repeated restore test.

Do not activate provider lifecycle rules. Destructive retention requires separate
owner authorization, a reviewed implementation and qualification of conditional
deletion, exclusive destination coordination, byte integrity and recovery from
partial or ambiguous deletion. Preserve all objects pending that decision.

## Required GitHub configuration

Create a protected GitHub Environment named `production-backup`, restrict its
approval/access to the repository owner and named recovery operators, and place
all production secrets there. The workflow is master-only and also requires the
repository variable `TRADEPILOT_PRODUCTION_BACKUP_ENABLED=true`. Keep that
variable unset or false until every activation item below is approved.

Create a separate master-restricted environment named
`production-backup-monitor`. It contains only the bucket name and dedicated R2
Object Read credentials. It must not contain database credentials, the backup
Object Read & Write credential, or any private age identity. Keep the stronger
review and owner-authorization requirements on `production-backup`.

Secrets, names only:

- `TRADEPILOT_BACKUP_PGHOST`
- `TRADEPILOT_BACKUP_PGPORT`
- `TRADEPILOT_BACKUP_PGDATABASE`
- `TRADEPILOT_BACKUP_PGUSER`
- `TRADEPILOT_BACKUP_PGPASSWORD`
- `TRADEPILOT_BACKUP_PGSSLROOTCERT_BASE64`
- `TRADEPILOT_BACKUP_AGE_RECIPIENT`
- `TRADEPILOT_BACKUP_S3_BUCKET`
- `TRADEPILOT_BACKUP_S3_ACCESS_KEY_ID`
- `TRADEPILOT_BACKUP_S3_SECRET_ACCESS_KEY`

Monitor-environment secrets, names only:

- `TRADEPILOT_BACKUP_S3_BUCKET`
- `TRADEPILOT_BACKUP_MONITOR_S3_ACCESS_KEY_ID`
- `TRADEPILOT_BACKUP_MONITOR_S3_SECRET_ACCESS_KEY`

Repository variables, names only:

- `TRADEPILOT_PRODUCTION_BACKUP_ENABLED`
- `TRADEPILOT_PRODUCTION_BACKUP_SCHEDULE_ENABLED`
- `TRADEPILOT_BACKUP_S3_PREFIX`
- `TRADEPILOT_BACKUP_S3_REGION`
- `TRADEPILOT_BACKUP_S3_ENDPOINT_URL`

Use the Supabase direct database connection or its session pooler only when
Supabase confirms the chosen endpoint supports a full logical dump. Do not use
transaction pooling for `pg_dump`. The workflow requires `verify-full` TLS and
an approved CA root certificate; it does not accept `sslmode=require` as a
substitute for certificate/hostname verification.

Before activation, run the separately approval-gated
`scripts/backup/production-connectivity-preflight.sh` exactly once against the
configured endpoint. It requires
`TRADEPILOT_PRODUCTION_CONNECTIVITY_PREFLIGHT_APPROVED=yes`, PostgreSQL 17,
`verify-full` TLS, a read-only `SELECT 1`, and a temporary schema-only custom
archive validated by `pg_restore --list`; it deletes that archive on exit. The
default connection timeout is 15 seconds. Supabase currently recommends a
direct connection for `pg_dump`; its session pooler is the IPv4 fallback, while
transaction pooling is unsuitable. The approved preflight is the evidence that
the configured endpoint works for this workflow.

Record whether backup uses the Supabase direct connection or session pooler,
and separately classify the Render/Flyway endpoint. Transaction pooling is
prohibited for the snapshot-holding backup and is not an assumed-safe Flyway
endpoint.

## Encryption and key custody

The workflow receives only an `age` **public recipient**. It cannot decrypt
backups. Store the private identity outside GitHub and the repository, in an
approved encrypted password manager or hardware-backed/offline recovery
location. Document two authorized recovery operators and a key-loss escalation
path before enabling production automation. Rotate the storage credential and
age recipient through a controlled change; retain the former private key until
all backups encrypted to it expire.

Manual custody action: save a second protected copy of
`~/.config/tradepilot-backup/age-identity.txt` as an encrypted password-manager
attachment or on encrypted offline media. Do not paste its contents into chat,
issue trackers, repositories, GitHub secrets, or shell history. An authorized
recovery operator must verify access to that second copy before activation.

Cloudflare R2 is a compatible low-cost option because it supports S3 APIs and
does not charge egress in its standard model; a private existing S3 bucket is
also acceptable. No provider, bucket, account, subscription, or billable
resource was created by this change. Before activation, verify account-wide
storage and request headroom at $0 additional spend. With deletion prohibited,
storage can grow beyond 30 days without a fixed bound. Count historical and incomplete objects, new
encrypted triplets, metadata reads, verification downloads and other account
usage. Recheck billing headroom and actual staged size before any authorized
upload. Do not assume a 30-day storage cap. Cost remains **UNVERIFIED**.

## Restore runbook

1. Obtain explicit incident/recovery approval and provision a new, isolated,
   disposable PostgreSQL 17 target. Never restore over Supabase production.
   The local verification launcher uses Docker `--network none`, publishes no
   database port, and reaches PostgreSQL only through `docker exec`; it never
   copies the age identity or R2 credentials into the container.
2. Download the encrypted `.dump.age` and its `.metadata.json` from the private
   backup prefix using a recovery operator credential.
3. Provide the approved private `age` identity file only to the isolated
   recovery environment.
4. Set `TRADEPILOT_RESTORE_CONFIRM_DISPOSABLE=yes`,
   `TRADEPILOT_RESTORE_SCOPE=application-public`, and the target connection
   variables. Run `scripts/backup/restore-verify.sh`. This labels and verifies
   the result as an APPLICATION-SCOPE RESTORE; it is not a complete Supabase
   restore.
5. The script verifies encrypted SHA-256, decrypts into temporary storage,
   validates the archive, refuses a target containing any user-managed schema,
   relation, function, type, or non-default extension, validates that the
   `public` archive DDL has no managed-schema/extension dependencies, verifies
   the encrypted completeness manifest is bound to the archive, restores
   with `pg_restore --schema=public --strict-names --exit-on-error`, validates
   the recovered public structural counts, exact sequence names and ownership
   (including identity sequences), non-advancing restored sequence state,
   required application tables and Flyway history, all encrypted snapshot-bound
   `public` table counts, and all foreign keys are validated. Missing, altered,
   or mismatched completeness manifests fail the application-scope verification
   closed before it can be reported complete.
6. Capture the restore result in the recovery record. The existing isolated
   APPLICATION-SCOPE verification completed in four seconds after its local
   inputs were ready. It excludes approval, credential retrieval, encrypted
   download, target provisioning, investigation, and application recovery, so
   it is **not** an incident RTO. Measure and approve full incident RTO only
   from a representative recovery exercise.

Never pass the private key, password, or connection URL as a command argument.
Use environment injection from an approved secret manager and remove temporary
plaintext files at process exit, including failures.

## Monitoring and incident handling

The manual `production-db-backup-monitor.yml` workflow checks the latest complete
set against a 27-hour early-warning limit. The backup retains its 36-hour stale
gate. No automatic missed-run detection is active in this revision.
The monitor uses the separate
master-restricted `production-backup-monitor` environment and a bucket-scoped
Object Read credential.

The two workflows deliberately use separate non-canceling concurrency groups.
GitHub concurrency permits at most one pending run per group and may replace a
pending run; sharing a group could therefore replace a pending backup with a
monitor, or starve monitoring after repeated events. Instead, the monitor
recognizes only a metadata-less archive/manifest identity modified within the
last 45 minutes as an active metadata-last upload. It does not qualify that
identity as a recovery point and still requires an older complete recovery
point within 27 hours. After 45 minutes the partial identity is abandoned and
fails monitoring. A committed malformed identity fails immediately.

When dispatched, GitHub Actions can report job failures and cancellations.
The manual monitor can reveal a newer partial upload or stale backup.
Arrange independent monitoring before any recurring activation.

**PENDING OWNER CONFIGURATION:** route failed-workflow notifications to the
named primary recovery operator and secondary backup operator. The primary
acknowledges the alert in the approved operational record, records the last
known complete identity, and starts triage. If unacknowledged after 30 minutes,
the secondary contacts the primary through the approved route. At 60 minutes,
or at the 36-hour threshold, escalate to the repository owner. Repeated alerts
for one backup identity are one incident; append later retries rather than
silencing them. Test the route without production data before activation.
No live notification delivery has yet been demonstrated.

Until a separately approved independent mechanism exists, the primary recovery
operator performs one daily freshness check outside GitHub Actions with the
dedicated R2 Object Read credential. The operator records the newest metadata
identity, confirms all three private objects exist, records the UTC check time,
and acknowledges the result in the operational record. Any missing, partial,
invalid, or older-than-27-hours set follows the same 30/60-minute escalation.
This manual R2 check is intentionally independent of GitHub execution and
notification availability; it is not a substitute for a restore rehearsal.

The normal target RPO is **24 hours**, subject to successful daily runs. A
missed execution can exceed it before the 36-hour stale threshold. The approved
application-public RTO target is **two hours**. Both targets require operational
measurement. A local restore cannot establish production recovery time.

Measure RTO from incident approval through credential and key retrieval,
triplet download and validation, PostgreSQL 17 target provisioning, decryption,
restore, Flyway history/checksum validation, application smoke tests, Stripe
reconciliation, configuration recovery, owner sign-off, and restored customer
access. Record each timestamp and manual wait. PITR is unavailable unless
separately enabled and verified at the provider level.

## Synthetic verification and production activation

The scripts have shell syntax, automatic Python discovery, complete-triplet
freshness, retention reporting, workflow guard, checksum and local cleanup
tests. `scripts/backup/tests/synthetic-backup-restore.sh` runs the
actual dump/encrypt/decrypt/restore flow against disposable local PostgreSQL
17 containers. Its `TRADEPILOT_BACKUP_SYNTHETIC_TEST_MODE=true` permits
`sslmode=disable` only for loopback test containers; the production workflow
does not set it and remains locked to `verify-full`. A full synthetic
PostgreSQL 17 backup/encrypt/decrypt/restore test is required in CI or an
approved isolated environment before activation.
Production verification is deliberately blocked until a private destination,
age recipient, database connection details, restore owner, and access-controlled
recovery target are approved. The protected recovery identity must have a
separately retrievable protected copy; verify its location and access through
the recovery operator process without reading, printing, uploading, or storing
the identity in this repository.

### Activation checklist

1. Owner approves a private S3-compatible bucket and its expected cost.
2. Bucket public access is disabled; dedicated-bucket least-privilege
   credentials are created and recovery read access is limited to named
   operators.
3. Two authorized recovery operators and private-key custody are recorded.
4. Supabase confirms the selected direct/session endpoint supports `pg_dump`
   with `verify-full` TLS; transaction pooling is not selected.
5. Backup secrets/variables are configured in protected `production-backup`,
   while monitor bucket/read-only secrets are configured only in the
   master-restricted `production-backup-monitor` environment. Verify
   whether repository visibility and plan support required reviewers and
   disabled administrator bypass. If unavailable, require a dated owner
   approval, exact-master verification, and a second operator observing the
   manual run.
6. A synthetic end-to-end restore passes.
7. A current-format production backup, including its encrypted snapshot-bound
   completeness manifest, is created to the approved private destination and
   restored only into an approved, access-controlled non-production target.
8. The owner records retention, backup size/cost, RPO acceptance, measured RTO,
   the tested alert route and the restore result. Keep recurrence disabled.

The workflow requires the general enable variable even for manual dispatch,
but every manual dispatch is forced to `TRADEPILOT_BACKUP_RETENTION_MODE=disabled`
by the workflow. GitHub expression string equality is case-insensitive, so the
job-level condition is only a preliminary filter. The first step performs
case-sensitive Bash comparisons for the exact protected ref, event, activation
variables, and manual confirmation before checkout or any credential-consuming
operation. Manual monitor dispatch requires the exact master ref and both
enable variables exactly `true`. It has no recurring trigger.

A separately authorized one-time backup follows these steps.

1. Record both variables' prior states and confirm
   `TRADEPILOT_PRODUCTION_BACKUP_SCHEDULE_ENABLED` is unset or exactly `false`.
2. Verify the exact protected-master SHA, owner authorization, protected
   `production-backup` environment, endpoint classification, recipient, private
   destination, recovery-key access, and disposable restore target.
3. Temporarily set only `TRADEPILOT_PRODUCTION_BACKUP_ENABLED=true`.
4. Dispatch from `master` with `confirm_production_backup=true`. No schedule
   exists in this revision.
5. Observe environment approval and record the exact run. Manual execution is
   retention-disabled even if the repository retention variable says enforce.
6. On success, failure, cancellation, owner interruption, or timeout, restore
   the general variable to its prior disabled/unset state and verify no queued
   scheduled backup is eligible. Perform the secured isolated restore before
   accepting the rehearsal.

Restoring recurrence requires separate owner approval and a reviewed workflow
change for the exact release revision, including the monitor. Before enabling
anything, inspect older queued runs, operator access, restore evidence,
independent freshness checks, alert routing and cost. Keep destructive cleanup
disabled even if recurrence later qualifies. No live variable state is inferred
from this file.

## Recovery boundaries and migration checks

Application-public recovery must compare every `flyway_schema_history` version
and checksum with the approved release before serving traffic. V031 creates
durable Account Survival evaluation history. Restoring an older backup loses
every evaluation and application write after the backup creation time;
re-running migrations can recreate schema but cannot recreate customer or audit
data. The owner must explicitly accept that loss window.

This runbook does not restore Supabase Auth or Storage objects, Supabase project
configuration, Stripe's authoritative payment/subscription state, external
indexes, Render secrets/services, Vercel settings/domains, or GitHub
configuration. Stripe must be reconciled from provider records and webhook
history. Complete Supabase-platform recovery must not be inferred from a
successful application-public PostgreSQL restore.

Keep two independently protected copies of the private age identity and name a
primary and secondary recovery operator. Before rotating recipients, prove the
intended operator can decrypt a synthetic artifact. Retain each old identity
until every backup encrypted to it has expired or been separately retired.

## Owner configuration record

Before any production execution, record evidence for every item without
copying secret values into the record:

1. Cloudflare token is restricted to Object Read & Write for the one private R2
   bucket; account administration and unrelated buckets are excluded. The
   separate monitor token is Object Read for that bucket only.
2. Primary recovery owner and secondary backup/recovery owner are named, have
   accepted responsibility, and know the acknowledgment/escalation procedure.
3. Two independently protected copies of the private age identity exist.
4. The intended recovery operator has demonstrated access by decrypting a
   synthetic artifact; secret existence alone is not recovery evidence.
5. `production-backup` environment policy, available reviewer controls, and
   administrator-bypass behavior are captured. If the plan lacks enforcement,
   capture the compensating dual-operator approval record.
6. The production backup database endpoint is classified as direct or session
   pooler and has passed the separately approved PostgreSQL 17 preflight.
7. The Render/Flyway endpoint is separately classified and proven compatible
   with migration session requirements.
8. Alert destination, primary acknowledgment location, secondary route,
   30/60-minute escalation, retry behavior, duplicate handling, and the daily
   out-of-GitHub R2 freshness record are tested.
9. Owner accepts the 24-hour target RPO, 36-hour stale threshold, and proposed
   two-hour application-public RTO pending a measured rehearsal.
10. One-time production backup authorization identifies the exact master SHA,
    approver, protected environment, retention-disabled mode, start/end time,
    and immediate enable-variable rollback.
11. Future recurring activation requires a separate reviewed change, schedule
    ownership and a dedicated monitor policy. Enforcement is separately blocked.

## Decision

**NO-GO for production backup activation** until every activation item is
complete and a current-format real encrypted production backup has passed
secured restore verification. The prior successful recovery remains valid
structural evidence, but it predates the snapshot-bound completeness manifest
and cannot prove that newer control. The design itself makes no production
change.
