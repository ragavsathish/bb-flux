Feature: Slice 05 — Declarative Unprivileged User Background Jobs
  As a fleet operator
  I want to declare user-scope background jobs as structured data without raw markup
  So that recurring tasks like a 30-minute custom notification converge, reload,
  and prune cleanly and idempotently in unprivileged user scope.

  @item-05-001
  Scenario: Declarative user background job renders manifest and registers once in user scope
    Given a desired-state catalog declaring an unprivileged user background job with a 30-minute interval and templated notification arguments
    And concrete values for the notification template variables
    When reconciliation runs for the matching profile
    Then the reconciler renders a valid deterministic scheduler manifest inside the user's home directory without raw markup in the catalog
    And registers the job with the user scheduler and records its label in persisted job inventory

  @item-05-002
  Scenario: Repeat reconciliation with unchanged job definition is a strict no-op
    Given a machine with a converged and currently loaded user background job
    When forced reconciliation runs again with an unchanged job definition and variables
    Then the reconciler performs zero manifest rewrites and zero scheduler unload or register calls

  @item-05-003
  Scenario: Updating a declared job's schedule or template variables reloads the job cleanly
    Given a machine with a converged user background job using default notification text
    When the operator overrides the notification message in local variables or changes the interval and reconciles
    Then the reconciler re-renders the scheduler manifest with the updated values
    And unloads the prior registration and registers the updated job once

  @item-05-004
  Scenario: Removing a declared job or switching profiles unloads and deletes only managed jobs
    Given a machine with one managed background job in persisted job inventory and one unmanaged user background job on disk
    When the managed job is removed from the catalog or excluded by a profile switch and reconciliation runs
    Then the reconciler unloads the removed managed job from the user scheduler and deletes its manifest
    And the unmanaged user background job remains untouched on disk and in the scheduler

  @item-05-005
  Scenario: Unsafe job labels, invalid schedules, home-escaping paths, and elevated commands are refused pre-flight
    Given a desired-state catalog declaring a background job with a traversal label, empty program list, non-positive interval, path escaping user home, or an administrative elevation wrapper
    When reconciliation runs
    Then pre-flight validation fails before writing any manifest or invoking the user scheduler
    And status preserves the prior last applied revision

  @item-05-006
  Scenario: Check mode previews planned job creation, reload, and orphan unload without mutating state
    Given a machine with a pending new background job, a modified background job, and a removed managed background job
    When reconciliation runs in check mode
    Then check output lists the planned create, reload, and unload actions
    And zero manifests are written or deleted and the user scheduler is not invoked for mutation
