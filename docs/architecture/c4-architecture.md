# C4 Architecture Views (Stack-Free Discovery Baseline)

- **Audience:** Fleet owner and clean-room implementers
- **Decision supported:** Confirm system boundaries, unprivileged per-machine runtime shape, and internal component ownership before binding to any concrete runtime or OS toolchain
- **System in scope:** The **Fleet Machine Bootstrap & Reconciler** — an unprivileged per-machine controller that idempotently bootstraps and continuously reconciles a personal machine from a versioned upstream desired-state catalog
- **Grounded in:** [`docs/wiki/index.md`](../wiki/index.md), [`docs/wiki/reconciliation-and-state.md`](../wiki/reconciliation-and-state.md), [`docs/wiki/fleet-and-profiles.md`](../wiki/fleet-and-profiles.md), [`docs/architecture/event-storming.md`](event-storming.md), and [`docs/architecture/event-model.md`](event-model.md)

---

## 1. C1 — System Context

Shows who operates the system, the strict unprivileged boundary (`Q9` resolved), and external dependencies outside the reconciler.

```mermaid
flowchart TB
    OP["<b>Fleet Operator</b><br/>[Person]<br/>Authors desired state, inspects status,<br/>pauses/resumes, runs manual elevated steps"]

    SYS["<b>Machine Bootstrap & Reconciler</b><br/>[Software System]<br/>Idempotently bootstraps and converges<br/>unprivileged user-space machine state<br/>and prunes orphaned managed files"]

    UP["<b>Upstream Desired-State Repository</b><br/>[External System]<br/>Stores versioned desired-state catalog<br/>and immutable revision history"]

    SCHED["<b>Host User Background Scheduler</b><br/>[External System]<br/>Triggers periodic unattended user-scope<br/>reconciliation ticks"]

    HOST["<b>Target Machine User Space</b><br/>[External System]<br/>User home directory, drop-in configs,<br/>and unprivileged user resources"]

    OP -->|"Edits desired state & publishes revisions"| UP
    OP -->|"Invokes reconcile, check, status, suspend, resume"| SYS
    OP -. "Performs elevated OS steps manually (Q9)" .-> HOST
    SCHED -->|"Triggers periodic unattended run"| SYS
    SYS -->|"Fetches fast-forward revisions"| UP
    SYS -->|"Converges files & prunes orphans (user-space only)"| HOST

    classDef person fill:#0f172a,stroke:#020617,color:#ffffff
    classDef sys fill:#1d4ed8,stroke:#1e40af,color:#ffffff
    classDef ext fill:#f1f5f9,stroke:#64748b,color:#0f172a

    class OP person
    class SYS sys
    class UP,SCHED,HOST ext
```

---

## 2. C2 — Containers (Per-Machine Topology)

Zooms into the **Machine Bootstrap & Reconciler** on a single managed machine. Every container runs strictly within unprivileged user scope and derives its paths and labels from the single canonical fleet identifier (`D6`).

```mermaid
flowchart TB
    OP["<b>Fleet Operator</b><br/>[Person]"]
    SCHED["<b>Host User Background Scheduler</b><br/>[External System]"]
    UP["<b>Upstream Desired-State Repository</b><br/>[External System]"]
    HOST["<b>Target Machine User Space</b><br/>[External System]"]

    subgraph BOUNDARY["Machine Bootstrap & Reconciler [Software System — Unprivileged User Scope]"]
        CLI["<b>Reconciler CLI & Control Loop</b><br/>[Container: Local Command-Line Process]<br/>Executes bootstrap, reconcile, check,<br/>status, suspend, and resume commands"]

        WC["<b>Local Desired-State Working Copy</b><br/>[Container: Local File Store]<br/>Fast-forwarded local snapshot of the<br/>desired-state catalog and revision pointer"]

        STATE["<b>Machine Status & Inventory Store</b><br/>[Container: Local File Store]<br/>Persists readiness, suspension flag,<br/>last applied/attempted revisions,<br/>managed file inventory, and last error"]
    end

    OP -->|"Runs CLI commands (local or over remote terminal)"| CLI
    SCHED -->|"Invokes unattended reconcile on schedule"| CLI
    CLI -->|"Syncs fast-forward revision from upstream"| UP
    CLI -->|"Updates & reads catalog snapshot"| WC
    CLI -->|"Reads & persists durable status and inventory"| STATE
    CLI -->|"Creates, updates, and prunes managed user files"| HOST

    classDef person fill:#0f172a,stroke:#020617,color:#ffffff
    classDef cont fill:#dbeafe,stroke:#2563eb,color:#1e3a8a
    classDef store fill:#ecfdf5,stroke:#059669,color:#064e3b
    classDef ext fill:#f1f5f9,stroke:#64748b,color:#0f172a

    class OP person
    class CLI cont
    class WC,STATE store
    class SCHED,UP,HOST ext
```

