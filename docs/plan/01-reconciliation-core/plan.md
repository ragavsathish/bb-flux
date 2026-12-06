# Slice 01: Reconciliation core

status: ready-for-development

## Goal

A personal machine can bootstrap its declared user-space files from zero state,
re-run convergence any number of times idempotently, short-circuit as a no-op
when the upstream desired-state revision has not changed, prune orphaned managed
files when they are removed from desired state without touching unmanaged files,
pause and resume background runs via a durable flag, and report its health in a
single-line status summary—all strictly within unprivileged user scope.

This is the smallest vertical slice that eliminates the five core pains
captured in discovery: fragile non-idempotent setup, wasted work on unchanged
revisions, orphaned configuration drift, opaque failures, and clumsy
scheduler-file edits during local experimentation.

## References

Per the minimum reference rule, this slice rests on:

- [`docs/wiki/index.md`](../../wiki/index.md), and from it:
  - [reconciliation-and-state.md](../../wiki/reconciliation-and-state.md)
    (idempotent bootstrap, unprivileged user-scope execution, revision no-op
    cache, durable status, managed inventory, orphan pruning, suspend/resume,
    forced reconciliation, status summary)
  - [fleet-and-profiles.md](../../wiki/fleet-and-profiles.md) (profile-scoped
    resource filtering and consistent canonical fleet naming)
  - [requirements.md](../../wiki/requirements.md) (`UR-01`–`UR-08`,
    `SR-01`–`SR-15`)
  - [problem-statements-and-tensions.md](../../wiki/problem-statements-and-tensions.md)
    (resolved `Q9` and branch selections documented in `decisions.md`)
- [`docs/architecture/event-storming.md`](../../architecture/event-storming.md)
  and [`docs/architecture/event-model.md`](../../architecture/event-model.md)
- [`docs/architecture/c4-architecture.md`](../../architecture/c4-architecture.md)
- [`specs/reconciliation-core.allium`](../../../specs/reconciliation-core.allium)
- [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../../raw/sources/2026-12-06-initial-reconciler-notes.md)
- [`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../../raw/interviews/2026-12-06-owner-bootstrap-intent.md)
- [`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../../raw/interviews/2026-12-06-owner-privilege-boundary.md)

## Scope

**In:**

- Durable per-machine status baseline (`ready`, `suspended`, `last-applied-rev`,
  `last-attempted-rev`, `inventory`, `last-reconcile`, `error`)
- Fast-forward upstream catalog sync and revision no-op short-circuit
- Suspend and resume without modifying host scheduler configuration
- Forced reconciliation bypassing revision cache and suspension gate (preserving
  `suspended = true` per `D3`)
- Profile-scoped filtering of declared managed files
- Idempotent managed-file creation/update (`apply(apply(state)) == apply(state)`)
- Incremental/journaling inventory persistence on partial failure (`D4`)
- Safe orphan pruning limited strictly to previously managed inventory
- Unprivileged execution guard refusing any resource requesting administrative
  elevation (`D2`, resolved `Q9`)
- Non-destructive check mode previewing planned writes and orphan prunes (`D5`)
- Single-line status summary read model + error line when present

**Out:**

- Zero-state host bootstrap entrypoint and user background scheduler enrollment:
  deferred to [Slice 02](../02-bootstrap-enrollment-and-fleet/plan.md) (`Q8`)
- Periodic automatic drift-interval timer: deferred to Slice 02 (`Q2`, see `D3`)
- Non-file unprivileged resource kinds (user packages, user preferences, user
  services, custom commands): deferred to Slice 02 (`Q3`, see `D1`)
- Concrete multi-host profile-detection rules and fleet roster: deferred to
  Slice 02 (`Q4`)
- Elevated administrative setup steps: permanently outside automation (`Q9`)

## Acceptance

[`spec.feature`](spec.feature) in this directory (`@item-01-001` through
`@item-01-015`). Every scenario must pass against the real interface before this
slice is done; divergences and verification trails go in
[`decisions.md`](decisions.md).

## Tickets

- [`ticket-01-status-and-control-loop.md`](ticket-01-status-and-control-loop.md):
  Reconciliation Control pure decider, durable status store, upstream sync gate,
  suspend/resume, force override, and status summary read model
- [`ticket-02-profile-convergence-and-pruning.md`](ticket-02-profile-convergence-and-pruning.md):
  Profile-filtered managed-file convergence, strict idempotency, unprivileged
  guard, journaling inventory on partial failure, orphan pruning, and check mode
