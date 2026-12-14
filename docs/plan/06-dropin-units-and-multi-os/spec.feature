Feature: Slice 06 — Drop-In Pull/Push Units, Multi-OS Enrollment & Cross-Host Verification
  As a fleet operator managing heterogeneous personal machines across operating system families
  I want ordered, privilege-separated drop-in pull and push units, multi-OS unprivileged enrollment,
  hardware-gated elevated device units, and portable cross-host verification invariants
  So that the reconciler stays minimal, safe under Q9, and verifiable across every fleet machine.

  Rule: Ordered drop-in pull and push units enforce a uniform tri-state contract and privilege boundary

    @item-06-001
    Scenario: Ordered drop-in pull units evaluate tri-state readiness checks, apply only drifted units, and prune on profile switch
      Given a catalog with ordered unprivileged drop-in pull units covering converged, drifted, and not-applicable outcomes
      When reconciliation runs in preview mode, then applies twice with force, and then switches to a profile excluding a previously applied unit
      Then preview mode reports drifted and not-applicable units without invoking apply or prune
      And the first apply converges only drifted units, skips converged and not-applicable units, and records applied units in unit inventory
      And the second forced apply sees all active units converged and performs zero redundant apply invocations
      And switching profiles invokes the excluded unit's prune action to remove only unit-owned state while leaving unmanaged state untouched

    @item-06-002
    Scenario: Pull pre-flight refuses unsafe unit names, repository-escaping symlinks, and elevation requests while push batches pending units
      Given an unprivileged pull pool tested with an unsafe unit filename, a symlink escaping the repository root, an unresolved declared variable, and an elevation request
      And a separate privileged push pool containing multiple pending units for a target host
      When automated pull reconciliation runs against each invalid pull unit
      Then every invalid or elevated pull unit is refused pre-flight with zero mutations and zero unit executions
      And when the operator invokes explicit push targeting the host, all drifted push units execute inside one batched elevation session and repeat push opens zero sessions

  Rule: Unprivileged enrollment adapts natively across operating system families

    @item-06-003
    Scenario: Multi-OS machine enrollment writes native user-scope scheduler definitions idempotently without elevation
      Given a fresh machine with a canonical fleet identifier enrolled first for one operating system family and separately for a second operating system family using paired service and timer definitions
      When unprivileged enrollment runs twice for each operating system family
      Then the first run writes all native user-scope scheduler definitions derived from the canonical fleet identifier and activates the periodic timer when a user scheduler session is available
      And the second run performs zero file mutations and zero redundant scheduler activations

  Rule: Elevated hardware-gated and desktop application push units converge resiliently and idempotently

    @item-06-004
    Scenario: Hardware-gated biometric push unit skips when hardware is absent and converges with suite fallback, sleep hooks, and auth policy when present
      Given an elevated biometric device push unit gated on a specific hardware device identifier and operating system family
      When the readiness check runs on an unsupported operating system family or on a host without the required hardware device
      Then the unit exits with not-applicable (skip) without mutating system state
      And when the required hardware device is present and upstream package-source metadata fails for a newer release codename, apply automatically falls back to the compatible suite, removes conflicting base packages, installs required packages, enables daemon and present sleep/resume hooks, inserts the authentication policy line before default authentication includes, and passes repeat readiness checks

    @item-06-005
    Scenario: Elevated desktop application push unit converges special permission bits, launcher metadata, icon, and link idempotently
      Given an elevated desktop application push unit requiring special setuid-class permission bits on its sandbox binary alongside an icon asset, executable link, and desktop launcher entry
      When apply runs on a fresh target, repeats check, and repairs permission-bit drift after special bits are stripped
      Then apply converges the installation directory, special permission bits, icon asset, executable link, and desktop launcher entry
      And repeat readiness checks report converged
      And stripping special permission bits causes check to report drifted and subsequent apply to restore exact special permission bits

  Rule: Cross-host verification invariants hold across heterogeneous host operating system families

    @item-06-006
    Scenario: Cross-host verification preserves canonical temp paths, special-bit permission fidelity, and portable service discovery
      Given verification checks running across host operating system families with symlinked system temporary directories, differing file-mode inspection tools, and differing remote file-transfer server locations
      When acceptance tests, unit mode checks, and the external integration world harness execute
      Then temporary workspace paths canonicalize through real-path resolution before comparison
      And file permission checks preserve special mode bits identically across host utilities
      And runtime and remote file-transfer executables resolve portably without hardcoded single-platform paths
