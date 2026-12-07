# Slice 03 Design Decisions (`D3-1`–`D3-6`)

Grounded in [`docs/wiki/requirements.md`](../../wiki/requirements.md) (`UR-08`–`UR-12`, `SR-15`–`SR-20`) and [`raw/sources/2026-12-06-owner-full-setup-edn.md`](../../../raw/sources/2026-12-06-owner-full-setup-edn.md).

- **D3-1 — Untracked machine-local variable overlay & strict pre-flight placeholder check:**
  Catalog variable defaults are overlaid with an untracked local variables file located inside the machine's canonical state directory. Template placeholders `{{name}}` are expanded across managed content, line text, and command templates before convergence. If any referenced variable is missing, empty, or still an angle-bracket placeholder (`<...>`), pre-flight validation fails before any write.
- **D3-2 — Home-contained directories and explicit POSIX permission modes:**
  Managed directories and files accept optional POSIX permission strings (symbolic 9-character form such as `rwx------` / `rw-------` or 3–4 digit octal strings). Invalid mode syntax and paths escaping the user's home directory (including via symlinked parent directories) are rejected pre-flight.
- **D3-3 — Idempotent line splicing (`:top` / `:bottom`) with non-destructive line pruning:**
  Multiple line declarations may target the same shared user-owned file (for example, shell initialization or remote client configuration). A line declaration may not collide with a full-ownership file declaration for the same canonical path. Missing lines are inserted at the top (`:top`) or appended at the bottom (`:bottom`, default); already-present lines are a no-op. Tracked lines live in a dedicated persisted line inventory so removing a declaration prunes only that line while preserving all unmanaged lines and the host file.
- **D3-4 — Secondary unprivileged user-space tool-bundle directories:**
  Tool-bundle declarations point to a home-contained directory containing a manifest file and execute an unprivileged bundle converger when dependencies are missing or the manifest changed, skipping work when already converged.
- **D3-5 — Unprivileged check-then-apply commands with elevation guardrail:**
  Check-then-apply commands run their read-only check first and skip apply when the check succeeds. Any command inside automated resources marked elevated or invoking an administrative elevation wrapper is rejected pre-flight, preserving `SR-15` (`Q9`).
- **D3-6 — Pull-for-unprivileged, Push-for-elevated separation:**
  Automated pull converges each machine locally by profile (`workstation`, `compact`, etc.) and never runs or blocks on deliberate manual steps stored in the separate `manual` catalog section. Meanwhile, any elevated resource placed inside automated `resources` continues to trigger pre-flight refusal (`@item-01-013`). Operators inspect elevated steps via the read-only manual checklist and execute them only via an explicit interactive push command (supporting a non-mutating preview flag and optional remote target host selector).
- **D3-7 — Single-session batched manual push & strict remote host validation:**
  Remote push target identifiers must pass strict identifier validation (rejecting leading dashes, whitespace, and shell metacharacters) before any transport invocation. All read-only checks for a host run first; if one or more steps are pending, they execute inside a single interactive elevation session per host so the operator authenticates at most once, and zero elevation sessions open once all checks pass.
- **D3-8 — Idempotent private transfer of untracked machine-local variables:**
  An explicit operator sync command transfers the untracked machine-local variables file to a validated remote fleet host with private directory/file permissions, previews without mutating in dry-run mode, refuses missing local files or unsafe host identifiers pre-flight, and short-circuits as a no-op when the remote content digest already matches.
