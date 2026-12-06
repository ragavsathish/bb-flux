# Process-Level Event Model

Grounded in [`docs/wiki/index.md`](../wiki/index.md),
[`docs/wiki/reconciliation-and-state.md`](../wiki/reconciliation-and-state.md),
[`docs/wiki/fleet-and-profiles.md`](../wiki/fleet-and-profiles.md),
[`docs/wiki/requirements.md`](../wiki/requirements.md), and
[`docs/architecture/event-storming.md`](event-storming.md).

This model maps each vertical slice from operator or scheduler trigger →
**Command** → **Domain Event(s)** → **Read Model**, paired with **Given-When-Then**
verification traced to `@item-NN-NNN` scenarios under `docs/plan/`.

---

## 1. Slice 01 — Reconciliation Core (`docs/plan/01-reconciliation-core/`)

```mermaid
flowchart TB
    subgraph S1["Slice 01A: Status & Suspension Controls"]
        direction TB
        T1["Operator CLI: status / suspend / resume"]
        C1["Command: Suspend | Resume | InspectStatus"]
        E1["Event: ReconciliationSuspended | ReconciliationResumed"]
        R1["Read Model: MachineStatusSummary"]
        T1 --> C1 --> E1 --> R1
    end

    subgraph S2["Slice 01B: Revision Gate & Upstream Sync"]
        direction TB
        T2["Scheduler Tick or Operator: reconcile(force?)"]
        C2["Command: Reconcile(force?)"]
        E2["Event: ReconciliationSkippedSuspended | DesiredStateSynced(rev) | DesiredStateSyncFailed(err) | ReconciliationNoOp(rev)"]
        R2["Read Model: MachineStatusSummary"]
        T2 --> C2 --> E2 --> R2
    end

    subgraph S3["Slice 01C: Unprivileged Convergence, Journaling Inventory & Pruning"]
        direction TB
        T3["Policy: On DesiredStateSynced when rev != lastApplied or !ready or force"]
        C3["Command: ConvergeAndPrune(profile, resources, check?)"]
        E3["Event: ResourceConverged(path) | OrphanFilePruned(path) | MachineReconciled(rev, inv) | ReconciliationFailed(rev, inv', err)"]
        R3["Read Model: MachineStatusSummary + CheckPreview"]
        T3 --> C3 --> E3 --> R3
    end

    S1 -. "suspended flag" .-> S2
    S2 -. "fetched revision" .-> S3

    classDef trig fill:#f8fafc,stroke:#64748b,color:#0f172a
    classDef cmd fill:#dbeafe,stroke:#2563eb,color:#1e3a8a
    classDef evt fill:#ffedd5,stroke:#ea580c,color:#7c2d12
    classDef rm fill:#dcfce7,stroke:#16a34a,color:#14532d

    class T1,T2,T3 trig
    class C1,C2,C3 cmd
    class E1,E2,E3 evt
    class R1,R2,R3 rm
```

### Given-When-Then Verification Matrix (Slice 01)

| Spec Item | Given (Prior State / Events) | When (Command) | Then (Expected Events & Read Model) |
|---|---|---|---|
| `@item-01-001` | Fresh machine (no status record) | `InspectStatus` | `ready=false`, `suspended=false`, `rev=none`, `managed=0`, `last=never` |
| `@item-01-002` | Fresh machine, catalog rev `r1` with profile-matched files | `Reconcile(force=false)` | `DesiredStateSynced(r1)` → `ResourceConverged*` → `MachineReconciled(r1, inv)` |
| `@item-01-003` | Machine already converged at rev `r1` | `Reconcile(force=true)` twice | Zero net file mutations on second pass; identical `inv` and disk state |
| `@item-01-004` | Machine ready at `lastApplied=r1`, upstream at `r1` | `Reconcile(force=false)` | `DesiredStateSynced(r1)` → `ReconciliationNoOp(r1)` (no disk writes) |
| `@item-01-005` | Machine ready at `r1`, managed file edited locally | `Reconcile(force=true)` | Local drift repaired; `MachineReconciled(r1, inv)` |
| `@item-01-006` | Machine ready at `r1` with inventory `I1`, upstream sync fails | `Reconcile(force=false)` | `DesiredStateSyncFailed(err)`; `ready=false`, `lastApplied=r1`, `inv=I1` preserved |
| `@item-01-007` | Machine converged at `r1` with files `A, B`; unmanaged file `U` exists; rev `r2` drops `B` | `Reconcile(force=false)` | `OrphanFilePruned(B)`; `B` deleted, `A` and `U` untouched; `inv={A}` |
| `@item-01-008` | Machine active profile `secondary`; catalog has `primary`-only and `secondary` files | `Reconcile(force=false)` | Only `secondary` files applied and tracked in `inv` |
| `@item-01-009` | `ReconciliationSuspended` recorded | `Reconcile(force=false)` | `ReconciliationSkippedSuspended`; zero upstream fetch or disk changes |
| `@item-01-010` | `ReconciliationSuspended` recorded with `lastApplied=r1`, `inv=I1` | `Resume` | `ReconciliationResumed`; `suspended=false`, `lastApplied=r1`, `inv=I1` preserved |
| `@item-01-011` | `ReconciliationSuspended` recorded, local file drifted | `Reconcile(force=true)` | Drift repaired, `MachineReconciled`, and `suspended` remains `true` |
| `@item-01-012` | Rev `r2` declares valid file `A` and failing file `B` | `Reconcile(force=false)` | `A` journaled in `inv`, `ReconciliationFailed(r2, err)`, `ready=false`, `lastApplied` unchanged; subsequent retry converges cleanly |
| `@item-01-013` | Rev `r2` declares a resource marked elevated-privilege | `Reconcile(force=false)` | `ReconciliationFailed` refusing administrative elevation; disk untouched |
| `@item-01-014` | Rev `r2` adds `C`, modifies `A`, removes `B` | `Reconcile(check=true)` | Preview reports create `C`, update `A`, prune `B`; disk and status untouched |
| `@item-01-015` | Status record with readiness, suspension, rev, inventory, timestamp, optional error | `InspectStatus` | Single-line summary + error line iff `error != nil` |

---

## 2. Slice 02 — Bootstrap Enrollment & Fleet Expansion (`docs/plan/02-bootstrap-enrollment-and-fleet/`, Planned)

Deferred until open hotspots `Q1`, `Q2`, `Q3`, `Q4`, and `Q8` are resolved:

- `BootstrapMachine` → `MachineBootstrapped` (idempotent unprivileged enrollment of working copy, deploy credential reference, and user background scheduler; manual elevated prerequisites remain outside automation per resolved `Q9`).
- Periodic drift-interval expiry (`Q2`), additional unprivileged resource kinds (`Q3`), and concrete profile-detection rules across fleet hosts (`Q4`).