---

## 3. C3 — Components Inside the Reconciler CLI & Control Loop

Zooms into the **Reconciler CLI & Control Loop** container. Components map 1-to-1 to the four Bounded Contexts identified in [`event-storming.md`](event-storming.md), separating the pure functional core from imperative shell adapters.

```mermaid
flowchart TB
    subgraph CLI["Reconciler CLI & Control Loop [Container]"]
        direction TB

        subgraph CORE["Functional Core (Pure State Transitions)"]
            CTRL["<b>Reconciliation Controller</b><br/>[Component — Reconciliation Control]<br/>Pure decider for suspend gate, revision<br/>no-op cache, force override, status<br/>transitions, and summary formatting"]
            PROF["<b>Profile & Catalog Resolver</b><br/>[Component — Desired State & Profiles]<br/>Filters declared resources for the<br/>active machine profile and computes<br/>target managed-file inventory"]
            DIFF["<b>Convergence & Prune Planner</b><br/>[Component — Convergence & Pruning]<br/>Computes idempotent file create/update<br/>and orphan prune plans; rejects<br/>elevated-privilege declarations (Q9)"]
        end

        subgraph SHELL["Imperative Shell (Unprivileged I/O Ports)"]
            SYNC["<b>Upstream Sync Adapter</b><br/>[Component]<br/>Executes fast-forward catalog fetch<br/>and reads immutable revision ID"]
            APPLY["<b>User-Space File Adapter</b><br/>[Component]<br/>Applies file writes and orphan deletes<br/>in user scope; no-op in check mode"]
            STORE["<b>Status Store Adapter</b><br/>[Component]<br/>Atomically reads and writes durable<br/>status and incremental inventory"]
            BOOT["<b>Enrollment Adapter (Slice 02)</b><br/>[Component — Bootstrap & Enrollment]<br/>Idempotently provisions working copy,<br/>deploy key path, and user scheduler"]
        end
    end

    CTRL -->|"Requests upstream revision sync"| SYNC
    CTRL -->|"Resolves profile-matched items & target inventory"| PROF
    CTRL -->|"Plans idempotent actions & orphan removals"| DIFF
    CTRL -->|"Reads & persists status transitions"| STORE
    DIFF -->|"Executes file writes & prunes (unless check mode)"| APPLY
    APPLY -. "Journals each written path before next step (D4)" .-> STORE
    BOOT -->|"Hands off into first reconcile"| CTRL

    classDef core fill:#eff6ff,stroke:#2563eb,color:#1e3a8a
    classDef shell fill:#fffbeb,stroke:#d97706,color:#78350f

    class CTRL,PROF,DIFF core
    class SYNC,APPLY,STORE,BOOT shell
```

---

## 4. Key Assumptions & Open Questions

- **Topology equivalence (Löyly Discovery §5):** Each managed machine runs a standalone modular-monolith CLI container (`C2`) with zero central control-plane server; fleet-wide status inspection works by invoking each machine's local status command directly or over an operator's remote shell.
- **Resolved boundary (`Q9`):** No container or component ever requests administrative elevation; any privileged machine setup remains a manual operator step outside the system boundary.
- **Open architectural inputs (deferred to Slice 02):** Exact drift-interval policy (`Q2`), non-file unprivileged resource adapters (`Q3`), profile-detection rules (`Q4`), and zero-state bootstrap script handoff (`Q8`).
