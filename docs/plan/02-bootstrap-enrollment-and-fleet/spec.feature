Feature: Bootstrap enrollment and fleet expansion
  Extends Slice 01 with idempotent unprivileged machine enrollment, consistent
  canonical fleet naming across operational surfaces, optional periodic drift
  interval convergence, precedence-based multi-machine profile resolution, and
  additive non-upgrading unprivileged package convergence with a manual
  checklist for elevated items.

  Rule: Operational surfaces derive consistently from one canonical fleet identifier

    @item-02-001
    Scenario: Enrolling a machine aligns working copy, deploy credential, state store, and user scheduler label
      Given a fresh machine in unprivileged user scope with canonical fleet identifier "fleet-ops"
      When machine bootstrap enrollment runs
      Then the working copy path, deploy credential path, local state directory, and user background scheduler definition all derive from "fleet-ops"
      And the user background scheduler definition is written inside user scope without requesting elevation

    @item-02-002
    Scenario: Repeating machine bootstrap enrollment is strictly idempotent
      Given a machine already enrolled with canonical fleet identifier "fleet-ops"
      When machine bootstrap enrollment runs a second time
      Then the second enrollment performs zero file mutations
      And existing state directory and user scheduler definition remain intact with zero duplicates

  Rule: Drift interval and multi-machine profiles extend steady-state reconciliation

    @item-02-003
    Scenario: Drift interval triggers convergence even when revision has not changed
      Given a ready machine at revision "rev-101" with a configured drift interval of 24 hours
      And managed file "shell-aliases" was modified locally on disk
      When reconciliation runs without force after 12 hours have elapsed
      Then reconciliation reports a no-op for revision "rev-101"
      When reconciliation runs without force after 25 hours have elapsed
      Then reconciliation re-converges declared resources and restores "shell-aliases"

    @item-02-004
    Scenario: Machine resolves its active profile by deterministic precedence
      Given a catalog mapping host "compact-host" to profile "compact" and host "primary-host" to profile "workstation"
      When profile resolution runs for host "compact-host" with no local override
      Then the resolved profile is "compact"
      When a local machine profile file sets "workstation"
      Then the resolved profile is "workstation"
      When an explicit invocation override sets "compact"
      Then the resolved profile is "compact"

  Rule: Unprivileged package declarations converge additively while elevated packages remain manual

    @item-02-005
    Scenario: Unprivileged package declarations generate a deterministic profile-filtered manifest and converge additively
      Given a fresh machine with active profile "compact"
      And the desired-state catalog declares package source "core-tap" and package "fast-search" for profiles "workstation,compact"
      And the catalog declares desktop package "workstation-term" for profile "workstation" only
      When reconciliation runs
      Then the generated package manifest contains only "core-tap" and "fast-search" in deterministic order
      And package convergence runs in additive non-upgrading mode without removing ad-hoc operator packages
      And status reports ready as true

    @item-02-006
    Scenario: Elevated package declarations are refused from unattended automation and surfaced in a manual checklist
      Given a desired-state catalog declaring an unprivileged package "fast-search" and an elevated package "kernel-driver" for profile "workstation"
      When reconciliation runs for profile "workstation"
      Then reconciliation exits with failure refusing administrative elevation before mutating disk or installing packages
      When the operator requests the manual checklist for profile "workstation"
      Then the manual checklist lists "kernel-driver" and excludes "fast-search"

    @item-02-007
    Scenario: Repeating forced package convergence when already satisfied performs zero package installs
      Given a machine whose declared packages for profile "compact" are already satisfied
      When forced reconciliation runs against the same revision
      Then package convergence detects all declared packages are satisfied and skips installation

    @item-02-008
    Scenario: Check mode previews planned package manifest changes without running the package manager or mutating disk
      Given a ready machine at revision "rev-101" with active profile "compact"
      And the upstream desired-state catalog at revision "rev-102" adds unprivileged package "fast-search"
      When reconciliation runs in check mode
      Then check output reports the planned package manifest change including "fast-search"
      And the package manager is not invoked and persisted status remains at revision "rev-101"

  Rule: Cycle 02 hardening enforces identifier safety, profile-aware caching, and real-path containment

    @item-02-009
    Scenario: Unsafe package identifiers containing quotes, newlines, or whitespace are refused pre-flight
      Given a ready machine with active profile "compact" at revision "rev-101"
      And the upstream desired-state catalog at revision "rev-102" declares a package whose name contains quotes or a newline
      When reconciliation runs
      Then reconciliation exits with failure refusing unsafe package identifiers before generating a manifest or mutating disk
      And status preserves last applied revision as "rev-101"

    @item-02-010
    Scenario: Switching active profile at the same revision converges the new profile and prunes old profile files
      Given a ready machine converged at revision "rev-101" under profile "workstation" with workstation-only file "editor-dropin"
      And the upstream desired-state catalog remains at revision "rev-101" declaring "compact-only" for profile "compact"
      When the machine switches its active profile to "compact" and reconciliation runs without force
      Then reconciliation converges instead of short-circuiting as a no-op
      And "compact-only" is written, "editor-dropin" is pruned, and status records last applied profile "compact"

    @item-02-011
    Scenario: Invalid fleet identifiers and symlinks (parent or leaf, existing or dangling) escaping user home are refused pre-flight
      Given a machine invoked with an invalid fleet identifier containing path traversal characters
      When enrollment or reconciliation runs
      Then the command exits with failure refusing the invalid fleet identifier without mutating disk
      And when a managed target traverses a symlinked parent directory or is itself an existing or dangling leaf symlink pointing outside user home, reconciliation refuses pre-flight before mutating disk
