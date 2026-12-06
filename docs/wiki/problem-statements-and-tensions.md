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

Open hotspots below (`Q1`–`Q8`) require owner decisions before writing
executable slice specs in `docs/plan/`. Resolved decisions (`Q9`) are frozen
into the domain wiki.

| ID | Contradiction / Blind Spot | Source | Options / Decision | Status |
|---|---|---|---|---|
| **Q1** | **Canonical fleet identifier mismatch:** Excerpt 1 requires one identical name across working copy, deploy key, state dir, and scheduler label, whereas Excerpt 2 uses a different legacy folder name for state storage and remote paths. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 1 vs. Excerpt 2) | **A:** Standardize every path, key, state dir, and scheduler label on this repository's name. **B:** Choose a tool-neutral fleet name (per Excerpt 1's aging advice) and rename/align everything to it. | **OPEN** |
| **Q2** | **Periodic drift-interval vs. revision short-circuit:** Excerpt 2's summary table states unchanged revisions are skipped *"unless forced or drift interval hits"*, but the sketched loop checks only revision equality, readiness, and the force flag—no drift interval exists. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2 table vs. loop) | **A:** Add a configurable drift interval (e.g., force convergence if `now - last_reconcile >= interval`). **B:** Omit automatic drift intervals in v1 and rely solely on explicit forced reconciliation. | **OPEN** |
| **Q3** | **Managed resource catalog & pruning scope:** Excerpt 2 specifies managed file inventory and orphan pruning, plus an unattended convergence pass, without specifying the full set of resource kinds (packages, desktop apps, system settings, services, custom commands) or whether non-file resources are ever pruned. Note: per `Q9`, automated resources are restricted to unprivileged user-space. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2) | **A:** Start v1 strictly with unprivileged managed files + user-space package declarations (files pruned, packages additive). **B:** Define the full unprivileged resource taxonomy up front (files, user packages, user settings, user services, user commands) with explicit per-kind convergence and pruning rules. | **OPEN** |
| **Q4** | **Machine profile detection & multi-OS evolution:** Excerpt 1 anticipates a third machine or second OS family and Excerpt 2 invokes automatic profile detection and remote status checks, but no profile detection rule or cross-OS contract is specified. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpts 1–2) | **A:** Detect profile via explicit host-to-profile map in the catalog with a local override file. **B:** Detect via machine facts (hostname, OS class, architecture). Clarify initial fleet roster and profile names. | **OPEN** |
| **Q5** | **Partial convergence failure & inventory consistency:** In Excerpt 2's sketch, convergence runs first, then pruning, then status persistence. If convergence writes file A and fails on file B (or pruning fails after convergence), the persisted inventory omits file A, leaving file A untracked and unprunable if later removed from desired state. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2 loop) | **A:** Record each managed file into inventory immediately upon successful apply (incremental/journaling inventory) before proceeding. **B:** Keep batch inventory update on full success only, accepting manual cleanup after partial failure. | **OPEN** |
| **Q6** | **Dry-run / plan mode & remote orchestration boundary:** Excerpt 2's prune helper accepts a non-destructive check flag and daily workflow shows inspecting a remote host's status, but full plan/diff semantics and whether reconciliation is pull-only per machine vs. also push-capable over remote transport are unspecified. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2) | **A:** Pull-only reconciler on each machine plus a first-class read-only `plan`/`check` mode that previews file changes and prunes without mutating disk. **B:** Support both local pull-loop and remote push/check execution from a control workstation. | **OPEN** |
| **Q7** | **Forced reconcile while suspended:** Excerpt 2 allows forced reconciliation while suspended and preserves `suspended = true` afterward, updating `last-applied-rev` and `ready = true`. Confirm whether forced reconciliation should keep suspension active or auto-resume. | `raw/sources/2026-12-06-initial-reconciler-notes.md` (Excerpt 2 loop) | **A:** Keep `suspended = true` after a forced run (matches Excerpt 2; operator explicitly runs `resume` when ready for scheduled ticks). **B:** Automatically clear `suspended` on a successful forced run. | **OPEN** |
| **Q8** | **Zero-state bootstrap seam & prerequisites:** On a brand-new machine before the desired-state repository, reconciler runtime, deploy key, or background scheduler are installed, what constitutes the minimal idempotent bootstrap entrypoint and handoff into the steady-state reconciliation loop (respecting `Q9`: unprivileged automation, manual elevation)? | `raw/interviews/2026-12-06-owner-bootstrap-intent.md`, `raw/interviews/2026-12-06-owner-privilege-boundary.md` | **A:** Single idempotent unprivileged bootstrap entrypoint (after any manual elevated OS prerequisites) that provisions the deploy credential/clone, registers the user background scheduler, and runs the first reconciliation. **B:** Two-stage handoff: manual prerequisite install, followed by reconciler self-registration and first convergence. | **OPEN** |
| **Q9** | **Execution privilege boundary:** Does the background reconciliation job or automated bootstrap run with administrative elevation? | `raw/interviews/2026-12-06-owner-privilege-boundary.md` | **Resolved:** Strictly unprivileged user-space execution only. Automated bootstrap and background reconciliation never request or invoke administrative elevation; any elevated step is performed manually by the operator. | **RESOLVED** |
