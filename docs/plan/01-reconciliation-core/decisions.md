# Decisions: slice 01-reconciliation-core

A decision selects one branch and prunes the rest before implementation begins.
Grounded in [`plan.md`](plan.md) and
[`docs/wiki/problem-statements-and-tensions.md`](../../wiki/problem-statements-and-tensions.md).
Any divergence discovered during implementation is appended here alongside the
verification trail.

## D1: Slice 01 covers reconciliation control + managed files; other resource kinds move to Slice 02

Raw evidence in [`raw/sources/2026-12-06-initial-reconciler-notes.md`](../../../raw/sources/2026-12-06-initial-reconciler-notes.md)
fully specifies the reconciliation control loop, durable status, profile
filtering, and managed-file inventory pruning, whereas additional resource kinds
(user packages, user settings, user services) remain open (`Q3`). Slice 01
establishes the complete idempotent reconciliation substrate over managed files
so every control-loop invariant can be verified end-to-end without inventing
uncaptured resource schemas. *Pruned from Slice 01:* package/settings/service
providers (deferred to Slice 02).

## D2: Unprivileged user scope is enforced by refusal (Q9 resolved)

Per [`raw/interviews/2026-12-06-owner-privilege-boundary.md`](../../../raw/interviews/2026-12-06-owner-privilege-boundary.md)
(`Q9` resolved), automated bootstrap and background reconciliation never invoke
or request administrative elevation; elevated setup is strictly manual. Any
catalog entry matched for the active profile that declares administrative
elevation causes reconciliation to fail cleanly before mutating disk and records
a clear error in status. *Pruned:* interactive elevation prompts, elevated
background daemons, and privilege-escalation wrappers.

## D3: Revision short-circuit uses explicit force in Slice 01; forced runs preserve suspension (Q2, Q7)

When `ready = true` and the synced revision equals `last-applied-rev`,
unattended runs short-circuit as a no-op unless explicitly forced. Automatic
time-based drift intervals (`Q2`) are deferred to Slice 02 so Slice 01 has no
hidden wall-clock expiry branch. Consistent with Excerpt 2 of the raw notes,
running forced reconciliation while suspended (`Q7`) repairs local drift and
records readiness while preserving `suspended = true`, leaving scheduled ticks
paused until the operator explicitly runs `resume`. *Pruned from Slice 01:*
implicit auto-resume on force and automatic drift-interval timers.

## D4: Partial failure journals already-written managed files into inventory (Q5)

To satisfy strict idempotency (`UR-07`, `SR-14`) across interrupted bootstrap
and partial-convergence failures, every managed file successfully written during
a run is recorded into persisted inventory even if a later resource in the same
run fails. On failure, `ready` becomes `false`, `last-attempted-rev` records the
failed revision, `last-applied-rev` does **not** advance, and the error is
persisted—ensuring retries converge cleanly and no partially written file ever
becomes an untracked orphan. *Pruned:* batch-only inventory writes that forget
files created before a mid-run error.

## D5: Check mode previews mutations and orphan prunes without modifying disk or status (Q6)

Excerpt 2 includes a check flag on orphan pruning; Slice 01 promotes this to a
first-class read-only `check` mode over the full reconciliation pass. In check
mode, the reconciler evaluates profile-filtered managed files and orphan
removals and reports the planned actions without writing or deleting files on
disk and without advancing persisted status. *Pruned from Slice 01:* remote
push orchestration (remote inspection runs the machine's own status/check
command).

## D6: Canonical fleet identifier is configuration, never a hardcoded prototype name (Q1)

Excerpt 1 establishes that one canonical fleet identifier must match across the
working copy path, deploy credential identity, local state directory, and
background scheduler label, while Excerpt 2 uses a different legacy folder name.
Slice 01 treats the canonical fleet identifier as a single configuration input
from which all operational paths derive, so no prototype folder name is
hardcoded into domain rules or specs. *Pruned:* hardcoded legacy directory
names.

## D7: Cycle 01 clean-room regeneration tightened six safety invariants (S1–S6)

A fresh clean-room regeneration cycle (15/15 black-box pass on initial scenarios)
exposed six spec blind spots via adversarial probing and Run 1 vs. Clean-Room
diffing. Added to Slice 01 before locking: (1) per-machine single-flight lock
for concurrent mutating runs (`@item-01-016`), (2) strict user-home containment
rejecting out-of-home paths and path traversals pre-flight (`@item-01-017`),
(3) check mode must not advance the local working-copy revision and works
read-only while suspended (`@item-01-014`), (4) pre-flight rejection of
duplicate canonical target paths and unsupported kinds (`@item-01-018`),
(5) atomic temp-file replacement for managed file updates + graceful corrupt
status diagnostics, and (6) incremental orphan-removal journaling + silent drop
of already-absent orphans.
