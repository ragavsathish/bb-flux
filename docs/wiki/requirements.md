# User and System Requirements (Discovery Draft)

Grounded in [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../raw/sources/2026-12-06-initial-reconciler-notes.md),
[`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../raw/interviews/2026-12-06-owner-bootstrap-intent.md),
[`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../raw/interviews/2026-12-06-owner-privilege-boundary.md),
[reconciliation-and-state.md](reconciliation-and-state.md), and
[fleet-and-profiles.md](fleet-and-profiles.md), and correlated to
[`docs/architecture/event-storming.md`](../architecture/event-storming.md).

Items marked *(pending `Q#`)* depend on resolving the corresponding red hotspot
in [problem-statements-and-tensions.md](problem-statements-and-tensions.md)
before being frozen into executable `docs/plan/` slices.

---

## 1. User Requirements (`UR`)

- **UR-01 — Skip redundant work on unchanged revisions:** As a fleet operator,
  I want scheduled reconciliation to exit quickly as a no-op when the desired
  state revision has not changed and the machine is already ready, so background
  runs stay fast and quiet.
- **UR-02 — Inspect machine health at a glance:** As a fleet operator, I want a
  one-line status command showing readiness, suspension, last applied revision,
  managed file count, last reconciliation time, and any error, both locally and
  across remote machines in my fleet.
- **UR-03 — Remove orphaned managed files automatically:** As a fleet operator,
  I want removing a managed file declaration from desired state to automatically
  delete the orphaned file on the next reconciliation without touching unmanaged
  files.
- **UR-04 — Pause and resume background convergence safely:** As a fleet
  operator, I want to suspend and resume background reconciliation via a durable
  flag so I can experiment locally without editing host scheduler configuration.
- **UR-05 — Force drift repair on demand:** As a fleet operator, I want to force
  a reconciliation pass without creating a new upstream commit so I can immediately
  repair local drift or converge after local experiments.
- **UR-06 — Manage a heterogeneous personal fleet under one consistent name:**
  As a fleet operator, I want one consistent fleet identifier across all
  operational surfaces and profile-filtered resource declarations so multiple
  machines (and future OS additions) share one repository cleanly.
- **UR-07 — Bootstrap any machine idempotently:** As a fleet operator, I want
  to bootstrap a brand-new or partially configured machine using the same
  declarative reconciliation loop and re-run it any number of times without
  duplicating mutations or breaking existing state.
- **UR-08 — Keep automated bootstrap and reconciliation strictly unprivileged:**
  As a fleet operator, I want automated bootstrap and background reconciliation
  to run strictly in standard user scope with zero privilege escalation, keeping
  any elevated administrative actions explicitly manual.
- **UR-09 — Parameterize declarative files with untracked machine-local variables:**
  As a fleet operator, I want to substitute named template placeholders from
  catalog defaults merged with an untracked machine-local override file so
  private hostnames, account names, and local paths stay out of the shared
  desired-state repository.
- **UR-10 — Converge user-scope directories, permissions, and shared-file lines safely:**
  As a fleet operator, I want to declare user-scope directories with explicit
  permissions, managed files with explicit permissions, and single-line entries
  in shared user-owned files (pinned at the top or appended at the bottom)
  without clobbering unmanaged content.
- **UR-11 — Converge secondary user-space tool bundles and idempotent commands:**
  As a fleet operator, I want to converge unprivileged user-space tool-bundle
  directories and unprivileged check-then-apply commands idempotently inside the
  same reconciliation loop.
- **UR-12 — Separate automated unprivileged pull from interactive elevated push:**
  As a fleet operator, I want automated background pull to stay strictly
  unprivileged while elevated administrative steps live in a dedicated manual
  push catalog executed only when I explicitly invoke an interactive push
  workflow (locally or against a named remote machine).
- **UR-13 — Verify reconcilers end-to-end inside a realistic multi-machine simulation world:**
  As a fleet operator and verification engineer, I want a self-contained,
  realistic two-machine external integration harness (using real local network
  daemons and protocols wherever possible plus stateful OS-boundary simulators)
  that verifies any compliant reconciler against the real catalog and rejects
  sabotaged implementations without leaking processes or credentials.
- **UR-14 — Manage user-scope background jobs declaratively without raw markup:**
  As a fleet operator, I want to declare recurring unprivileged user background
  jobs (such as a customizable 30-minute desktop sidebar notification) as
  structured catalog data without hand-writing raw scheduler markup, with
  idempotent reload on edits and automatic unload on removal.
- **UR-15 — Compose convergence from ordered, privilege-separated drop-in units:**
  As a fleet operator, I want convergence tasks to live as small, ordered,
  self-contained drop-in units split strictly between unprivileged pull units
  and explicit elevated push units, each exposing a uniform tri-state readiness
  check (`converged`, `drifted`, `not-applicable`) and idempotent apply action,
  so the core reconciler stays minimal and adding a new tool or machine role
  never requires adding another hardcoded converger.
