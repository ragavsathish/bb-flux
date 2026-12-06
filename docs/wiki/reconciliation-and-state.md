# Reconciliation and State

Grounded in [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../raw/sources/2026-12-06-initial-reconciler-notes.md)
(Excerpt 2),
[`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../raw/interviews/2026-12-06-owner-bootstrap-intent.md),
and
[`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../raw/interviews/2026-12-06-owner-privilege-boundary.md).
Rules are tagged **U** (universal domain invariant across all machines) or **S**
(site/machine-specific configuration policy).

---

## 1. Core Domain Vocabulary

- **Machine Bootstrap:** Bringing a fresh or partially configured personal
  machine from zero baseline to its declared desired state using the same
  declarative, continuous-reconciliation model that maintains it afterward.
- **Idempotent Convergence:** Applying any resource declaration—or re-running
  bootstrap and reconciliation arbitrarily many times—produces the same target
  machine state without duplicating entries, corrupting existing state, or
  causing unintended side effects.
- **Unprivileged User Scope:** The strict execution boundary for all automated
  bootstrap and background reconciliation work: standard user permissions only,
  never escalating to administrative privileges; any elevated action is strictly
  manual.
- **Desired State Catalog:** The versioned upstream declaration of resources
  that should exist across the operator's fleet, filtered per machine profile.
- **Revision:** An immutable identifier of a specific snapshot of the Desired
  State Catalog.
- **Reconciliation Status:** A durable per-machine record persisting readiness,
  suspension state, last applied revision, last attempted revision, managed
  resource inventory, last reconciliation timestamp, and latest error message.
- **Managed Inventory:** The set of managed file paths currently declared for a
  machine's active profile and tracked by the reconciler.
- **Orphaned File:** A file path present in the previous Managed Inventory that
  is no longer declared for the machine's active profile in the latest Desired
  State Catalog.
- **Reconciliation Run:** A single pass that checks suspension, fetches the
  latest upstream Desired State Catalog, evaluates whether convergence is needed,
  applies declared resources unattended, prunes orphaned files, and persists the
  updated Reconciliation Status.

---

## 2. Bootstrap & Reconciliation Loop Rules

1. **[U] Continuous-reconciliation bootstrap model:** Initial machine bootstrap
   and ongoing drift reconciliation share one declarative model rather than
   splitting into a one-shot setup script and a separate maintenance loop
   (source: `raw/interviews/2026-12-06-owner-bootstrap-intent.md`).
2. **[U] Strict idempotency:** Every bootstrap step, resource convergence
   action, orphan prune, and status update must be safely repeatable on a fresh,
   partially bootstrapped, or already-converged machine with zero duplicate side
   effects (`apply(apply(state)) == apply(state)`)
   (source: `raw/interviews/2026-12-06-owner-bootstrap-intent.md`).
3. **[U] Unprivileged automated execution & home-directory containment (elevation is manual):**
   Both automated bootstrap and background reconciliation execute strictly as a
   standard unprivileged user and never invoke or prompt for administrative
   elevation. Every managed file target must resolve strictly inside the user's
   home directory; elevated declarations, out-of-home paths, path traversals,
   and duplicate target paths are rejected pre-flight before mutating disk. Any
   change requiring elevated system privileges is performed manually by the
   operator outside automated convergence
   (source: `raw/interviews/2026-12-06-owner-privilege-boundary.md`).
