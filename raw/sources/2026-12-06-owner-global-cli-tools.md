# Owner Global CLI Tools Manifest (2026-12-06)

- **Captured:** 2026-12-06
- **Source:** Owner chat input (verbatim `package.json` + operator preference)
- **Context:** Global CLI tools manifest alongside the owner Mac baseline Brewfile (`raw/sources/2026-12-06-owner-brewfile.md`). Owner selected tracking this manifest as a managed `:file` in `state.edn` for now (no automatic `bun install` execution yet), and adding `tap "borkdude/brew"` for fresh-Mac `babashka` resolution while keeping all tools on both `:workstation` and `:compact`.

## Verbatim Manifest

```json
{
  "name": "global-cli-tools",
  "private": true,
  "dependencies": {
    "@mariozechner/pi-coding-agent": "*",
    "@mariozechner/pi-durable": "*"
  }
}
```
