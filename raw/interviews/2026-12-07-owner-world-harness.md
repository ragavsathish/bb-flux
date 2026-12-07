# Owner Directive: Spec & Cycle the Build-the-World External Integration Harness

- **Date:** 2026-12-07
- **Source:** Direct conversation with repository owner (verbatim intent captured)

## Verbatim Prompts

1. `"Can I build the world in harness for external integration"`
2. `"Yes"`
3. `"Cycle the harness world"`
4. `"I mean to spec the harness and cycle it use reladtic mock where possible"`

## Clarified Decisions

- The external integration simulation universe ("Build the World" harness) is itself a first-class deliverable that must be specified in User/Domain Discovery (stack-free behavioral contract + formal model + stamped acceptance scenarios) and clean-room cycled (regenerated from specs and independently graded).
- Wherever real local daemons or real external-protocol boundaries can run unprivileged inside the test environment (for example: real upstream version-control repository, real remote-shell daemon + identity-agent socket + client/file-transfer tools, real local authenticated HTTP secret-store service), the harness should use those realistic boundaries rather than thin stdout-only stubs.
- For operating-system-specific boundaries not natively present on the test host (for example: package manager, service manager, power settings, VM/container CLI, elevation credential cache), the harness uses stateful per-host boundary simulators that parse real input formats, enforce real credential/session semantics, and record full structured audit trails.
- Clean-room grading of the harness itself must verify both **positive acceptance** (passes a valid reconciler end-to-end with zero leaked processes or credentials) and **negative soundness** (rejects mutated/sabotaged reconcilers that leak secrets, break idempotency, omit transport safety separators, or ignore fault injection).
