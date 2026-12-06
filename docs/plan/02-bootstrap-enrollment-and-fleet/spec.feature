Feature: Bootstrap enrollment and fleet expansion
  Planned slice extending Slice 01 with idempotent zero-state unprivileged
  enrollment, consistent canonical fleet naming across operational surfaces,
  multi-machine profile detection, and optional drift-interval convergence.

  Rule: Operational surfaces derive consistently from one canonical fleet identifier

    @item-02-001
    Scenario: Enrolling a machine aligns working copy, deploy credential, state store, and user scheduler label
      Given a fresh machine with unprivileged user scope and canonical fleet identifier "fleet-ops"
      When machine bootstrap enrollment runs
      Then the working copy path, deploy credential name, local state directory, and user background scheduler label all derive from "fleet-ops"
      And no administrative elevation is requested

    @item-02-002
    Scenario: Repeating machine bootstrap enrollment is strictly idempotent
      Given a machine already enrolled with canonical fleet identifier "fleet-ops"
      When machine bootstrap enrollment runs a second time
      Then existing working copy, deploy credential reference, and user scheduler registration remain intact with zero duplicates

  Rule: Drift interval and multi-machine profiles extend steady-state reconciliation

    @item-02-003
    Scenario: Drift interval triggers convergence even when revision has not changed
      Given a ready machine at revision "rev-101" with a configured drift interval of 24 hours
      And 25 hours have elapsed since the last reconciliation
      When reconciliation runs without force
      Then reconciliation re-converges declared resources to repair any local drift

    @item-02-004
    Scenario: Machine detects its active profile from declared fleet rules
      Given a catalog mapping host identity to machine profiles "workstation" and "compact"
      When a machine resolves its active profile during reconciliation
      Then it selects only the resources declared for its resolved profile
