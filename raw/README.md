# Immutable Source Evidence (`raw/`)

This directory holds the append-only, unmodified source evidence from which the
stack-free domain wiki ([`docs/wiki/index.md`](../docs/wiki/index.md)) is
distilled.

**Rules (Löyly Module A Discovery):**
1. Never edit captured raw evidence after it is recorded; add new dated files
   when additional interviews, notes, or references arrive.
2. Every file under `raw/` (except `SHA256SUMS` itself) is hashed in
   [`SHA256SUMS`](SHA256SUMS) and verified by [`harness/check-docs.sh`](../harness/check-docs.sh).
3. Implementation/tool vocabulary is allowed here because `raw/` captures what
   was actually written or said; [`docs/wiki/`](../docs/wiki/) translates these
   facts into stack-free domain rules and cites the exact `raw/` source.

## Captured Sources (`raw/sources/`)

- [`sources/2026-12-06-initial-reconciler-notes.md`](sources/2026-12-06-initial-reconciler-notes.md) — Verbatim initial design notes covering consistent fleet/operational naming across clone path, deploy key, and scheduled job identity, plus continuous-reconciliation primitives (revision tracking, persisted status & inventory, orphan file pruning, suspend/resume, forced reconciliation, and daily operator workflow).

## Discovery Interviews (`raw/interviews/`)

- [`interviews/2026-12-06-owner-bootstrap-intent.md`](interviews/2026-12-06-owner-bootstrap-intent.md) — Verbatim owner clarification establishing the core domain intent: continuous-reconciliation inspiration applied specifically to machine bootstrap, with strict idempotency as a foundational property.
- [`interviews/2026-12-06-owner-privilege-boundary.md`](interviews/2026-12-06-owner-privilege-boundary.md) — Verbatim owner decision establishing the strict privilege boundary: automated jobs run without `sudo`; any privileged `sudo` actions remain manual.
- [`interviews/2026-12-06-owner-discovery-process-and-ots-risk.md`](interviews/2026-12-06-owner-discovery-process-and-ots-risk.md) — Verbatim owner directives establishing strict separation between User/Domain Discovery and Technical Discovery, lean OTS risk analysis inspired by structured risk registers and `scope-impact/rdm` (inspiration only, not formal regulatory compliance), and keeping all current work strictly within Discovery.