- **UR-16 — Support heterogeneous operating system families and hardware-gated units:**
  As a fleet operator, I want unprivileged enrollment to generate the native
  user-scope periodic scheduler for each supported operating system family, and
  I want hardware-specific elevated push units to self-skip cleanly when the
  required hardware or operating system family is absent while converging
  resiliently when present.
- **UR-17 — Preserve verification invariants across heterogeneous host platforms:**
  As a fleet operator and verification engineer, I want reconciliation and
  verification checks to behave deterministically across operating system
  families — preserving canonical path resolution, special file permission bits,
  and portable service discovery without false positives or platform lock-in.

---

## 2. Draft System Acceptance Criteria (`SR`)

| ID | Criterion | Grounding | Open Hotspot |
|---|---|---|---|
| **SR-01** | Default status on a fresh machine reports `ready = false`, `suspended = false`, empty inventory, revision `none`, and timestamp `never`. | `UR-02`, [reconciliation-and-state.md](reconciliation-and-state.md) | — |
| **SR-02** | When `suspended = true` and `force = false`, reconciliation exits cleanly without fetching upstream or mutating disk, and emits a suspended notice. | `UR-04`, [reconciliation-and-state.md](reconciliation-and-state.md) | — |
| **SR-03** | Non-suspended (or forced) reconciliation performs a fast-forward upstream sync; on sync failure, status records `ready = false`, error text, and timestamp, preserves prior inventory and `last-applied-rev`, and exits non-zero. | `UR-01`, `UR-02`, [reconciliation-and-state.md](reconciliation-and-state.md) | — |
| **SR-04** | When fetched revision equals `last-applied-rev`, `ready = true`, and `force = false`, reconciliation emits a no-op notice and skips convergence and pruning. | `UR-01`, [reconciliation-and-state.md](reconciliation-and-state.md) | Pending `Q2` (drift interval) |
| **SR-05** | When `force = true`, reconciliation runs even if suspended or already at `last-applied-rev`. | `UR-05`, [reconciliation-and-state.md](reconciliation-and-state.md) | Pending `Q7` (preserve vs. clear suspend) |
| **SR-06** | Only resources whose profile set includes the machine's active profile are evaluated and added to the machine's target inventory. | `UR-06`, [fleet-and-profiles.md](fleet-and-profiles.md) | Pending `Q3`, `Q4` |
| **SR-07** | Every file path present in the prior persisted inventory and absent from the new profile-filtered file inventory is deleted from disk (if it exists) and logged as pruned. | `UR-03`, [reconciliation-and-state.md](reconciliation-and-state.md) | Pending `Q5`, `Q6` |
| **SR-08** | Paths never tracked in persisted inventory are never removed by orphan pruning. | `UR-03`, [reconciliation-and-state.md](reconciliation-and-state.md) | — |
| **SR-09** | On successful convergence and pruning, persisted status records `ready = true`, `last-applied-rev = rev`, `last-attempted-rev = rev`, updated `inventory`, timestamp, and `error = nil`. | `UR-02`, [reconciliation-and-state.md](reconciliation-and-state.md) | Pending `Q5` |
| **SR-10** | On convergence or pruning error, persisted status records `ready = false`, `last-attempted-rev = rev`, timestamp, and error message, without advancing `last-applied-rev`, and exits non-zero. | `UR-02`, [reconciliation-and-state.md](reconciliation-and-state.md) | Pending `Q5` |
| **SR-11** | `suspend` and `resume` persist `suspended = true` / `false` while preserving all other status fields. | `UR-04`, [reconciliation-and-state.md](reconciliation-and-state.md) | — |
| **SR-12** | Local working tree path, deploy credential name, state directory, and background job label all derive from the single canonical fleet identifier. | `UR-06`, [fleet-and-profiles.md](fleet-and-profiles.md) | Pending `Q1` |
| **SR-13** | Running bootstrap or forced reconciliation twice in succession against the same revision produces zero net changes on the second pass (`apply(apply(state)) == apply(state)`). | `UR-07`, [reconciliation-and-state.md](reconciliation-and-state.md) | Pending `Q3`, `Q8` |
| **SR-14** | Re-running bootstrap after an interrupted initial bootstrap converges cleanly to the same ready state without manual cleanup or duplicate artifacts. | `UR-07`, [reconciliation-and-state.md](reconciliation-and-state.md) | Pending `Q5`, `Q8` |
| **SR-15** | Automated bootstrap and background reconciliation execute entirely within unprivileged user scope without invoking administrative elevation; any privileged operation is rejected from unattended runs and left strictly manual. | `UR-08`, [reconciliation-and-state.md](reconciliation-and-state.md) | Resolved (`Q9`) |
| **SR-16** | Template placeholders in managed content resolve from catalog variable defaults overlaid with an untracked machine-local override file; missing, empty, or unreplaced placeholder tokens fail pre-flight validation before any write. | `UR-09`, [`raw/sources/2026-12-06-owner-full-setup-edn.md`](../../raw/sources/2026-12-06-owner-full-setup-edn.md) | — |
| **SR-17** | Managed directories and files enforce home-directory containment and converge optional permission modes idempotently without exposing secrets or escaping user scope. | `UR-10`, [`raw/sources/2026-12-06-owner-full-setup-edn.md`](../../raw/sources/2026-12-06-owner-full-setup-edn.md) | — |
| **SR-18** | Managed line declarations insert exact lines at top or bottom of a shared user file without overwriting unmanaged lines, remain idempotent on re-run, and prune only the removed line without deleting the file. | `UR-10`, [`raw/sources/2026-12-06-owner-full-setup-edn.md`](../../raw/sources/2026-12-06-owner-full-setup-edn.md) | — |
| **SR-19** | User-space tool-bundle directories and check-then-apply commands execute strictly inside unprivileged user scope, skip apply when check succeeds, and fail pre-flight if elevated execution is requested in automated resources. | `UR-11`, `UR-08`, [`raw/sources/2026-12-06-owner-full-setup-edn.md`](../../raw/sources/2026-12-06-owner-full-setup-edn.md) | — |
| **SR-20** | Elevated administrative steps declared in the dedicated manual-push section never run during and never block automated pull; they are previewed read-only or executed only via an explicit interactive operator push command (locally or targeting a named remote host). | `UR-12`, `UR-08`, [`raw/sources/2026-12-06-owner-full-setup-edn.md`](../../raw/sources/2026-12-06-owner-full-setup-edn.md) | — |
| **SR-21** | The external integration world harness uses real unprivileged local daemons and protocols (upstream catalog repository, loopback remote-shell server, live identity-agent socket, authenticated local network secret-store service) paired with stateful per-host boundary simulators, with zero in-process mocks inside the system-under-test. | `UR-13`, [`raw/interviews/2026-12-07-owner-world-harness.md`](../../raw/interviews/2026-12-07-owner-world-harness.md) | — |
| **SR-22** | Every harness run enforces per-session elevation isolation, zero credential leakage across all audit logs and host trees, and complete teardown of all ephemeral daemons and temporary workspaces on normal or failure exit (with optional keep-on-exit workspace inspection). | `UR-13`, [`raw/interviews/2026-12-07-owner-world-harness.md`](../../raw/interviews/2026-12-07-owner-world-harness.md) | — |
| **SR-23** | The harness supports pluggable system-under-test targeting and proves soundness by passing a compliant reconciler while exiting non-zero against sabotaged reconciler mutants that leak secrets, break idempotency, omit transport option separators, or ignore fault injection. | `UR-13`, [`raw/interviews/2026-12-07-owner-world-harness.md`](../../raw/interviews/2026-12-07-owner-world-harness.md) | — |
| **SR-24** | Declarative user-scope background job records render deterministic scheduler manifests inside user home from structured data with variable expansion, refusing invalid labels, schedules, home-escaping paths, or elevation wrappers pre-flight. | `UR-14`, [`raw/interviews/2026-12-07-owner-scheduled-user-jobs.md`](../../raw/interviews/2026-12-07-owner-scheduled-user-jobs.md) | — |
| **SR-25** | Converging an unchanged, already-loaded user background job is a strict no-op, while updating its schedule, arguments, or local variables atomically rewrites the manifest and reloads the job once. | `UR-14`, [`raw/interviews/2026-12-07-owner-scheduled-user-jobs.md`](../../raw/interviews/2026-12-07-owner-scheduled-user-jobs.md) | — |
| **SR-26** | Removing a managed user background job from the catalog or switching profiles automatically unloads it from the user scheduler and deletes its manifest using persisted job inventory without touching unmanaged jobs. | `UR-14`, [`raw/interviews/2026-12-07-owner-scheduled-user-jobs.md`](../../raw/interviews/2026-12-07-owner-scheduled-user-jobs.md) | — |
| **SR-27** | Ordered drop-in pull units expose a tri-state readiness check (`converged`, `drifted`, `not-applicable`), run apply only on drift, support optional orphan pruning on profile exclusion, and fail pre-flight on unsafe unit identifiers, repository-escaping symlinks, missing declared variables, or any elevation request. | `UR-15`, `UR-08`, [fleet-and-profiles.md](fleet-and-profiles.md) | — |
| **SR-28** | Unprivileged machine enrollment selects the native user-scope periodic scheduler for the host operating system family, derives every definition path and identifier from the canonical fleet name, activates idempotently when a user scheduler session is present, and performs zero mutations on repeat runs. | `UR-16`, `UR-06`, [fleet-and-profiles.md](fleet-and-profiles.md) | — |
| **SR-29** | Hardware-gated and privileged desktop/device push units live strictly in the elevated push unit pool, skip cleanly when the target operating system family or required hardware sensor is absent, fall back cleanly when an upstream package repository lacks metadata for a newer release codename, enable sleep/resume service hooks when present, and verify special permission bits (including setuid-class bits) idempotently. | `UR-16`, `UR-12`, [fleet-and-profiles.md](fleet-and-profiles.md) | — |
| **SR-30** | Cross-host verification and unit checks preserve canonical real-path resolution across symlinked temporary directories, exact special-bit permission inspection across host utilities, and portable discovery of runtime and remote-transfer executables across supported host operating system families. | `UR-17`, `UR-13`, [fleet-and-profiles.md](fleet-and-profiles.md) | — |
