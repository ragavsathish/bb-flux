Feature: Slice 04 — Build-the-World External Integration Harness
  As a fleet operator and verification engineer
  I want a realistic, isolated, two-machine external integration simulation universe
  So that any reconciler implementation is verified end-to-end against real protocols,
  stateful boundaries, fault injection, and sabotage checks without in-process mocks.

  @item-04-001
  Scenario: Isolated two-machine world bootstraps cleanly and tears down all daemons and temp files on exit
    Given the real desired-state catalog and a valid reconciler system-under-test
    When the integration world harness executes in default cleanup mode and again with the keep-on-exit flag
    Then default mode seeds an isolated upstream repository and two separate virtual machine homes, runs all checks to completion, removes its temporary workspace, and leaves zero lingering background daemons
    And keep-on-exit mode preserves the world workspace path for post-run inspection while still terminating all background daemons cleanly

  @item-04-002
  Scenario: Realistic remote transport and identity-agent daemon verify generated client configuration end-to-end
    Given the world harness starts a real unprivileged loopback remote-shell server and a real identity-agent socket holding an ephemeral keypair
    When the workstation converges its remote client configuration and connects to the compact peer for command execution and private file transfer
    Then the real remote client parses the generated include and host configuration files, authenticates via the live identity-agent socket, executes commands inside the virtual compact peer home, and transfers files into the peer home
    And any client invocation omitting the safe end-of-options separator before the host identifier is rejected

  @item-04-003
  Scenario: Realistic local network secret-store service enforces authentication, live lock state, and audit logging
    Given the world harness launches a local authenticated network secret-store server seeded with peer connection attributes and a sentinel elevation credential
    When the secret-store client reads configuration references during unlocked operation and again while the server is locked
    Then unlocked requests authenticate against the server, return exact secret values without touching disk files directly, and append server-side access audit entries
    And locked requests receive a failure response without exposing secret values

  @item-04-004
  Scenario: Stateful per-host OS-boundary simulators enforce syntax and per-session elevation isolation
    Given per-host persistent state stores for packages, bundles, services, power settings, virtualization runtimes, and elevation credentials
    When the workstation and compact peer invoke package, bundle, service, power, and elevation commands across separate sessions
    Then each host maintains independent state, rejects malformed package manifest lines or invalid JSON bundle manifests, verifies elevation credentials strictly from standard input without accepting credentials in arguments, and isolates cached elevation tickets to a single remote session

  @item-04-005
  Scenario: End-to-end two-machine pull convergence, idempotency, and private variable sync pass against real catalog
    Given workstation untracked local variables pointing at the live secret-store service and live identity-agent socket
    When the harness runs workstation enrollment, preview, convergence, forced repeat convergence, private variable synchronization twice, and compact peer enrollment and convergence
    Then the workstation converges all packages, files, private directories, spliced lines, tool bundle, and runtime contexts with zero elevation-secret queries
    And forced repeat convergence triggers zero redundant package, bundle, or runtime mutations
    And variable synchronization transfers once with private permissions and skips the second transfer on matching digest
    And the compact peer converges all shared packages with zero elevation invocations

  @item-04-006
  Scenario: Cross-host elevated push verifies offline preview, single-query stdin delivery, idempotency, and partial drift repair
    Given converged workstation and compact peer hosts where compact peer elevated services and power settings are initially drifted
    When the harness runs cross-host elevated push in preview mode, executes push twice, then introduces single-step drift and pushes again
    Then preview mode makes zero secret-store queries and zero remote mutations
    And the first push queries the elevation secret exactly once, delivers it strictly over standard input into one batched remote session, and converges all elevated steps
    And the second push detects full convergence with zero secret-store queries and zero elevation invocations
    And after single-step drift, retry skips already-converged steps and repairs only the drifted step

  @item-04-007
  Scenario: Fault injection verifies clean refusal on locked secret store and wrong elevation credential
    Given a converged two-machine world
    When the harness locks the secret-store service during workstation reconciliation and separately sets a mismatched elevation credential on the compact peer during elevated push
    Then locked secret-store reconciliation exits with failure without corrupting existing managed files
    And wrong-credential elevated push exits with failure without applying pending elevated changes

  @item-04-008
  Scenario: Zero secret leakage audit scans all audit logs, server logs, and virtual host filesystems
    Given a completed world run that used the sentinel elevation credential during elevated push
    When the harness executes its final leakage audit
    Then the sentinel elevation credential is absent from the command audit log, secret-store server log, and every file inside both virtual host homes

  @item-04-009
  Scenario: Pluggable target override grades external clean-room candidate implementations without modifying harness
    Given an alternative compliant reconciler implementation supplied via the harness target environment variable that uses a different default working-copy directory
    When the harness runs with that target override
    Then the harness passes each virtual host's seeded catalog repository path and profile explicitly rather than assuming an implicit default directory layout
    And exercises the specified candidate across all integration and fault-injection stages against the real desired-state catalog without modifying the harness or candidate

  @item-04-010
  Scenario: Harness soundness rejects sabotaged reconcilers that leak secrets, break idempotency, or bypass safety guards
    Given mutated reconciler wrappers that individually leak the sentinel credential, query the elevation secret on pull, break repeat idempotency, omit transport option separators, or ignore fault injection
    When the harness executes against each sabotaged wrapper
    Then the harness exits with a non-zero failure status for every sabotaged wrapper and still cleans up all spawned daemons and temporary workspaces
