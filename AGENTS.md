# Notes for coding agents

## Review notes

- Two interfaces do the same jobs: classic (upstream code in app/src/main) and simple (app/src/simple). When simple adds a path classic already has, compare what classic checks or asks first.
- Two processes: the UI and the VPN service (:bg). They share stored settings. A stored change must reach the running service, and writes from both sides can race.
- Android can recreate an activity or kill the process at any time. State kept only in memory is lost.
- Links, intents and files that come from outside the app are untrusted input.
- The core (ThroneCore.aar, Go, sing-box patches) is not in this repo. It is built from FolkiDevv/CrownDesktop at `CROWN_CORE_REF` in `fork.properties` (CROWN.md, "Ядро"). Core changes go there, then the ref is raised here.

## Agent skills

### Issue tracker

GitHub Issues on `FolkiDevv/Crown` (the fork; never upstream `throneproj/ThroneForAndroid`). See `docs/agents/issue-tracker.md`.

### Triage labels

Default five-role vocabulary (`needs-triage`, `needs-info`, `ready-for-agent`, `ready-for-human`, `wontfix`). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: one `GLOSSARY.md` + `docs/adr/` at the repo root. See `docs/agents/domain.md`.
