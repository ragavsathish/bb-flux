# Slice 02: Bootstrap enrollment and fleet expansion

status: ready-for-development

## Goal

Extend the verified Slice 01 reconciliation core with:
1. Idempotent unprivileged machine enrollment aligning working copy, deploy
   credential identity, local state store, and user background scheduler
   definition to one canonical fleet identifier (`D2-1`, `D2-5`).
2. Multi-machine active profile resolution via deterministic precedence
   (explicit override > local machine profile file > catalog host map >
   default) (`D2-4`).
3. Optional periodic drift-interval expiry forcing convergence even when the
   upstream revision has not moved (`D2-2`).
4. Additive, non-upgrading unprivileged package declarations rendered into a
   deterministic per-profile package manifest, while refusing elevated package
   declarations from unattended runs and surfacing them in a manual operator
   checklist (`D2-3`, `Q9`).

## References

- [`docs/wiki/index.md`](../../wiki/index.md)
- [`docs/wiki/reconciliation-and-state.md`](../../wiki/reconciliation-and-state.md)
- [`docs/wiki/fleet-and-profiles.md`](../../wiki/fleet-and-profiles.md)
- [`docs/wiki/problem-statements-and-tensions.md`](../../wiki/problem-statements-and-tensions.md)
  (`Q1`, `Q2`, `Q3`, `Q4`, `Q8`, `Q9`)
- [`docs/plan/01-reconciliation-core/plan.md`](../01-reconciliation-core/plan.md)
- [`specs/bootstrap-fleet.allium`](../../../specs/bootstrap-fleet.allium)
- [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../../raw/sources/2026-12-06-initial-reconciler-notes.md)
- [`raw/interviews/2026-12-06-owner-bootstrap-intent.md`](../../../raw/interviews/2026-12-06-owner-bootstrap-intent.md)
- [`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../../raw/interviews/2026-12-06-owner-privilege-boundary.md)

## Scope

**In:**

- Unprivileged machine enrollment generating canonical paths and user scheduler
  definition idempotently (`@item-02-001`, `@item-02-002`)
- Optional configurable drift-interval expiry (`@item-02-003`)
- Precedence-based multi-machine profile resolution (`@item-02-004`)
- Deterministic per-profile unprivileged package manifest generation and
  additive, non-upgrading package convergence (`@item-02-005`, `@item-02-007`)
- Pre-flight refusal of elevated packages in unattended automation + explicit
  manual checklist view (`@item-02-006`)
- Check-mode preview of planned package manifest changes without executing the
  package manager or mutating disk/status (`@item-02-008`)

**Out:**

- Global uninstall of ad-hoc operator-installed packages (permanently excluded
  to prevent destructive surprises)
- Elevated administrative setup steps (permanently manual per resolved `Q9`)

## Acceptance

[`spec.feature`](spec.feature) (`@item-02-001` through `@item-02-008`) plus
continued passing of Slice 01 (`@item-01-001` through `@item-01-018`). Decisions
are recorded in [`decisions.md`](decisions.md).
