Feature: Convergers, Local Variables, and Manual Push (Slice 03)
  As a fleet operator running strictly unprivileged pull reconciliation across machines
  I want template variables with local overrides, directory/file permissions, idempotent shared-file lines,
  secondary user-space tool bundles, unprivileged check-then-apply commands, and an explicit interactive
  manual-push workflow for elevated administrative steps.

  @item-03-001
  Scenario: Local variables override catalog defaults and expand templates cleanly
    Given a desired-state catalog declares variable defaults and a templated managed file
    And an untracked machine-local variables file overrides those variables
    When reconciliation runs
    Then the managed file is written with the local variable values substituted
    And no placeholder tokens remain in the written file

  @item-03-002
  Scenario: Missing or unreplaced placeholder variable fails pre-flight before any write
    Given a desired-state catalog contains a templated managed file whose variable is missing or still an angle-bracket placeholder
    And no local override provides a concrete value
    When reconciliation runs
    Then reconciliation fails pre-flight with a template-variable error
    And zero files are written to disk

  @item-03-003
  Scenario: Managed directories and files converge explicit POSIX permissions inside user home
    Given a desired-state catalog declares a managed directory with mode "rwx------" and a managed file with mode "rw-------" inside the user home
    When reconciliation runs twice with force
    Then the directory and file exist with the requested permissions
    And the second pass performs zero redundant writes

  @item-03-004
  Scenario: Directory or tool-bundle path outside user home or invalid permission mode is refused pre-flight
    Given a desired-state catalog declares a directory outside the user home or an invalid permission mode
    When reconciliation runs
    Then reconciliation refuses the run pre-flight before mutating disk

  @item-03-005
  Scenario: Managed lines splice idempotently at top and bottom without clobbering unmanaged content
    Given a shared user-owned file already contains unmanaged lines
    And the desired-state catalog declares a top-pinned line and two bottom-appended lines
    When reconciliation runs twice with force
    Then the top-pinned line appears first and both bottom lines appear without duplicating any line
    And all original unmanaged lines remain intact

  @item-03-006
  Scenario: Removing a managed line declaration prunes only that line without deleting the shared file
    Given a shared user-owned file contains unmanaged lines and a previously converged managed line
    When the managed line declaration is removed in a new revision and reconciliation runs
    Then only the removed managed line is deleted from the file
    And the shared file and all unmanaged lines remain intact

  @item-03-007
  Scenario: Unprivileged user-space tool-bundle directory converges idempotently
    Given a desired-state catalog declares a home-contained tool-bundle directory
    When reconciliation runs on a fresh directory and then runs again with force
    Then the tool-bundle converger installs dependencies on the first pass
    And reports already converged with no redundant installation on the second pass

  @item-03-008
  Scenario: Unprivileged check-then-apply command skips apply when check passes and refuses elevated commands
    Given a desired-state catalog declares an unprivileged check-then-apply command
    When the check fails on the first pass and succeeds on the second pass
    Then apply runs once on the first pass and is skipped on the second pass
    And any automated command requesting administrative elevation is refused pre-flight

  @item-03-009
  Scenario: Dedicated manual-push catalog does not block automated pull and surfaces in manual checklist
    Given a desired-state catalog has unprivileged automated resources and elevated steps in the separate manual section
    When automated pull reconciliation runs
    Then unprivileged resources converge normally without executing any manual step
    And the read-only manual checklist reports the elevated steps for the active profile

  @item-03-010
  Scenario: Explicit interactive push command previews in dry-run and executes idempotently when invoked
    Given a desired-state catalog defines elevated steps in the manual section for a target host
    When the operator runs manual push with preview enabled
    Then exact planned commands are printed with zero executions
    And when the operator runs manual push without preview, each step runs check-then-apply idempotently

  @item-03-011
  Scenario: Unsafe remote host identifiers and wrapped elevation commands are refused pre-flight
    Given a manual push target host starts with a leading dash or contains shell metacharacters or whitespace
    Or an automated command resource wraps administrative elevation through a path prefix or subshell wrapper
    When manual push or automated reconciliation runs
    Then the unsafe host identifier or wrapped elevation command is refused pre-flight before execution

  @item-03-012
  Scenario: Manual push batches all pending elevated steps for one host into a single interactive session
    Given a desired-state catalog defines multiple pending elevated manual steps for the same target host
    When the operator runs manual push without preview twice in succession
    Then the first run checks all steps and executes all pending steps inside a single interactive elevation session for that host
    And the second run sees all checks pass and opens zero elevation sessions

  @item-03-013
  Scenario: Local variable synchronization copies untracked overrides idempotently with private permissions
    Given a machine has an untracked local variables file and a valid remote target host
    When the operator previews and then runs variable synchronization twice against the remote host
    Then preview mode reports the planned private transfer without mutating the remote host
    And the first run transfers the file with private directory and file permissions
    And the second run detects a matching digest and skips transfer as a no-op
    And unsafe remote host names or a missing local variables file are refused pre-flight
