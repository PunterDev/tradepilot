# Trusted NVD GitHub Actions Bootstrap

This design uses one protected NVD publisher and one credential-free pull
request scanner. It does not replace or enable the independent control
repository, the inactive CircleCI proof of concept, the OWASP approval process,
or application behavior.

## Trust model

`publish-verified-nvd.yml` runs only from protected `master` and must use the
`trusted-nvd-publisher` GitHub environment. The environment will contain
`NVD_API_KEY` only after a separate owner decision. Its update-only command is
created by `trusted_nvd_archive.py` from fixed source and never checks out pull
request code. It builds Dependency-Check `12.2.2` data, requires `odc.mv.db`,
rejects ingestion failures, writes a 24-hour manifest, uploads the archive, and
creates a GitHub provenance attestation.

`trusted-pr-dependency-check.yml` is evaluated from the protected default
branch through `pull_request_target`. Its first job uses a read-only token only
while it identifies the newest successful scheduled or manually dispatched
publisher run, validates the GitHub
artifact digest, run/workflow/repository identities, provenance attestation,
manifest, and safe extraction limits. It copies the verifier from the protected
`github.sha` checkout, records its SHA-256, and passes that exact file with the
verified package. The scanner verifies that hash and repeats the manifest/run
binding before it checks out the exact PR head. The scanner job has no NVD key
or GitHub token environment variables and uses `persist-credentials: false`;
untrusted PR content cannot replace the verifier before verification finishes.

The scanner captures the resolved internal PR head, compares it with the event
payload when present, rechecks that identity immediately before checkout, and
the separate trusted check-publisher job rechecks it after the scan. It creates
the `trusted-dependency-check` check only on the exact scanned SHA. A changed,
closed, retargeted, or external PR cannot receive a successful authoritative
check. This is distinct from the base-branch-associated workflow result created
by `pull_request_target`.

The scanner always uses `autoUpdate=false`, `failOnError=true`,
`failBuildOnCVSS=8`, and `failBuildOnUnusedSuppressionRule=true`. It requires
HTML, JSON, and SARIF reports and restores the actual scanner exit code after
uploading them.

## Preconditions

1. Keep the external CircleCI architecture unchanged. This bootstrap is not a
   CircleCI replacement.
2. Create GitHub environment `trusted-nvd-publisher`, restrict it to `master`,
   and require an owner reviewer if the plan supports required reviewers.
3. Add `NVD_API_KEY` only to that environment, never as a repository secret.
4. Permit the protected publisher schedule. A fresh successful run is needed
   before a PR can receive a trusted Dependency-Check result.
5. Configure a GitHub Actions event policy that explicitly permits the narrowly
   hardened `pull_request_target` workflow, if required by the repository plan.
6. Restrict manual publisher dispatch to protected `master`. The scanner rejects
   events that do not resolve to protected `master` before reading publisher
   metadata.
7. Configure the future required check by both context and GitHub Actions app
   identity after one hosted proof confirms the check is attached to the exact
   PR head. Do not treat a `pull_request_target` workflow result alone as that
   proof.

The publisher artifact retention is three days, but scanner acceptance remains
limited to 24 hours by the signed manifest and both verifier calls. Retention is
for diagnostics and recovery; it cannot make stale data eligible. GitHub
artifact digest validation, publisher-run identity, GitHub
provenance attestation, manifest SHA-256, and bounded duplicate-safe ZIP/TAR
extraction are all required; none alone is accepted as sufficient provenance.
The verifier rejects links, special files, duplicate entries, path traversal,
unexpected inventory, truncated content, oversized data, and excessive archive
expansion before creating the database directory.

Dependency-Check `12.2.2` receives the key only by the documented
`nvdApiKeyEnvironmentVariable` setting. The key is not placed in a Maven
command-line argument. A refresh must produce a non-trivial `odc.mv.db` and
fail without a complete update before an artifact can be published.

## Pinned Actions

The protected publisher and consumer pin third-party actions to reviewed
upstream commits: checkout v4.4.0
(`11d5960a326750d5838078e36cf38b85af677262`), setup-java v4.9.1
(`cf277c60eb25467037889841efdb72551f06f6c3`), upload-artifact v4.6.2
(`ea165f8d65b6e75b540449e92b4886f43607fa02`), download-artifact v4.3.0
(`d3f86a106a0bac45b974a628896c90dbdf5c8093`), and
attest-build-provenance v2.4.0 (`e8998f949152b193b063cb0ec769d69d929409be`).
The new frontend jobs additionally pin setup-node v4.4.0
(`49933ea5288caeca8642d1e84afbd3f7d6820020`). Existing Gitleaks and
Semgrep execution is unchanged.

