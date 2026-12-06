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
