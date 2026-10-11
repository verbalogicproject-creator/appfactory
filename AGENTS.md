# Repository Guidelines

## Project Structure & Module Organization

`plugins/appfactory-core/` contains the shipped plugin. Its `skills/`, `hooks/`, and `statusline/` directories define user-facing behavior; `runtime/bin/` holds Python utilities, `runtime/scripts/` holds Bash automation, and `runtime/templates/` contains generated Android/Gradle files. Repository-level regression tests live in `tests/`, with fixtures under `tests/data/`. The static Android check corpus is under `plugins/appfactory-core/runtime/scripts/preflight/`; every check has matching `fixtures/<id>/bug/` and `fixed/` trees. Keep operational guidance in `docs/` and repository maintenance utilities in `scripts/`.

## Build, Test, and Development Commands

- `bash scripts/repo-check.sh` runs the canonical repository check: corpus self-tests, manifest consistency, JSON/YAML and shell validation, Ruff, and the fast pytest suite.
- `python3 -m pytest -q -m "not slow and not device"` runs the default tests without external toolchains or hardware.
- `python3 -m pytest -q` runs all tests that are available locally; slow tests may require JDK tools or npm.
- `ruff check .` checks Python syntax and imports using the Python 3.12 configuration in `pyproject.toml`.
- `bash plugins/appfactory-core/runtime/scripts/preflight/selftest.sh` verifies each static check against its bug and fixed fixtures.

## Coding Style & Naming Conventions

Use four spaces and `snake_case` for Python functions, modules, and test names. Prefer small standard-library utilities with explicit error messages. Bash scripts should use a Bash shebang, strict error handling where appropriate, quoted expansions, and kebab-case filenames. Number preflight checks as `NNN-short-description.sh`. Ruff enforces `E9` and `F`; generated templates and preflight fixtures are intentionally excluded. When runtime files change, regenerate `plugins/appfactory-core/runtime/manifest.sha256` using the command reported by `repo-check.sh`.

## Testing Guidelines

Write pytest tests as `tests/test_<behavior>.py` and name cases `test_<expected_behavior>`. Mark subprocess/toolchain-heavy cases `slow` and hardware-dependent cases `device`. New preflight rules must be fixture-first: prove the existing corpus accepts the bug, add `bug/` and `fixed/` cases, then implement the rule and run the self-test. No numeric coverage threshold is configured; regression evidence should directly reproduce the failure being fixed.

## Commit & Pull Request Guidelines

Recent commits use concise, imperative subjects such as `Add device-probe...` or `Make generated-app CI green...`; follow that style and explain the affected subsystem. Keep commits focused. Pull requests should describe the observed problem, the chosen fix, and exact verification commands. Link relevant issues, call out changes to generated templates or security-sensitive secret/signing paths, and include terminal output or screenshots when behavior is user-visible.

## Environment facts (this phone)

- **Repos span two roots.** SAG-synth web source is `/root/projects2/SAG-synth`; its Android shell is
  `/root/projects/sag-synth-apk`. Search both before saying something doesn't exist.
- **No adb.** PRoot, Termux and installed apps share loopback. Launch apps with
  `/data/data/com.termux/files/usr/bin/am start --user 0 -n <pkg/activity>`.
  Install APKs with `termux-open app.apk`; the user taps Install.
- **Tell the user first.** Before anything that plays sound or opens an app or browser on the phone, say so.
- **Never print secrets.** Signing passwords, vault contents or bridge pairing secrets
  (`~/.appfactory/`, `keystore.properties`, `spike/.p1-session.json`) must never be printed or logged.
- **Killing processes.** Never use broad `pkill`/`pgrep -f` patterns; they have matched the agent's own shell.
  Kill by exact PID and re-check the port.

## Current work: v1.1.0 agent bridge

- Plan: `/root/.claude/plans/declarative-wibbling-dawn.md` (rev 3).
- Probe receipts: `/root/projects/bridge-spike-apk/spike/RESULTS.md`.
- Settled by on-device probes; don't reopen without new evidence: signed requests and responses,
  port shown in the pairing code, both loopbacks bound, no bridge foreground service.
