# Problem Statements and Open Tensions (Discovery)

Grounded in [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../raw/sources/2026-12-06-initial-reconciler-notes.md),
[`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../raw/interviews/2026-12-06-owner-bootstrap-intent.md),
and [`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../raw/interviews/2026-12-06-owner-privilege-boundary.md).
This page clusters the operator pains motivating the system and surfaces open
and resolved contradictions (**Red Hotspots `Q1`–`Q9`**) before cutting
executable slices under `docs/plan/`.

---

## 1. Clustered Operator Pains & Problem Statements

1. **Fragile, non-idempotent machine bootstrap:**
   - *Source:* `raw/interviews/2026-12-06-owner-bootstrap-intent.md`.
   - *Problem statement:* Imperative one-shot machine setup scripts break when
     re-run after partial failure or used on an already-configured machine;
     bootstrapping a machine must follow a declarative, strictly idempotent
     reconciliation loop.
2. **Redundant convergence work on unchanged desired state:**
   - *Source:* `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2).
   - *Problem statement:* Re-applying the full workstation specification on
     every background tick wastes time and creates noise when the upstream
     desired-state revision has not changed.
3. **Orphaned configuration files left behind after removal:**
   - *Source:* `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2).
   - *Problem statement:* Additive-only setup scripts leave stale drop-in
     configuration files on disk after an operator deletes them from desired
     state, causing silent configuration drift across machines.
4. **Opaque background reconciliation status and failures:**
   - *Source:* `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2).
   - *Problem statement:* Without a durable per-machine status record showing
     readiness, last applied revision, last attempted revision, inventory size,
     and latest error, the operator cannot tell at a glance whether a local or
     remote machine converged cleanly.
5. **Clumsy pause/resume during local experimentation:**
   - *Source:* `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2).
   - *Problem statement:* Temporarily debugging or tweaking a machine should not
     require editing or unloading host background scheduler definitions; a
     durable suspend flag lets the operator experiment and then re-converge on
     demand.
6. **Fragmented operational identifiers across machines:**
   - *Source:* `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 1).
   - *Problem statement:* Mismatched names across working directory, deploy
     credential, state directory, and background scheduler job make multi-machine
     operation error-prone as new workstations are added.

---

## 2. Contradictions & Red Hotspots (`Q1`–`Q9`)

All nine discovery hotspots (`Q1`–`Q9`) are now **RESOLVED** across Slice 01
([`docs/plan/01-reconciliation-core/decisions.md`](../plan/01-reconciliation-core/decisions.md))
and Slice 02
([`docs/plan/02-bootstrap-enrollment-and-fleet/decisions.md`](../plan/02-bootstrap-enrollment-and-fleet/decisions.md)).

| ID | Contradiction / Blind Spot | Source | Resolution | Status |
|---|---|---|---|---|
| **Q1** | **Canonical fleet identifier mismatch:** Excerpt 1 requires one identical name across working copy, deploy key, state dir, and scheduler label, whereas Excerpt 2 uses a different legacy folder name. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 1 vs. 2) | **Resolved (`D6`, `D2-1`):** All per-machine surfaces derive from one single configured canonical fleet identifier (never a hardcoded prototype folder name). | **RESOLVED** |
| **Q2** | **Periodic drift-interval vs. revision short-circuit:** Excerpt 2's summary table mentions a drift interval while the sketched loop omits it. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2) | **Resolved (`D3`, `D2-2`):** Optional configurable drift interval forces convergence once `now - last_reconcile >= interval`; omitted defaults to revision no-op cache. | **RESOLVED** |
| **Q3** | **Managed resource catalog & pruning scope:** Scope of resource kinds beyond managed files and pruning rules under `Q9`. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2) | **Resolved (`D1`, `D2-3`):** Managed user-space files (pruned via tracked inventory) + unprivileged package declarations (additive, non-upgrading manifest; elevated packages refused unattended and surfaced in a manual checklist). | **RESOLVED** |
| **Q4** | **Machine profile detection & multi-OS evolution:** How active machine profile is resolved across multiple hosts. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpts 1–2) | **Resolved (`D2-4`):** Deterministic 4-step precedence: explicit override > local state-dir profile file > catalog host-to-profile map > default profile. | **RESOLVED** |
| **Q5** | **Partial convergence failure & inventory consistency:** Ensuring written files or deleted orphans are not lost after a mid-run error. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2) | **Resolved (`D4`, `D7`):** Incremental journaling persists each written file and each deleted orphan immediately into inventory while keeping `ready = false` and `last-applied-rev` unchanged on failure. | **RESOLVED** |
| **Q6** | **Dry-run / check mode & remote orchestration boundary:** Full check-mode semantics and pull-only per-host design. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2) | **Resolved (`D5`, `D7`):** Pull-only per-machine reconciler with first-class non-mutating check mode previewing file writes, orphan prunes, and package manifest changes without touching disk, working-copy revision, or status. | **RESOLVED** |
| **Q7** | **Forced reconcile while suspended:** Whether forced reconciliation preserves suspension. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2) | **Resolved (`D3`):** Forced reconciliation converges drift and preserves `suspended = true` until explicit `resume`. | **RESOLVED** |
| **Q8** | **Zero-state bootstrap seam & prerequisites:** Unprivileged enrollment handoff after manual elevated OS prerequisites. | `raw/interviews/2026-12-06-owner-bootstrap-intent.md`, `raw/interviews/2026-12-06-owner-privilege-boundary.md` | **Resolved (`D2-5`):** Idempotent unprivileged `enroll` command initializes canonical state dir and user background scheduler definition (zero writes on repeat) after any one-time manual elevated OS prerequisites. | **RESOLVED** |
| **Q9** | **Execution privilege boundary:** Does the background reconciliation job or automated bootstrap run with administrative elevation? | `raw/interviews/2026-12-06-owner-privilege-boundary.md` | **Resolved (`D2`):** Strictly unprivileged user-space execution only; elevated steps are rejected pre-flight in automation and remain strictly manual. | **RESOLVED** |
