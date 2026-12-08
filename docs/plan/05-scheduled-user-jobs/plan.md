# Slice 05 Plan: Declarative Unprivileged User Background Jobs (`05-scheduled-user-jobs`)

- **Status:** `ready-for-development`
- **Grounding:** [`docs/wiki/index.md`](../../wiki/index.md), [`docs/wiki/requirements.md`](../../wiki/requirements.md) (`UR-14`, `SR-24`–`SR-26`), [`raw/interviews/2026-12-07-owner-scheduled-user-jobs.md`](../../../raw/interviews/2026-12-07-owner-scheduled-user-jobs.md)
- **Behavioral Spec:** [`spec.feature`](spec.feature) (`@item-05-001`–`@item-05-006`)
- **Design Decisions:** [`decisions.md`](decisions.md) (`D5-1`–`D5-4`)
- **Formal Model:** [`specs/scheduled-user-jobs.allium`](../../../specs/scheduled-user-jobs.allium)

## Goal

Allow operators to declare unprivileged user-scope background jobs (such as a customizable 30-minute desktop notification banner) as structured data inside the desired-state catalog — with zero hardcoded raw scheduler markup — and converge their manifests and scheduler registration idempotently during automated pull reconciliation.

## Scope

1. **Declarative job rendering & registration (`@item-05-001`):** Declare job label, argument vector, schedule (periodic interval, calendar time, or keep-alive), optional working directory/environment/log paths, and profile set; expand template variables, render a valid deterministic scheduler manifest inside the user's home directory, and register the job in user scope.
2. **Idempotent no-op on unchanged jobs (`@item-05-002`):** Repeated or forced reconciliation with an unchanged rendered manifest and already-registered job performs zero manifest writes and zero scheduler reload operations.
3. **Reload on definition or variable update (`@item-05-003`):** Changing a job's schedule, arguments, or local template variable overrides re-renders the manifest and cleanly unloads and re-registers the job.
4. **Automatic unload & manifest pruning (`@item-05-004`):** Removing a job declaration from the catalog or switching active profiles automatically unregisters the job from the user scheduler and removes its manifest while leaving unmanaged user jobs untouched.
5. **Pre-flight safety & unprivileged boundary (`@item-05-005`):** Refuse invalid job labels (path traversal, slashes, whitespace, leading dashes), empty argument lists, invalid schedules, paths escaping user home (including symlinks), or administrative elevation wrappers before writing disk or calling the scheduler.
6. **Non-mutating preview (`@item-05-006`):** Check mode reports planned job creations, reloads, and orphan unloads without writing manifests or invoking the scheduler.
