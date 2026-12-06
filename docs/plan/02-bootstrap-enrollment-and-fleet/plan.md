# Slice 02: Bootstrap enrollment and fleet expansion

status: planned

## Goal

Extend the verified Slice 01 reconciliation core with an idempotent unprivileged
zero-state machine enrollment workflow (working copy, deploy credential
reference, and user-scope background scheduler registration aligned to the
canonical fleet identifier), optional periodic drift-interval expiry, concrete
multi-host profile detection, and additional unprivileged resource kinds.

This slice stays in `status: planned` until open discovery hotspots `Q1`, `Q2`,
`Q3`, `Q4`, and `Q8` are resolved with the fleet owner in
[`docs/wiki/problem-statements-and-tensions.md`](../../wiki/problem-statements-and-tensions.md).

## References

- [`docs/wiki/index.md`](../../wiki/index.md)
- [`docs/wiki/fleet-and-profiles.md`](../../wiki/fleet-and-profiles.md)
- [`docs/wiki/problem-statements-and-tensions.md`](../../wiki/problem-statements-and-tensions.md)
  (`Q1`, `Q2`, `Q3`, `Q4`, `Q8`, and resolved `Q9`)
- [`docs/plan/01-reconciliation-core/plan.md`](../01-reconciliation-core/plan.md)
- [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../../raw/sources/2026-12-06-initial-reconciler-notes.md)
- [`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../../raw/interviews/2026-12-06-owner-bootstrap-intent.md)
- [`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../../raw/interviews/2026-12-06-owner-privilege-boundary.md)

## Open Prerequisites Before `ready-for-development`

1. **`Q1`** — Finalize canonical fleet identifier.
2. **`Q2`** — Confirm whether automatic periodic drift-interval expiry is wanted.
3. **`Q3`** — Select unprivileged resource kinds beyond managed files (e.g., user packages, user settings, user background services).
4. **`Q4`** — Define active machine profile detection rules and initial fleet roster.
5. **`Q8`** — Confirm the zero-state unprivileged bootstrap entrypoint and handoff after manual elevated prerequisites.

## Acceptance

Draft scenarios live in [`spec.feature`](spec.feature) and will be finalized
once `Q1`, `Q2`, `Q3`, `Q4`, and `Q8` are resolved.
