# Owner Interview: Declarative User Background Jobs (30-Minute Notification)

- **Date:** 2026-12-07
- **Source:** Direct conversation with repository owner (verbatim quotes)

## Verbatim Conversation

- Owner: `"I do have some background jobs registered  as part of (launch ctl ??? ) how can I bring it"`
- Owner: `"Why hardcode yaml"`
- Owner: `"A simple notification"`
- Owner: `"Just 30 mins custom notification on side bar"`

## Distilled Decisions

1. User-scope background jobs (such as macOS `LaunchAgents` managed via `launchctl`) belong inside automated unprivileged pull reconciliation without requiring operators to hand-author or hardcode raw markup (XML/plist or YAML) strings in the desired-state catalog.
2. Jobs must be declared as structured data (label, program arguments, schedule such as a 30-minute interval `1800` seconds, optional working directory/environment/logs, and profile set) and rendered deterministically to the platform scheduler manifest at reconciliation time.
3. Updating a job's declaration or local variable overrides (such as custom notification title/message) reloads the job cleanly; unchanged definitions are a strict no-op on repeat reconciliation; removing a job from the catalog or switching profiles unloads it and deletes its manifest automatically without touching unmanaged user jobs.
4. Default workstation catalog includes an unprivileged 30-minute custom macOS Notification Center (sidebar banner) job whose title and message can be customized via machine-local variable overrides.
