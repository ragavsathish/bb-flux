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
- [`sources/2026-12-06-owner-brewfile.md`](sources/2026-12-06-owner-brewfile.md) — Verbatim owner Mac baseline Brewfile (1 tap, 9 CLI/VM formulae, 1 font cask, 4 desktop app casks, 3 AI agent/IDE casks; all unprivileged per `Q9`).
- [`sources/2026-12-06-owner-global-cli-tools.md`](sources/2026-12-06-owner-global-cli-tools.md) — Verbatim owner `global-cli-tools` `package.json` (`@mariozechner/pi-coding-agent`, `@mariozechner/pi-durable`) tracked as a managed file for now, plus `tap "borkdude/brew"` confirmation.
- [`sources/2026-12-06-owner-full-setup-edn.md`](sources/2026-12-06-owner-full-setup-edn.md) — Verbatim owner full MacBook Air + Mac mini EDN catalog (`:vars`, `:dir`, `:file` with `:mode`, `:line`, `:bun-bundle`, `:cmd`, `:brew-service`, and elevated steps) plus architectural decisions (pure pull for unprivileged, "Sudo is push", and untracked machine-local variable overrides).

## Discovery Interviews (`raw/interviews/`)

- [`interviews/2026-12-06-owner-bootstrap-intent.md`](interviews/2026-12-06-owner-bootstrap-intent.md) — Verbatim owner clarification establishing the core domain intent: continuous-reconciliation inspiration applied specifically to machine bootstrap, with strict idempotency as a foundational property.
- [`interviews/2026-12-06-owner-privilege-boundary.md`](interviews/2026-12-06-owner-privilege-boundary.md) — Verbatim owner decision establishing the strict privilege boundary: automated jobs run without `sudo`; any privileged `sudo` actions remain manual.
- [`interviews/2026-12-06-owner-discovery-process-and-ots-risk.md`](interviews/2026-12-06-owner-discovery-process-and-ots-risk.md) — Verbatim owner directives establishing strict separation between User/Domain Discovery and Technical Discovery, lean OTS risk analysis inspired by structured risk registers and `scope-impact/rdm` (inspiration only, not formal regulatory compliance), and keeping all current work strictly within Discovery.
- [`interviews/2026-12-07-owner-world-harness.md`](interviews/2026-12-07-owner-world-harness.md) — Verbatim owner directive establishing that the Build-the-World external integration harness must be formally specified (stack-free Slice 04), use realistic local daemons/mocks wherever possible, and undergo clean-room regeneration and mutation-killing grading.
- [`interviews/2026-12-07-owner-scheduled-user-jobs.md`](interviews/2026-12-07-owner-scheduled-user-jobs.md) — Verbatim owner directive to manage user-scope background jobs declaratively without raw markup (including a 30-minute custom macOS sidebar notification).
