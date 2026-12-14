# Domain Wiki

This wiki defines stack-free domain behavior for **idempotent machine bootstrap
and continuous declarative reconciliation**, grounded in
[`raw/README.md`](../../raw/README.md).
It describes **what** the bootstrap and reconciliation system must guarantee,
never **how** or with which runtime, scheduler, version-control tool, or
operating system it is built.

## Domain Pages

- [Reconciliation and state](reconciliation-and-state.md) defines idempotent
  machine bootstrap, the unprivileged user-scope execution boundary, the
  desired-state source, revision short-circuiting, durable reconciliation
  status, managed-file inventory, orphan pruning, operator suspend/resume,
  forced reconciliation, and status reporting grounded in
  [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../raw/sources/2026-12-06-initial-reconciler-notes.md),
  [`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../raw/interviews/2026-12-06-owner-bootstrap-intent.md),
  and [`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../raw/interviews/2026-12-06-owner-privilege-boundary.md).
- [Fleet identity and machine profiles](fleet-and-profiles.md) defines canonical
  fleet naming across operational surfaces, profile-filtered resource selection,
  multi-machine visibility, and cross-platform longevity grounded in
  [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../raw/sources/2026-12-06-initial-reconciler-notes.md).
- [User and system requirements](requirements.md) captures draft user
  requirements (`UR-01`–`UR-08`) and system acceptance criteria (`SR-01`–`SR-15`)
  traced back to [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../raw/sources/2026-12-06-initial-reconciler-notes.md),
  [`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../raw/interviews/2026-12-06-owner-bootstrap-intent.md),
  and [`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../raw/interviews/2026-12-06-owner-privilege-boundary.md),
  cross-linked to the [Big-Picture Event Storming](../architecture/event-storming.md).
- [Problem statements and open tensions](problem-statements-and-tensions.md)
  clusters recurring operator pains from `raw/` and tracks open (`Q1`–`Q8`) and
  resolved (`Q9`) red hotspots.

## Grounded Architecture, Formal Models & Vertical Slices

- [Big-Picture Event Storming](../architecture/event-storming.md),
  [Process-Level Event Model](../architecture/event-model.md), and
  [C4 Architecture Views](../architecture/c4-architecture.md)
- Formal behavioral models:
  [`specs/reconciliation-core.allium`](../../specs/reconciliation-core.allium),
  [`specs/bootstrap-fleet.allium`](../../specs/bootstrap-fleet.allium),
  [`specs/convergers-and-manual-push.allium`](../../specs/convergers-and-manual-push.allium),
  [`specs/world-harness.allium`](../../specs/world-harness.allium),
  [`specs/scheduled-user-jobs.allium`](../../specs/scheduled-user-jobs.allium),
  [`specs/dropin-units-and-multi-os.allium`](../../specs/dropin-units-and-multi-os.allium)
- **Slice 01 (`ready-for-development`):**
  [`01-reconciliation-core`](../plan/01-reconciliation-core/plan.md)
  ([`spec.feature`](../plan/01-reconciliation-core/spec.feature),
  [`decisions.md`](../plan/01-reconciliation-core/decisions.md))
- **Slice 02 (`ready-for-development`):**
  [`02-bootstrap-enrollment-and-fleet`](../plan/02-bootstrap-enrollment-and-fleet/plan.md)
  ([`spec.feature`](../plan/02-bootstrap-enrollment-and-fleet/spec.feature),
  [`decisions.md`](../plan/02-bootstrap-enrollment-and-fleet/decisions.md))
- **Slice 03 (`ready-for-development`):**
  [`03-convergers-vars-and-manual-push`](../plan/03-convergers-vars-and-manual-push/plan.md)
  ([`spec.feature`](../plan/03-convergers-vars-and-manual-push/spec.feature),
  [`decisions.md`](../plan/03-convergers-vars-and-manual-push/decisions.md))
- **Slice 04 (`ready-for-development`):**
  [`04-world-harness`](../plan/04-world-harness/plan.md)
  ([`spec.feature`](../plan/04-world-harness/spec.feature),
  [`decisions.md`](../plan/04-world-harness/decisions.md))
- **Slice 05 (`ready-for-development`):**
  [`05-scheduled-user-jobs`](../plan/05-scheduled-user-jobs/plan.md)
  ([`spec.feature`](../plan/05-scheduled-user-jobs/spec.feature),
  [`decisions.md`](../plan/05-scheduled-user-jobs/decisions.md))
- **Slice 06 (`ready-for-development`):**
  [`06-dropin-units-and-multi-os`](../plan/06-dropin-units-and-multi-os/plan.md)
  ([`spec.feature`](../plan/06-dropin-units-and-multi-os/spec.feature),
  [`decisions.md`](../plan/06-dropin-units-and-multi-os/decisions.md))
