# Decisions: slice 02-bootstrap-enrollment-and-fleet

Grounded in [`plan.md`](plan.md) and
[`docs/wiki/problem-statements-and-tensions.md`](../../wiki/problem-statements-and-tensions.md).

## D2-1: Canonical fleet identifier aligns all operational surfaces (`Q1` resolved)

All per-machine surfaces—local working copy, deploy credential path, local state
directory, lock file, status record, generated package manifest, and user
background scheduler definition—derive from one single configured canonical
fleet identifier (defaulting to the repository's name when unset).

## D2-2: Periodic drift interval is optional and opt-in (`Q2` resolved)

When a positive drift interval (in seconds) is configured and
`now - last-reconcile >= drift-interval`, an unattended reconciliation pass
re-converges declared resources even when `rev == last-applied-rev`. When
omitted, the Slice 01 revision no-op cache applies unchanged.

## D2-3: Package convergence is additive, non-upgrading, and strictly unprivileged (`Q3` resolved)

Slice 02 adds declarative user-space package entries alongside managed files.
Profile-matched unprivileged package entries render into a deterministic sorted
package manifest and converge in **additive, non-upgrading** mode (skipping
installation entirely when already satisfied, and never uninstalling ad-hoc
operator-installed packages). Any package entry declaring administrative
elevation is refused in unattended reconciliation (`Q9`) and surfaced in a
dedicated manual operator checklist command.

## D2-4: Active profile resolves by deterministic four-step precedence (`Q4` resolved)

Active machine profile resolves in strict precedence order:
1. Explicit invocation override (CLI flag or environment variable),
2. Local per-machine profile file inside the machine's state directory,
3. Catalog host-to-profile mapping matched by local hostname,
4. Default fallback profile (`workstation`).

## D2-5: Machine enrollment is strictly unprivileged and idempotent (`Q8` resolved)

Initial OS-level elevated prerequisites remain a one-time manual step (`Q9`).
Automated enrollment operates entirely inside user scope: creating the state
directory, writing the user background scheduler definition atomically only
when missing or changed (zero writes on repeat), optionally recording the local
profile override, and handing off cleanly to reconciliation.

## D2-6: Cycle 02 clean-room regeneration tightened three security & cache invariants (`C2-1`–`C2-3`)

Cycle 02 achieved 26/26 black-box pass + 10/10 adversarial suites and surfaced
three final tightenings added before locking Slice 02: (1) strict safe package
identifier validation refusing quotes, newlines, and whitespace pre-flight
(`@item-02-009`), (2) persisting `last-applied-profile` in status so switching
active profiles at an unchanged revision always converges and prunes old profile
files (`@item-02-010`), and (3) strict fleet identifier validation plus
real-path parent symlink containment inside user home (`@item-02-011`).
