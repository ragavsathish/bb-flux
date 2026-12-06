# Ticket 01: Status store and reconciliation control loop

Grounded in [`plan.md`](plan.md), [`decisions.md`](decisions.md) (`D2`, `D3`,
`D5`, `D6`), [`specs/reconciliation-core.allium`](../../../specs/reconciliation-core.allium),
and [`docs/architecture/c4-architecture.md`](../../architecture/c4-architecture.md)
(`Reconciliation Controller` + `Status Store Adapter` + `Upstream Sync Adapter`).

## Goal

Implement the pure Reconciliation Control decider, durable per-machine status
persistence derived from the canonical fleet identifier, fast-forward upstream
sync gate, revision no-op short-circuit, durable suspend/resume commands, force
override, and single-line status summary read model.

## Spec Scenarios Satisfied

- `@item-01-001` — Fresh machine baseline status
- `@item-01-004` — Ready machine no-op cache on unchanged revision
- `@item-01-005` — Forced reconciliation bypasses revision cache
- `@item-01-006` — Upstream sync failure preserves prior inventory and last applied revision
- `@item-01-009` — Suspended machine skips unattended reconciliation cleanly
- `@item-01-010` — Resume clears only suspended flag while preserving other fields
- `@item-01-011` — Forced reconciliation while suspended converges drift and keeps suspended true
- `@item-01-015` — Single-line status summary + error line when unhealthy

## Invariants

- Status reads and writes are atomic and default cleanly on a fresh machine.
- Any sync or reconciliation failure sets `ready = false` without advancing
  `last-applied-rev`.
- All local state paths derive from the single configured canonical fleet
  identifier (`D6`).
