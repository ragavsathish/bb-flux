# Slice 05 Design Decisions (`D5-1`–`D5-4`)

Grounded in [`docs/wiki/requirements.md`](../../wiki/requirements.md) (`UR-14`, `SR-24`–`SR-26`) and [`raw/interviews/2026-12-07-owner-scheduled-user-jobs.md`](../../../raw/interviews/2026-12-07-owner-scheduled-user-jobs.md).

- **D5-1 — Structured data over raw scheduler markup:**
  Operators declare user-scope background jobs as structured catalog records (label, program argument vector, schedule fields, optional environment map, working directory, log paths, and profile set) rather than embedding raw XML/YAML blobs. The reconciler expands `{{var}}` placeholders from the merged variable context and renders the deterministic scheduler manifest automatically.
- **D5-2 — Content-addressed reload and strict idempotency:**
  Reconciliation compares the newly rendered manifest against the on-disk manifest and checks whether the label is currently loaded in the user scheduler. If the manifest is unchanged and the job is already loaded, reconciliation performs zero writes and zero reload calls. If the manifest changed or the job is not loaded, the reconciler atomically writes the manifest, unloads any stale registration, and loads the updated manifest.
- **D5-3 — Dedicated job inventory for safe orphan unload & pruning:**
  Persisted reconciliation status tracks managed background job labels separately from generic managed files. When a declared job is removed from the catalog or excluded by a profile switch, reconciliation unloads the job from the user scheduler and deletes its manifest without affecting any unmanaged user jobs.
- **D5-4 — Pre-flight safety & strict unprivileged boundary:**
  Job labels must match strict safe identifier rules (no path separators, traversal segments, whitespace, or leading dashes). Program argument vectors must be non-empty and must not invoke administrative elevation wrappers (preserving `SR-15`). Optional working-directory and log paths must resolve strictly inside the user's home directory.