## Environment cadence

The protected publisher runs at minute 23 every 12 hours and retains manual
`workflow_dispatch` recovery. Workflow-level concurrency permits one publisher
run at a time and uses `cancel-in-progress: false`, so a new schedule never
cancels a valid running refresh. GitHub may coalesce an older pending run when a
new run enters the same concurrency group; the running refresh remains intact.

Use a `trusted-nvd-publisher` environment restricted to protected `master` and
containing the NVD key only. The live environment inspected for D3.3 had one
custom `master` branch policy, no required-reviewer rule, and no administrator
bypass, so scheduled runs can start without an approval queue while remaining
branch-restricted. If a reviewer rule is added later, scheduled runs also wait
for approval. An unapproved or delayed run is visible as queued,
and scanners begin failing closed when the last manifest crosses 24 hours.
GitHub schedules can be delayed during load and are not a real-time guarantee.
Owners should investigate the first missed refresh and use the existing manual
dispatch only after verifying protected `master`, the credential metadata, and
that no equivalent refresh is running. Do not extend manifest freshness to
mask a missed or failed refresh.

The measured protected refresh on run `45896628143` took about 25 minutes and
produced a 124 MB artifact. At two runs per day, the expected publisher budget
is about 50 hosted runner minutes per day, 350 per week, or 1,500 per 30-day
month. Three-day retention yields roughly six steady-state artifacts, about
746 MB decimal (711 MiB), before GitHub compression/accounting differences.

## Ordinary security and frontend regression

`security-scans.yml` no longer invokes backend Dependency-Check. Backend
dependency enforcement belongs exclusively to the protected trusted scanner,
which has verified NVD data and no PR credentials. The ordinary workflow keeps
Gitleaks and Semgrep unchanged and adds an independent
`frontend-dependency-audit` job. That job installs the committed lockfile with
`npm ci --ignore-scripts`, runs the complete `npm audit --audit-level=high
--json` inventory, and preserves the original JSON report. A reusable validator
rejects duplicate JSON keys, malformed or incomplete reports, audit-service
error responses, inconsistent inventories and counts, invalid affected-package
records, and failed npm execution. It independently blocks high and critical
findings even if npm incorrectly exits zero. Low and moderate findings remain
nonblocking under the approved high-severity policy; the current release target
of zero findings at every severity is a separate release-candidate fact, not a
silent threshold change.

`frontend-regression.yml` is separate because it is a deterministic quality
gate with browser setup and a longer runtime, whereas `security-scans.yml` is a
security inventory. Combining them would make Gitleaks, Semgrep, and npm audit
wait for Playwright and would couple unrelated failure domains. The frontend
gate uses a clean Node 22 install and runs, in order: all 32 unit tests,
TypeScript validation, production build and prerender, SEO/structured-data/link
audits, then an explicit 22-file mocked Chromium inventory. It requires 154
passes, six environment-controlled skips, zero unexpected/flaky results, one
worker, and zero retries. Reviewed manifests bind every unit and Playwright
identity, source path, suite hierarchy, project, and expected outcome. The
validator also reconciles the filesystem inventory so a new mocked spec cannot
silently fall outside hosted coverage. Manifest changes are reviewed coverage
changes and are never regenerated from the report being validated. A focused
second step runs only the historical admin chart scenario twenty times with
five workers and zero retries, and validates repeat indexes 0 through 19.
A dedicated localhost port isolates the Vite server.
It has read-only contents permission and no secrets or production services.

The D3.3 independent review's serial browser run timed out in two late SEO
cases (152 passed, six skipped) even though the same reviewed suite had passed
in the implementation run. The D3.3.1 investigation found no source, test,
configuration, browser-version, or isolation difference that explains those
two timeouts; the recorded report duration was also inconsistent with the
observed wall-clock duration. One clean disposable qualification then completed
all 160 reviewed identities in about 156 seconds (154 passed, six approved
skips, zero unexpected or flaky results) using one worker and no retries. The
separate five-worker chart stress completed all 20 repeat indexes in about 38
seconds with no retries. The evidence therefore does not reproduce a persistent
application or test defect. No sleeps, timeout increases, retries, new skips,
test weakening, or global Playwright configuration changes were introduced;
future hosted failures remain fail-closed and must be investigated from their
uploaded native and identity-level reports.

For `pull_request`, the ordinary frontend workflow checks GitHub's synthetic
merge ref (`github.sha`), not by itself the exact PR head. The protected trusted
scanner and independent App result remain responsible for exact-head security
evidence. Before enforcement, the gate must verify the pull request's current
head and the merge-ref relationship rather than relabeling merge-ref quality
evidence as exact-head evidence.

