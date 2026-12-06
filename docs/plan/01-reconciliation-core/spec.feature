Feature: Reconciliation core
  A personal machine bootstraps and continuously reconciles declared user-space
  files from a versioned desired-state catalog. Every reconciliation run is
  strictly unprivileged and idempotent, skips redundant work when an already
  ready machine is at the latest revision, prunes orphaned managed files
  without touching unmanaged files, supports durable suspend and resume, and
  reports machine health in a single-line status summary.

  Rule: A fresh machine starts with a safe baseline and bootstraps idempotently

    @item-01-001
    Scenario: Fresh machine reports not-ready baseline status
      Given a fresh machine with no persisted reconciliation status
      When the operator inspects machine status
      Then status reports ready as false
      And status reports suspended as false
      And status reports revision as "none"
      And status reports managed file count as 0
      And status reports last reconciliation time as "never"
      And no error line is reported

    @item-01-002
    Scenario: First reconciliation bootstraps profile-matched managed files and persists ready status
      Given a fresh machine with active profile "workstation"
      And the upstream desired-state catalog at revision "rev-101" declares managed file "shell-aliases" for profiles "workstation,compact"
      When reconciliation runs
      Then managed file "shell-aliases" is written with its declared content
      And status reports ready as true
      And status reports last applied revision as "rev-101"
      And status reports last attempted revision as "rev-101"
      And status tracks "shell-aliases" in the managed file inventory
      And status reports no error

    @item-01-003
    Scenario: Repeating forced reconciliation against the same revision is strictly idempotent
      Given a machine with active profile "workstation" already converged at revision "rev-101" with managed file "shell-aliases"
      When forced reconciliation runs twice in succession against revision "rev-101"
      Then the second pass performs zero file mutations
      And managed file "shell-aliases" keeps its exact declared content
      And the managed file inventory remains unchanged

  Rule: Revision tracking skips unchanged ready state unless forced

    @item-01-004
    Scenario: Ready machine at the latest revision short-circuits as a no-op
      Given a ready machine with active profile "workstation" at last applied revision "rev-101"
      And the upstream desired-state catalog remains at revision "rev-101"
      When reconciliation runs without force
      Then reconciliation reports a no-op for revision "rev-101"
      And no managed files are rewritten or pruned
      And status remains ready at revision "rev-101"

    @item-01-005
    Scenario: Forced reconciliation bypasses the revision cache to repair local drift
      Given a ready machine with active profile "workstation" at last applied revision "rev-101"
      And managed file "shell-aliases" was manually modified on disk
      And the upstream desired-state catalog remains at revision "rev-101"
      When forced reconciliation runs
      Then managed file "shell-aliases" is restored to its declared content
      And status remains ready at revision "rev-101"

    @item-01-006
    Scenario: Upstream sync failure marks not-ready while preserving prior inventory and last applied revision
      Given a ready machine at last applied revision "rev-101" with managed file "shell-aliases" in inventory
      And syncing the upstream desired-state catalog fails with "non-fast-forward update rejected"
      When reconciliation runs
      Then reconciliation exits with failure
      And status reports ready as false
      And status records error "non-fast-forward update rejected"
      And status preserves last applied revision as "rev-101"
      And status preserves "shell-aliases" in the managed file inventory
      And managed file "shell-aliases" on disk remains untouched

  Rule: Inventory pruning removes only orphaned managed files within the active profile

    @item-01-007
    Scenario: Deleting a managed file from desired state prunes only the orphaned file
      Given a ready machine with active profile "workstation" at revision "rev-101"
      And managed files "shell-aliases" and "editor-dropin" exist on disk and are tracked in inventory
      And an unmanaged personal file "local-notes" exists on disk and is not in inventory
      And the upstream desired-state catalog advances to revision "rev-102" declaring only "shell-aliases"
      When reconciliation runs
      Then orphaned file "editor-dropin" is deleted from disk and logged as pruned
      And managed file "shell-aliases" remains on disk
      And unmanaged file "local-notes" remains untouched on disk
      And status records last applied revision as "rev-102" with only "shell-aliases" in inventory

    @item-01-008
    Scenario: Profile filtering applies and tracks only resources matching the active machine profile
      Given a fresh machine with active profile "compact"
      And the upstream desired-state catalog at revision "rev-201" declares managed file "portable-only" for profile "workstation"
      And the catalog declares managed file "shared-env" for profiles "workstation,compact"
      When reconciliation runs
      Then managed file "shared-env" is written and tracked in inventory
      And managed file "portable-only" is not written and not tracked in inventory

  Rule: Durable suspend and resume control background runs without scheduler edits

    @item-01-009
    Scenario: Suspended machine skips unattended reconciliation without fetching or mutating state
      Given a machine whose persisted status has suspended set to true at last applied revision "rev-101"
      And the upstream desired-state catalog has advanced to revision "rev-102"
      When reconciliation runs without force
      Then reconciliation exits cleanly with a suspended notice
      And the upstream catalog is not synced
      And no files on disk are created, modified, or deleted
      And status remains at last applied revision "rev-101" with suspended set to true

    @item-01-010
    Scenario: Resuming clears only the suspended flag and preserves all other status fields
      Given a suspended ready machine at last applied revision "rev-101" with managed file "shell-aliases" in inventory
      When the operator resumes reconciliation
      Then status reports suspended as false
      And status preserves ready as true, last applied revision as "rev-101", and "shell-aliases" in inventory

    @item-01-011
    Scenario: Forced reconciliation while suspended converges drift and keeps suspension active
      Given a suspended machine with active profile "workstation" at last applied revision "rev-101"
      And managed file "shell-aliases" was modified locally on disk
      When forced reconciliation runs
      Then managed file "shell-aliases" is restored to its declared content
      And status reports ready as true at revision "rev-101"
      And status preserves suspended as true

  Rule: Failures preserve safety invariants and remain strictly unprivileged

    @item-01-012
    Scenario: Partial convergence failure journals written files into inventory and recovers cleanly on retry
      Given a ready machine with active profile "workstation" at revision "rev-101" with empty inventory
      And the upstream desired-state catalog at revision "rev-102" declares valid file "shell-aliases" followed by an unwritable target file "broken-target"
      When reconciliation runs
      Then reconciliation exits with failure
      And status reports ready as false with last attempted revision "rev-102" and last applied revision "rev-101"
      And status journals "shell-aliases" in the managed file inventory so it cannot leak as an orphan
      When the catalog advances to revision "rev-103" declaring only "shell-aliases" and reconciliation runs again
      Then reconciliation succeeds and reports ready as true at revision "rev-103" with no error

    @item-01-013
    Scenario: Resource requiring administrative elevation is refused in unprivileged automation
      Given a ready machine with active profile "workstation" at revision "rev-101"
      And the upstream desired-state catalog at revision "rev-102" declares a resource marked as requiring administrative elevation for profile "workstation"
      When reconciliation runs
      Then reconciliation exits with failure refusing administrative elevation
      And no files on disk are modified
      And status reports ready as false with last attempted revision "rev-102" and last applied revision "rev-101"

  Rule: Operators can preview changes non-destructively and inspect status at a glance

    @item-01-014
    Scenario: Check mode previews planned file writes and orphan prunes without mutating disk, working copy, or status
      Given a ready machine with active profile "workstation" at revision "rev-101" with managed files "shell-aliases" and "editor-dropin"
      And the upstream desired-state catalog at revision "rev-102" updates "shell-aliases", adds "prompt-config", and removes "editor-dropin"
      When reconciliation runs in check mode
      Then check output reports planned update for "shell-aliases", creation for "prompt-config", and prune for "editor-dropin"
      And "editor-dropin" still exists on disk and "prompt-config" is not created
      And the local working-copy revision remains at "rev-101"
      And persisted status remains unchanged at revision "rev-101"

    @item-01-015
    Scenario: Status summary prints one scannable line plus an error line when unhealthy
      Given a machine whose persisted status has ready false, suspended false, last applied revision "rev-101", 2 managed files, last reconciliation timestamp "2026-12-06T18:00:00Z", and error "target path not writable"
      When the operator inspects machine status
      Then the first output line contains readiness, suspension, revision "rev-101", managed file count 2, and timestamp "2026-12-06T18:00:00Z"
      And an error line displays "target path not writable"

  Rule: Concurrency, home containment, and catalog integrity are enforced pre-flight

    @item-01-016
    Scenario: Overlapping mutating reconciliation is refused cleanly while another run holds the machine lock
      Given a machine where a mutating reconciliation run is currently holding the per-machine lock
      When a second mutating reconciliation starts concurrently
      Then the second run exits cleanly with a lock-held notice without mutating disk or status
      And no false upstream sync error is recorded

    @item-01-017
    Scenario: Target paths outside the user home directory or using path traversal are refused pre-flight
      Given a ready machine with active profile "workstation" at revision "rev-101"
      And the upstream desired-state catalog at revision "rev-102" declares a managed file resolving outside the user home directory without an elevation flag
      When reconciliation runs
      Then reconciliation exits with failure refusing out-of-home target paths
      And no files on disk are created or modified
      And status preserves last applied revision as "rev-101"

    @item-01-018
    Scenario: Duplicate canonical target paths or unsupported resource kinds are refused pre-flight
      Given a ready machine with active profile "workstation" at revision "rev-101"
      And the upstream desired-state catalog at revision "rev-102" declares two managed files resolving to the same canonical target path for profile "workstation"
      When reconciliation runs
      Then reconciliation exits with failure refusing duplicate target paths
      And no files on disk are created or modified
      And status preserves last applied revision as "rev-101"
