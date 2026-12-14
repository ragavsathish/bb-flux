# Slice 06 Plan: Drop-In Pull/Push Units, Multi-OS Enrollment & Cross-Host Verification (`06-dropin-units-and-multi-os`)

- **Status:** `ready-for-development`
- **Grounding:** [`docs/wiki/index.md`](../../wiki/index.md), [`docs/wiki/requirements.md`](../../wiki/requirements.md) (`UR-15`–`UR-17`, `SR-27`–`SR-30`), [`docs/wiki/fleet-and-profiles.md`](../../wiki/fleet-and-profiles.md), [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../../raw/sources/2026-12-06-initial-reconciler-notes.md)
- **Behavioral Spec:** [`spec.feature`](spec.feature) (`@item-06-001`–`@item-06-006`)
- **Design Decisions:** [`decisions.md`](decisions.md) (`D6-1`–`D6-5`)
- **Formal Model:** [`specs/dropin-units-and-multi-os.allium`](../../../specs/dropin-units-and-multi-os.allium)

## Goal

Replace monolithic per-tool convergers in the reconciler core with an ordered, privilege-separated drop-in unit architecture (`pull` vs. `push`) alongside minimal templated managed files, extend unprivileged enrollment across multiple operating system families, support hardware-gated and special-permission elevated push units, and codify cross-host verification invariants so the same fleet catalog and verification suite execute reliably across heterogeneous workstations.

## Scope

1. **Ordered drop-in pull unit contract (`@item-06-001`):** Discover lexically ordered unprivileged pull units, evaluate a tri-state readiness check (`converged`, `drifted`, `not-applicable`), run `apply` strictly on drift, and invoke optional `prune` when a previously applied unit is excluded by a profile switch.
2. **Privilege-separated drop-in push contract & pre-flight safety (`@item-06-002`):** Keep elevated push units strictly isolated from unattended pull, refuse unsafe unit identifiers, repository-escaping symlinks, missing declared variables, or elevation requests inside pull units pre-flight, and execute pending push units in one batched elevation session per host.
3. **Multi-OS unprivileged scheduled enrollment (`@item-06-003`):** Adapt machine enrollment automatically to the host operating system family, deriving all scheduler paths and identifiers from the canonical fleet name, activating the native user-scope periodic timer idempotently when a user session is active, and performing zero mutations on repeat enrollment.
4. **Hardware-gated elevated device push units (`@item-06-004`):** Self-skip cleanly (`not-applicable`) when the required operating system family or hardware sensor is absent; when present, configure the package source with automatic compatible-suite fallback on update failure, replace conflicting base packages, enable daemon and sleep/resume hooks when present, and insert elevated authentication policy idempotently before default auth includes.
5. **Special-permission elevated desktop bundle push units (`@item-06-005`):** Verify and converge installation directory, special setuid-class sandbox permission bits, desktop launcher metadata, icon asset, and executable symlink idempotently, detecting and repairing permission-bit drift cleanly.
6. **Cross-host verification invariants (`@item-06-006`):** Guarantee canonical path resolution across symlinked system temporary directories, special-bit permission inspection fidelity across platform utilities, and portable runtime and remote-transfer service lookup across heterogeneous host operating system families.
