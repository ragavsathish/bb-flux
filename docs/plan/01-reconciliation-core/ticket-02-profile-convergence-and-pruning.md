# Ticket 02: Profile-filtered convergence, unprivileged guard, and orphan pruning

Grounded in [`plan.md`](plan.md), [`decisions.md`](decisions.md) (`D1`, `D2`,
`D4`, `D5`), [`specs/reconciliation-core.allium`](../../../specs/reconciliation-core.allium),
and [`docs/architecture/c4-architecture.md`](../../architecture/c4-architecture.md)
(`Profile & Catalog Resolver` + `Convergence & Prune Planner` + `User-Space File Adapter`).

## Goal

Implement profile-scoped filtering of declared managed files, the unprivileged
user-scope guard refusing elevated declarations, idempotent file convergence
with zero mutations on already-matching content, incremental journaling of
written paths into persisted inventory on partial failure, safe orphan pruning
strictly scoped to prior inventory, and non-destructive check mode.

## Spec Scenarios Satisfied

- `@item-01-002` — First reconciliation bootstraps profile-matched files and records ready status
- `@item-01-003` — Repeated forced reconciliation is strictly idempotent (zero mutations on second pass)
- `@item-01-007` — Removing a managed file prunes only the orphan while leaving unmanaged files untouched
- `@item-01-008` — Profile filtering applies and tracks only resources matching active profile
- `@item-01-012` — Partial convergence failure journals written files into inventory and recovers cleanly on retry
- `@item-01-013` — Resource requiring administrative elevation is refused in unprivileged mode
- `@item-01-014` — Check mode previews creates, updates, and orphan prunes without mutating disk or status

## Invariants

- `apply(apply(state)) == apply(state)` holds for all managed-file resources.
- No resource with `requires_elevation = true` is ever executed in automated runs (`Q9`).
- Orphan pruning deletes only paths present in `prior_status.inventory - target_inventory`.
- Check mode produces zero filesystem or status mutations.