4. **[U] Fresh-machine baseline:** Before any reconciliation has succeeded on a
   machine, Reconciliation Status defaults to not ready (`ready = false`), not
   suspended (`suspended = false`), and an empty Managed Inventory
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
5. **[U] Single-flight mutual exclusion:** At most one mutating reconciliation
   run executes per machine at a time; an overlapping invocation refuses cleanly
   with a lock-held notice without corrupting status or causing false upstream
   sync errors
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
6. **[U] Suspend short-circuit:** When a machine is suspended and the run is
   neither forced nor in read-only check mode, the reconciler skips fetching
   and applying work, leaves system state untouched, and exits cleanly with a
   clear suspended notice
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
7. **[U] Upstream fast-forward fetch:** Before evaluating desired state, a
   non-suspended (or forced) run fetches the latest revision of the primary
   branch using a non-destructive fast-forward update. If the fetch fails, the
   reconciler marks the machine not ready, records the error and timestamp in
   Reconciliation Status, preserves prior inventory, `last-applied-rev`, and
   `last-attempted-rev`, and exits with failure
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
8. **[U] Revision & profile no-op cache:** When the fetched Revision equals the
   Last Applied Revision, the active profile equals the Last Applied Profile,
   the machine is currently ready, and the run is neither forced nor in check
   mode, the reconciler performs no convergence work and logs a no-op with the
   current revision (see `Q2` in
   [problem-statements-and-tensions.md](problem-statements-and-tensions.md) for
   periodic drift-interval expiry)
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
9. **[U] Forced reconciliation bypass:** An explicit force flag bypasses both
   the revision no-op cache and the suspension gate so the operator can verify
   and repair local drift without publishing a new revision
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
10. **[U] Unattended convergence & atomic replacement:** Scheduled and
    command-line reconciliation runs apply profile-matched resources in
    unattended mode without blocking on interactive prompts, replacing updated
    managed files atomically so read-only user files converge cleanly without
    mutating symlink targets
    (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
11. **[U] Error durability & corrupt-status safety:** If convergence or pruning
    raises an error, the reconciler records `ready = false`, updates
    `last-attempted-rev`, records the timestamp and error message, preserves
    `last-applied-rev`, and exits with failure so subsequent runs retry rather
    than short-circuiting as a no-op. An unreadable or corrupt status file
    produces a clean diagnostic error rather than an uncaught crash
    (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).

---

## 3. Managed File Inventory & Orphan Pruning

1. **[U] Inventory derivation:** A machine's target Managed Inventory is derived
   from all file-type resources declared for that machine's detected profile,
   with home-relative paths resolved to canonical paths inside the user's home
   directory
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
2. **[U] Orphan detection, incremental journaling, and removal:** Any path
   present in the previously persisted Managed Inventory that is absent from
   the newly derived Managed Inventory is classified as an Orphaned File.
   During a live run, each written file and each removed orphan is journaled
   into persisted inventory immediately; existing orphaned files are deleted
   and logged as pruned, while already-absent orphans are silently dropped from
   inventory
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
3. **[U] Unmanaged safety boundary:** Files never recorded in the Managed
   Inventory are never deleted by pruning
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
4. **[U] Check-mode non-destructive preview:** Check mode previews planned file
   writes and orphan prunes without mutating disk files, local working-copy
   revision state, or persisted Reconciliation Status, and works read-only even
   while suspended
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).

---

## 4. Operator Controls & Status Read Model

1. **[U] Suspend without scheduler edits:** Operators can suspend and resume
   background reconciliation by flipping the durable `suspended` flag in
   Reconciliation Status without editing or unloading the host background
   scheduler
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
2. **[U] Experimentation workflow:** While suspended, an operator may make
   manual local changes safely; once done, resuming and running a forced
   reconciliation converges the machine back to declared state
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
3. **[U] Single-line status summary:** The status view reports, in one scannable
   line: readiness (`true`/`false`), suspension (`true`/`false`), last applied
   revision (or `none`), count of managed files in inventory, and last
   reconciliation timestamp (or `never`), followed by the error line whenever an
   error is present
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpt 2).
4. **[S] Per-machine state location:** Each machine stores its Reconciliation
   Status locally under its user-scoped state directory aligned with the
   canonical fleet identifier (see [fleet-and-profiles.md](fleet-and-profiles.md)
   and `Q1` in
   [problem-statements-and-tensions.md](problem-statements-and-tensions.md))
   (source: `raw/sources/2026-12-06-initial-reconciler-notes.md`, Excerpts 1–2).
