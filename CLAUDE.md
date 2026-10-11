# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

`AGENTS.md` is the other agent guide. It covers style, naming, commit conventions, facts about this
phone's environment (no adb, two repo roots, never print secrets, kill processes by exact PID), and
the current v1.1.0 bridge work. Read it too. This file doesn't repeat it.

## What this repo is

A Claude Code marketplace with one plugin, `plugins/appfactory-core/`. The plugin takes an app idea
to a signed, installed Android APK. The repo is **the factory, not an app**. It generates Android
projects and vendors its runtime into them.

## Commands

```bash
bash scripts/repo-check.sh                               # canonical gate (what CI runs); ~seconds
python3 -m pytest -q -m "not slow and not device"        # fast suite
python3 -m pytest -q                                     # + slow (JDK keytool, full scaffold+preflight)
python3 -m pytest -q tests/test_scaffold.py::test_name   # single test
ruff check .
bash plugins/appfactory-core/runtime/scripts/preflight/selftest.sh     # every check vs its fixtures
bash plugins/appfactory-core/runtime/scripts/preflight.sh <project> [--json]   # run corpus on a project
python3 plugins/appfactory-core/runtime/bin/scaffold.py <dir> --application-id com.example.app --app-name "X"
(cd mcp/protocol && npm ci && npx vitest run)            # TS bridge-protocol tests
```

After **any** change under `plugins/appfactory-core/runtime/`, regenerate the manifest, or
`repo-check.sh` fails:

```bash
cd plugins/appfactory-core/runtime && find . -type f ! -name manifest.sha256 ! -path '*/__pycache__/*' -print0 \
  | sort -z | xargs -0 sha256sum > manifest.sha256
```

`repo-check.sh` also greps `README.md` and `docs/*.md` for bare "`<N> checks`" claims and fails if N ≠
the number of `checks/NNN-*.sh` files. When you add a check, update those counts. A quoted or
backticked number is treated as a historical citation and is exempt.

## Architecture

**The runtime is vendored, not called.** `${CLAUDE_PLUGIN_ROOT}` is per-plugin, so generated projects
can't call back into the plugin. `scaffold.py:vendor_runtime()` copies files into each generated
project as follows:
- `runtime/scripts/` → `scripts/`, rendered (substitutes `{{APPLICATION_ID}}` etc.). The exception is
  `preflight/fixtures/`, which is copied verbatim so its deliberate bugs stay intact.
- `runtime/bin/` → `.appfactory/bin/` and `runtime/data/` → `.appfactory/data/`. `webdetect.py` resolves
  `../data/`.
- `runtime/protocol/fixtures/` → `.appfactory/protocol/fixtures/`, verbatim.
- `runtime/workflows/` → `.github/workflows/`, rendered.

`scaffold.py --refresh-runtime` re-vendors into an existing project. Runtime code must therefore work
from both locations. Don't hard-code repo-relative paths.

**Templates are layered.** `templates/app/` is the base Compose walking skeleton. `templates/kinds/<kind>/`
(currently `web-shell`) is an overlay with the same directory shape, copied second, and it overwrites the
base. `templates/gradle/` holds the Gradle wrapper and config. `runtime/versions/*.toml` holds dated
AGP/Kotlin/KSP/Compose lattices, taken from release notes. Templates and fixtures are excluded from Ruff.

**Preflight corpus** (`runtime/scripts/preflight/`):
- `checks/NNN-*.sh` scripts take a project root. Exit 1 means the bug was found. `lib.sh` is shared.
- The runner refuses any check that has no fixture directory.
- `selftest.sh` requires exit 1 on `fixtures/<id>/bug/` and every `bug-*/` evasion variant, and exit 0
  on `fixed/`.
- Checks are regex/grep-based and target single-module Compose apps.
- Suppressions live in a generated project's `.appfactory/preflight-ignore` as `<id> | <reason>`. The
  reason is mandatory.
- The fixture-first procedure is in `AGENTS.md` and `docs/CHECKS.md`.

**Hooks** (`hooks/hooks.json`):
- Each hook is a standalone `python3` script that reads the tool payload as JSON on stdin. Exit 0
  allows, exit 2 blocks with the reason on stderr.
- The PreToolUse guards are `guard_run_list` (unpinned `gh run` lookups), `guard_push_preflight`
  (blocks `git push` until preflight passes) and `guard_secret_material` (Write/Edit).
- Guards share `cmdparse.py` and `hook_stdin.py`, which they import as siblings.
- `mode_inject.py` carries android-dev mode. It reads `.claude/appfactory.local.md`, injects the full
  doctrine on SessionStart (including `compact`) and a short anchor on UserPromptSubmit. It must
  **always exit 0**, because exit 2 on UserPromptSubmit erases the user's prompt.

**Skills** (`skills/*/SKILL.md`):
- There are five: `bootstrap`, `plan`, `verify`, `release` and `android-dev`.
- Skills handle decisions. The mechanics are pure, testable Python in `runtime/bin/`:
  - `scaffold.py` generates projects.
  - `contract.py` handles `.appfactory/contract/lattice.toml`.
  - `ladder.py` holds stage ordering and run receipts for `local-build.sh`.
  - `pass_manager.py` is the Fernet vault at `~/.appfactory/vault.json`. Secrets are read from stdin
    only. It refuses to create the vault inside a git worktree.
  - `apk_cert.py`, `device_verdict.py`, `webdetect.py` and `verify_mapping.py` cover the rest.
- The shell scripts in `runtime/scripts/` orchestrate Gradle, the emulator and the device. They call
  into `bin/` and don't reimplement it.

**Agent bridge (v1.1.0, in progress).**
- `docs/BRIDGE-PROTOCOL.md` is the wire spec.
- There are three implementations: Python `runtime/bin/bridge_protocol.py`, TypeScript
  `mcp/protocol/src/protocol.ts` and the app's Kotlin code.
- All three must agree byte-for-byte on canonical signing. They are tested against the **same**
  `runtime/protocol/fixtures/` (`messages/`, `signing/`). If you change signing in one, update the
  fixtures and all three.
- `mcp/server/` is an early CLI client that will grow into the MCP server.

## Testing notes

- `tests/conftest.py:load_module()` imports `runtime/bin/*.py` and hook scripts by path, putting their
  directory on `sys.path` the way `python3 <script>` does. `run_hook()` pipes a JSON payload into a hook.
- Running tests writes `__pycache__` into `runtime/`. The manifest check and vendoring ignore it
  deliberately. Don't add `.pyc` files to the manifest.
- CI (`.github/workflows/ci.yml`) also scaffolds a demo project and runs the corpus on it. The
  generator's defaults must pass its own checks.

## Project doctrine (from README/docs)

- A rung or check that has never been seen failing doesn't count. Each one must be proven red against
  a reproduction before it's trusted.
- "Nearly right" patterns, such as a line-oriented grep on a multi-line block, are the known failure
  mode.
- `applicationId` and the signing certificate are immutable once installed. Treat changes to signing,
  keystore or vault paths as security-sensitive.
- Local aarch64 builds (`docs/LOCAL-BUILDS.md`) add to CI; they don't replace it.

<!-- imported-from: codex:project:instructions -->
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