The hosted mocked gate intentionally excludes
`account-survival-real-backend.spec.ts`. The five real-backend Playwright cases,
the Account Survival real-backend scenario, and ten Selenium cases remain
covered by the independently retained D4.1 local evidence. Moving those tests
to hosted execution requires a separately reviewed disposable backend/database
job and is outside this workflow correction.

An initial hosted frontend run is needed to measure its runner duration. Local
D4.1 evidence suggests budgeting 10–20 minutes per frontend-changing PR or
protected-branch push until hosted timings establish a tighter value. The
ordinary npm audit is expected to consume roughly 1–3 minutes per event.

## Independent control compatibility handoff

Control PR #3 and its uncommitted five-file remediation remain separate. D3.4
must correct these exact assumptions before activation:

1. Publisher packages are named `dependency-check-nvd-<publisher source SHA>`,
   not with the workflow run ID.
2. Publisher evidence may come from `workflow_dispatch` or `schedule`; every
   returned API object must still prove repository, workflow ID/path, protected
   `master`, source SHA, run ID, first attempt, success, artifact ownership,
   digest, attestation, manifest identity, and freshness.
3. The publisher workflow SHA-256 pin must identify the exact protected
   generation. The current protected generation is
   `98f4cc1b565818227939ff16c817e81befa38ee5886f127567e724145940bc05`.
   D3.3 changes that hash, so D3.4 must calculate and independently review the
   replacement only after the candidate is approved. Do not accept an arbitrary
   candidate hash or a permanent multi-hash allowlist.
4. The trusted consumer SHA-256 remains
   `717b46264464cff4d368f8a6a7ff94a259a98328a49f9a4eff64490fa39e1e46`.
   Its protected checkout, attestation, 24-hour freshness, thresholds, and
   exact-head publication behavior are unchanged by D3.3.

Two generations must be handled sequentially. Final pre-merge evidence uses the
currently protected publisher/consumer hashes and a fresh manual package.
After an authorized merge makes D3.3 protected `master`, verify the new workflow
bytes, run the newly protected publisher, and then update the control pin in a
separately reviewed D3.4 change. This avoids trusting candidate-controlled
workflow bytes and avoids a broad transition allowlist.

## Bootstrap and deployment sequencing

The consolidated release candidate may contain D3.3 because the current
protected consumer, not PR-controlled workflow code, produces its pre-merge
dependency evidence. The non-circular, continuously enforced sequence is:

1. Independently approve D3.3.
2. Integrate only the reviewed infrastructure bytes into the canonical candidate.
3. Complete and independently approve D3.4 against the current protected
   publisher generation.
4. Publish the final canonical candidate only with separate authorization.
5. Obtain fresh verified NVD evidence from the current protected manual publisher.
6. Run the protected trusted scanner against the exact final PR head.
7. Publish the independent GitHub App security result for that exact head and
   the trusted workflow identities on which it relies.
8. Configure the expected independent App check as a required `master` status
   check under separate D3.5 authorization.
9. Prove exact-head enforcement, including rejection of failed and missing checks.
10. Verify every other required release artifact and check.
11. Obtain explicit merge and production-change approval.
12. Merge only after all prerequisites are satisfied. The merge activates the
    schedule because GitHub schedules execute only from the default branch.
13. Verify the new protected publisher bytes, environment behavior, first
    scheduled/manual package, and trusted-consumer compatibility.
14. Complete the separately reviewed control pin transition to the new exact
    protected publisher hash. Keep future merges blocked while the pin does not
    match; never use a temporary unenforced window or broad hash allowlist.

No workflow changed here deploys the application. A future merge to `master`
does trigger the repository's protected-branch CI and can trigger external
GitHub integrations. Vercel already publishes PR previews and may publish
production from `master` depending on owner-managed project settings. No
repository deployment workflow establishes the backend provider's auto-deploy
setting. Before merge, owners must inspect Vercel and backend-provider production
branch settings, maintenance/rollback readiness, Flyway V031 authorization, and
the still-disabled Account Survival rollout. D3.3 itself does not authorize a
production deployment.

## OWASP policy and bootstrap limitation

The bootstrap deliberately supplies no suppression file. The December
16-tuple candidate stays inactive. Current protected `master` has no approved
original-eight policy artifact, so a later, separately reviewed policy merge is
required before an accepted exception can affect this scanner. Until then,
findings remain blocking.

The first bootstrap merge cannot honestly require a passing NVD scan because
the trusted data producer does not exist yet. It requires a recorded owner
authorization for this one infrastructure bootstrap, all other applicable
checks, intact deployment safeguards, and a post-merge publisher/consumer
verification before any product PR becomes merge-eligible.
