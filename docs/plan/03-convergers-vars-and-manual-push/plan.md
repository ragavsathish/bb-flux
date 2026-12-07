# Slice 03 — Convergers, Local Variables, and Manual Push

- **Status:** `ready-for-development`
- **Upstream Grounding:**
  - [`docs/wiki/requirements.md`](../../wiki/requirements.md) (`UR-08`–`UR-12`, `SR-15`–`SR-20`)
  - [`docs/wiki/reconciliation-and-state.md`](../../wiki/reconciliation-and-state.md)
  - [`raw/sources/2026-12-06-owner-brewfile.md`](../../../raw/sources/2026-12-06-owner-brewfile.md)
  - [`raw/sources/2026-12-06-owner-global-cli-tools.md`](../../../raw/sources/2026-12-06-owner-global-cli-tools.md)
  - [`raw/sources/2026-12-06-owner-full-setup-edn.md`](../../../raw/sources/2026-12-06-owner-full-setup-edn.md)
- **Behavioral Spec:** [`spec.feature`](spec.feature) (`@item-03-001`–`@item-03-010`)
- **Decisions:** [`decisions.md`](decisions.md) (`D3-1`–`D3-6`)
- **Formal Model:** [`specs/convergers-and-manual-push.allium`](../../../specs/convergers-and-manual-push.allium)

## Scope

Extend the strictly unprivileged pull-based reconciliation loop with the remaining real-world declarative convergers required by multi-machine personal catalogs while establishing the clean architectural boundary: **unprivileged convergence is pull; elevated administration is explicit interactive push**.

1. **Template variables & untracked local overrides (`D3-1`):** Merge catalog defaults with an untracked machine-local variables file inside the per-machine state directory; fail pre-flight on missing, blank, or unreplaced placeholder tokens.
2. **Managed directories & permission modes (`D3-2`):** Declarative directory creation and optional permission mode convergence on managed directories and files, strictly contained inside the user's home directory.
3. **Idempotent shared-file line splicing (`D3-3`):** Insert exact single-line entries at `:top` or `:bottom` of shared user-owned files without clobbering unmanaged content, with separate line-level orphan pruning that never deletes the host file.
4. **Unprivileged tool-bundle directories & check-then-apply commands (`D3-4`, `D3-5`):** Converge secondary user-space tool-bundle directories and unprivileged check-then-apply commands idempotently; hard-refuse any elevated command inside automated resources.
5. **Non-blocking manual-push catalog & explicit push command (`D3-6`):** Separate deliberate elevated steps into a dedicated manual-push section that never blocks automated pull, can be listed read-only, and runs only when explicitly invoked via an interactive operator push workflow (locally or targeting a named remote host).
