# Big-Picture Event Storming & Bounded Contexts (Discovery Draft)

Grounded in [`docs/wiki/index.md`](../wiki/index.md),
[`docs/wiki/reconciliation-and-state.md`](../wiki/reconciliation-and-state.md),
[`docs/wiki/fleet-and-profiles.md`](../wiki/fleet-and-profiles.md), and
[`docs/wiki/problem-statements-and-tensions.md`](../wiki/problem-statements-and-tensions.md).

This is a **stack-free** Big-Picture Event Storming pass (Löyly Discovery Step 3)
used to validate domain boundaries and expose blind spots before Event Modeling,
C4 architecture, and `docs/plan/` slice cutting.

---

## 1. Timeline (Commands → Domain Events → Read Models & Policies)

```mermaid
flowchart LR
    %% Actors / Triggers
    SCHED["Background Scheduler Tick"]
    OP["Fleet Operator"]

    %% Commands (Blue)
    C_BOOT["Command: BootstrapMachine"]
    C_REC["Command: Reconcile(force?)"]
    C_SUSP["Command: Suspend"]
    C_RES["Command: Resume"]
    C_STAT["Command: InspectStatus"]

    %% Domain Events (Orange)
    E_BOOT["Event: MachineBootstrapped"]
    E_SKIP_S["Event: ReconciliationSkippedSuspended"]
    E_SYNC_OK["Event: DesiredStateSynced(rev)"]
    E_SYNC_ERR["Event: DesiredStateSyncFailed(err)"]
    E_NOOP["Event: ReconciliationNoOp(rev)"]
    E_CONV_OK["Event: ResourcesConverged(rev, profile)"]
    E_PRUNED["Event: OrphanFilePruned(path)"]
    E_READY["Event: MachineReconciled(rev, inventory)"]
    E_FAIL["Event: ReconciliationFailed(rev, err)"]
    E_SUSP["Event: ReconciliationSuspended"]
    E_RES["Event: ReconciliationResumed"]

    %% Read Models (Green)
    RM_STAT["Read Model: MachineStatusSummary"]

    %% Red Hotspots
    HS_Q2["Hotspot Q2: Drift interval policy?"]
    HS_Q3["Hotspot Q3: Resource catalog scope?"]
    HS_Q5["Hotspot Q5: Partial apply inventory atomicity?"]
    HS_Q8["Hotspot Q8: Zero-state bootstrap seam?"]

    OP --> C_BOOT --> E_BOOT --> C_REC
    C_BOOT -.-> HS_Q8
    SCHED --> C_REC
    OP --> C_REC
    OP --> C_SUSP --> E_SUSP --> RM_STAT
    OP --> C_RES --> E_RES --> RM_STAT
    OP --> C_STAT --> RM_STAT

    C_REC --> E_SKIP_S
    C_REC --> E_SYNC_ERR --> RM_STAT
    C_REC --> E_SYNC_OK
    E_SYNC_OK --> E_NOOP
    E_NOOP -.-> HS_Q2
    E_SYNC_OK --> E_CONV_OK
    E_CONV_OK -.-> HS_Q3
    E_CONV_OK --> E_PRUNED --> E_READY --> RM_STAT
    E_CONV_OK --> E_FAIL --> RM_STAT
    E_FAIL -.-> HS_Q5

    classDef cmd fill:#dbeafe,stroke:#2563eb,color:#1e3a8a
    classDef evt fill:#ffedd5,stroke:#ea580c,color:#7c2d12
    classDef rm fill:#dcfce7,stroke:#16a34a,color:#14532d
    classDef hs fill:#fee2e2,stroke:#dc2626,color:#7f1d1d,stroke-dasharray:4 3

    class C_BOOT,C_REC,C_SUSP,C_RES,C_STAT cmd
    class E_BOOT,E_SKIP_S,E_SYNC_OK,E_SYNC_ERR,E_NOOP,E_CONV_OK,E_PRUNED,E_READY,E_FAIL,E_SUSP,E_RES evt
    class RM_STAT rm
    class HS_Q2,HS_Q3,HS_Q5,HS_Q8 hs
```

---

## 2. Candidate Bounded Contexts & Pure Decider Shape

| Bounded Context | Owns | Commands | Key Events | Open Hotspots |
|---|---|---|---|---|
| **Machine Bootstrap & Enrollment** | Idempotent unprivileged zero-state setup, credential/working-tree provisioning, user background scheduler enrollment, handoff into reconciliation (elevated steps stay manual per resolved `Q9`) | `BootstrapMachine` | `MachineBootstrapped` | `Q1`, `Q8` |
| **Reconciliation Control** | Revision short-circuit, suspension gate, durable status lifecycle, readiness & error durability | `Reconcile(force?)`, `Suspend`, `Resume`, `InspectStatus` | `ReconciliationSkippedSuspended`, `ReconciliationNoOp`, `MachineReconciled`, `ReconciliationFailed`, `ReconciliationSuspended`, `ReconciliationResumed` | `Q2`, `Q7` |
| **Desired State & Profile Resolution** | Upstream catalog sync, revision identity, active machine profile detection, profile-filtered resource list | `SyncDesiredState`, `ResolveProfileResources` | `DesiredStateSynced`, `DesiredStateSyncFailed`, `ProfileResourcesResolved` | `Q1`, `Q4` |
| **Resource Convergence & Inventory Pruning** | Idempotent unprivileged application of declared resources, managed-file inventory diffing, safe orphan removal, check-mode preview (elevated operations excluded per resolved `Q9`) | `ConvergeResources(check?)`, `PruneOrphans(oldInv, newInv, check?)` | `ResourceApplied`, `OrphanFilePruned`, `ConvergenceFailed` | `Q3`, `Q5`, `Q6` |

### Functional Core Sketch (Pure State Transitions)

Per Löyly Discovery Step 4, the Reconciliation Control core can be specified as
a pure decider independent of any OS, shell, or storage mechanism:

- `decide(status, command, observed_facts) -> [events]`
- `evolve(status, event) -> next_status`

All I/O—bootstrapping prerequisites, fetching upstream revisions, detecting
machine facts, idempotently mutating resources, deleting orphaned files, and
persisting status—sits strictly in the imperative shell around this pure
decider.

---

## 3. Next Discovery Steps (Before Cutting `docs/plan/` Slices)

1. Resolve open red hotspots **`Q1`–`Q8`** with the fleet owner in
   [`docs/wiki/problem-statements-and-tensions.md`](../wiki/problem-statements-and-tensions.md).
2. Capture any missing raw notes (for example, earlier resource-converger rules
   referenced by Excerpt 2, fleet roster, and profile definitions) under
   `raw/sources/` with updated `raw/SHA256SUMS`.
3. Complete Process-Level Event Modeling + C4 views (`C1`–`C3`), then cut the
   first vertical slice under `docs/plan/01-.../spec.feature`.
