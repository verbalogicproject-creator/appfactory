# Agent bridge protocol v1

The wire contract between an appfactory app (the **app**) and an agent-side client (the **client**,
normally `appfactory-mcp`). Transport-independent: v1.1 runs it over loopback HTTP, and the v1.2 relay
is expected to carry the same messages inside an envelope.

Every statement here is either implemented, or marked **planned**. Probe receipts that settle a rule are
cited as P1–P5 (`bridge-spike-apk/spike/RESULTS.md`, `spike/P2-P3-RESULTS.md`).

## 0. Vocabulary

| Term | Meaning |
|---|---|
| bridge | the app's optional, user-enabled agent interface |
| session | one pairing. Holds the shared secret. Dies on revoke, bridge off, or app process death |
| `boot_id` | random id minted when the app process starts. A change means the app restarted |
| `page_instance_id` | random id minted when the web page loads. A change means the page reloaded and page-side state is gone |
| `manifest_hash` | SHA-256 over the canonical manifest JSON. Identifies the capability set |
| tier | access category T0–T3 (§4), not a safety level |
| receipt | the app's answer to a command (§7) |

## 1. Transport and framing (loopback profile)

- The app listens on **127.0.0.1 and ::1**, same port, from a fixed range (47300–47399). Holding both
  loopbacks is required: P1 showed another app can bind `[::1]:port` when only IPv4 is held.
- The client dials the **`127.0.0.1` literal**, never `localhost`.
- Requests and responses are JSON (`application/json`, UTF-8). Bodies are capped at **64 KiB**
  (`413 body_too_large`, checked from `Content-Length` before any body is read).
- `Transfer-Encoding: chunked` is refused (`411 chunked_refused`).
- The listener exists **only while the bridge is on**.

## 2. Pairing

The app shows **`<port>-<6 digits>`** on its own screen (e.g. `47311-482913`) and binds the port *before*
showing it, so no other process can hold that port. There is **no discovery and no port scanning**.

```
POST /__bridge/pair      {"protocol":"AFB1","code":"482913","client":{"name":"appfactory-mcp","version":"1.1.0"}}
200                      {"protocol":"AFB1","session_id":"…16 hex…","secret":"…64 hex…","port":47311,
                          "boot_id":"…","app":{"package":"…","version":"…"},"limits":{…}}
403 {"error":"wrong"|"expired"|"used"}      423 {"error":"locked"}      404 {"error":"no_window"}
```

Rules, all verified in P1:
- The window lasts **120 s**, is **single use**, and **locks after 5 wrong codes** — after locking, even
  the correct code is refused, and the user must open a new window.
- Two correct submissions racing produce **exactly one** session.
- The secret is 256-bit, from a CSPRNG, and lives **in memory only** on the app side. It is never written
  to disk, never logged, and never shown on screen. The client stores it at mode 0600.
- Because it is memory-only, an app restart always means re-pair (`boot_id` changes).

## 3. Request authentication

After pairing **the secret never crosses the wire again**. Every request carries:

| Header | Value |
|---|---|
| `X-Bridge-Session` | `session_id` |
| `X-Bridge-Timestamp` | ms since epoch, decimal |
| `X-Bridge-Nonce` | 16–64 hex chars, unique per request |
| `X-Bridge-Signature` | `HMAC-SHA256(secret, canonical_request)`, lowercase hex |

```
canonical_request = "AFB1" LF METHOD LF path-and-query LF sha256hex(body) LF timestamp LF nonce LF session_id
```

`METHOD` is uppercase; `path-and-query` is the exact request target including `?…`; `sha256hex` of an
empty body is the SHA-256 of zero bytes. The app recomputes it and compares in constant time.

**Responses are signed back**, so an impersonator on a stale port cannot forge one:

```
canonical_response = "AFB1-RESP" LF request_nonce LF status LF sha256hex(body) LF session_id
```
sent as `X-Bridge-Signature`. A client **must** verify it and **must** treat an unsigned or wrongly signed
reply as *not from the app* (`repair_needed`), never as a failure of the command.

The app refuses, in this order, before any routing:

| Condition | Status | `error` |
|---|---|---|
| `Host` ≠ `127.0.0.1:<port>` | 421 | `bad_host` |
| an `Origin` header is present | 403 | `origin_present` |
| a `Sec-Fetch-Site` header is present | 403 | `browser_fetch` |
| chunked body | 411 | `chunked_refused` |
| body over the cap | 413 | `body_too_large` |
| any header missing | 401 | `unsigned` |
| unknown session | 401 | `unknown_session` |
| timestamp more than ±30 s from now | 401 | `stale_timestamp` |
| signature mismatch | 401 | `bad_signature` |
| nonce already seen inside the skew window | 401 | `replay` |

Two rules make the refusals uninformative to an attacker: **unsigned requests get the same `401` on every
path**, known or not (no route map), and the nonce is recorded only *after* the signature verifies.

The `Origin`/`Sec-Fetch-Site` pair is not redundant: in P1 a Chrome `no-cors` GET arrived **without**
`Origin` and only `Sec-Fetch-Site` caught it.

## 4. Tiers

Tiers are **access categories, not safety levels**. Each is a switch on the app's bridge screen.

| Tier | Contents | Default |
|---|---|---|
| T0 | read: `hello`, `state`, `observe`, `errors`, `crash`, `dom_snapshot`, `manifest` | on with the bridge |
| T1 | app-declared commands (§5) | on with the bridge |
| T2 | fixed-code page UI tools: snapshot, click, type, toggle, scroll | **off** |
| T3 | developer JS (`eval`) | **off**, per-session on-phone Allow, compiled out when `BRIDGE_ALLOW_JS=false` |

- **A T2 click carries no user activation** (P4, on device: `window.open` was blocked). Anything gated on
  a real tap — popups, fullscreen, clipboard — must be a T1 command the app performs itself.
- T2 can press any control a person could, including one whose T1 twin needs confirmation. That is
  documented, not prevented; it is why T2 is off by default.
- **No accessibility service**, ever: its blast radius is every app on the phone.

## 5. Manifest v1

`GET /__bridge/manifest` → the app's capability document. Canonical JSON (keys sorted, no spaces) hashed
with SHA-256 gives `manifest_hash`.

```json
{
  "manifest_version": 1,
  "content_hash": "…",
  "app": {"package": "com.example.synth", "version": "1.2.0"},
  "state_fields": [{"name": "tempo", "type": "number"}],
  "commands": [{
    "name": "setTempo",
    "tier": "T1",
    "summary": "Set the transport tempo in BPM.",
    "tool_schema": {"type": "object", "properties": {"bpm": {"type": "number", "minimum": 20, "maximum": 300}},
                    "required": ["bpm"], "additionalProperties": false},
    "consequence": {"destructive": false, "external": false, "sensitive_read": false, "confirm": "none"},
    "preconditions": ["page_ready"],
    "expected_effect": {"kind": "state_field", "field": "tempo", "op": "eq", "from_args": "bpm", "within_ms": 500}
  }]
}
```

- `consequence.confirm` is `none` or `on_phone`. **`on_phone` is enforced by the app**, never by the
  client, and an agent can never approve on the user's behalf (D14).
- `tool_schema` is JSON Schema 2020-12, restricted to what P3 proved both agents accept: objects,
  `enum`, `const`, `anyOf`, numeric/string bounds, `pattern`, `additionalProperties: false`. Avoid
  `oneOf`, `$ref`/`$defs` and discriminated unions in the agent-facing projection.
- **Schemas cannot express everything the app validates.** P3: converting SAG's zod schemas silently
  dropped 11 refinements (valid parameter paths, exactly-one-of, "noteId required when active", loop
  ordering). The manifest must therefore (a) expand dynamic sets into `enum` where it can — SAG's 119
  parameter paths — and (b) state the remaining rules in `summary`. The app still validates everything:
  in P3 both agents sent a payload JSON Schema allowed and only the app rejected, then recovered from
  the error text.
- **The app mints ids.** Both agents invented a `noteId` when the schema asked for one; ids that must be
  stable belong to the app, and a command that needs one should accept its absence.

## 6. Commands and idempotency

```
POST /__bridge/act
{"command":"setTempo","args":{"bpm":128},"idempotency_key":"…","manifest_hash":"…",
 "expected_state_revision": 41}
```

- `idempotency_key` is required for anything that changes state. **Same key + same args → the original
  receipt, replayed, with no second effect. Same key + different args → `409 idempotency_conflict`.**
- `manifest_hash` is required. If it is not the app's current hash the call is refused
  `409 stale_manifest` **before acceptance**; nothing ran, so this is never `outcome_unknown`.
- `expected_state_revision` is optional optimistic concurrency: a mismatch is `409 revision_conflict`.
- Authorization, tier, consequence, confirmation and expiry are re-checked **on the main thread
  immediately before the effect runs**. Revoke or Stop cancels anything queued but not started (P1:
  a command queued behind a blocked main thread was dropped after revoke and never ran).
- Long operations return `execution: "accepted"` with an `operation_id`; the client polls
  `GET /__bridge/operation/{id}` or waits (§8). **`completed` for a scheduled operation means scheduled,
  never "heard" or "seen".**

## 7. Receipts

A receipt separates *what ran* from *what was observed*.

```json
{
  "protocol": "AFB1", "command": "setTempo", "command_id": "…", "session_id": "…",
  "idempotency_key": "…", "manifest_hash": "…", "boot_id": "…",
  "execution": "completed",
  "verification": "matched",
  "evidence": {
    "state_revision_before": 41, "state_revision_after": 42,
    "observed_at_ms": 1789665639744, "source": "state",
    "details": {"field": "tempo", "expected": 128, "actual": 128}
  }
}
```

| `execution` | Meaning |
|---|---|
| `accepted` | validated and queued; an `operation_id` says how to follow it |
| `completed` | the app's handler ran and returned |
| `failed` | it ran and failed, or was refused after acceptance; `error` says why |
| `outcome_unknown` | the app cannot say whether the effect happened (timeout, transport loss) |

| `verification` | Meaning |
|---|---|
| `matched` | a **fresh** observation, made after acceptance and correlated to this command, satisfies `expected_effect` |
| `mismatched` | such an observation contradicts it |
| `unavailable` | no such observation exists — including when the command declares no effect |

Freshness is a rule, not a hint: an observation made before the command was accepted, or not correlated
to it, **must not** verify it. (SAG history: a voice counter said "playing" while the user heard
silence.) **No receipt may claim audibility or visibility.** Sound is confirmed by a human ear.

`expected_effect` vocabulary:

| Field | Values |
|---|---|
| `kind` | `state_field`, `counter_increase`, `observation`, `operation_scheduled`, `none` |
| `op` | `eq`, `ne`, `gte`, `lte`, `changed`, `matches` |
| `field` | state field name, or observation field |
| `value` / `from_args` | a literal, or the argument to compare against |
| `within_ms` | how long the app waits for the observation |
| `source` | `handler`, `state`, `telemetry` |

## 8. Reading state and waiting

- `GET /__bridge/state?since=<revision>` → `{"revision":42,"page_instance_id":"…","fields":{…}}`, or only
  the changed fields when `since` is given.
- `GET /__bridge/observe?since=<cursor>&limit=<n>` → `{"cursor":…,"entries":[…]}`; bounded pages, never
  a whole log.
- `POST /__bridge/wait` `{"predicate":{…expected_effect…},"since":<cursor>,"timeout_ms":5000}` → the first
  matching observation, or `{"timeout":true}`.

Clients must page with cursors rather than rely on client-side truncation: Codex truncates tool output at
about 10k tokens (P3), which would cut a receipt in half.

## 9. Redaction

Applied by the app first (authoritative) and by the client second (defence in depth):
- `input[type=password]` values, and anything inside `[data-bridge-redact]`, appear as `"[redacted]"`.
- Bearer-token-shaped and hex-secret-shaped strings are redacted from logs, diagnostics and DOM snapshots.
- The pairing secret never appears in any message, log, or activity-log entry.

## 10. Bridge state machine

```
off ──user on──▶ pairing ──code accepted──▶ connected ──revoke / new code──▶ pairing
 ▲                  │                            │
 └────user off / process death───────────────────┘
```

- **Process death** ends the session: the secret is gone, so the next signed call fails and the client
  reports `repair_needed`.
- **Page reload** keeps the session and bumps `page_instance_id`; the page re-registers its manifest.
- **Page destroyed** (backgrounded app, and always with *Don't keep activities* on, as observed in P4)
  → page-dependent routes return `503 page_unavailable`, which is **not** a command failure.
- **Notification permission denied** does not stop the bridge; the screen still shows its state.
- **A second client** while connected is refused `409 already_connected` (v1.1 is single-agent).
- Reachability, from P5 on one phone: the bridge answers while the screen is on, or while charging. On
  battery with the screen off the app is paused within about a minute **even with a foreground service**,
  and answers again on unlock. A TCP connection that opens is **not** evidence the app is alive.

## 11. Manifest changes mid-session

When the app's manifest hash changes, the client must: stop sending new commands, fetch and verify the new
manifest, compile the new tool catalog, swap it atomically, emit its front end's "tools changed"
notification, then resume. Calls already in flight keep their receipts; calls carrying the old hash are
refused `stale_manifest`.

P3 on the installed clients: **Claude Code 2.1.274 re-listed tools** after `notifications/tools/list_changed`;
**Codex 0.153.3 (`exec`) did not**. So a client that does not refresh must still be safe: generated tools
that vanished return `reconnect_required`, the stable generic tools keep working, and the adapter's
instructions say to call `manifest` and use `act` after such an error.

## 12. Error codes

| Code | HTTP | Meaning |
|---|---|---|
| `bad_host`, `origin_present`, `browser_fetch` | 421 / 403 | transport refusal (§3) |
| `unsigned`, `unknown_session`, `stale_timestamp`, `bad_signature`, `replay` | 401 | authentication refusal |
| `chunked_refused`, `body_too_large` | 411 / 413 | framing refusal |
| `wrong`, `expired`, `used`, `locked`, `no_window` | 403 / 423 / 404 | pairing refusal |
| `tier_disabled`, `confirm_denied`, `confirm_timeout` | 403 | policy refusal (app-side) |
| `stale_manifest`, `idempotency_conflict`, `revision_conflict`, `already_connected` | 409 | state conflict |
| `unknown_command`, `invalid_args` | 400 | the app's own validation (authoritative) |
| `page_unavailable` | 503 | no live page to run this against |
| `reconnect_required`, `repair_needed` | 409 / 401 | client must refresh the catalog, or pair again |
| `outcome_unknown` | — | a receipt value, never an HTTP status |

## 13. Activity log

Every request the bridge accepts or refuses appends one bounded record, shown on the app's bridge screen:
`{ts, session_id, tier, route, command, decision, reason, manifest_hash}` — never arguments that could
contain secrets, and never the secret.

## 14. Relay envelope (planned, v1.2)

The v1.2 relay is expected to wrap these same messages:
`{"v":1,"to":"<app-instance>","from":"<agent-identity>","seq":<n>,"payload":<message>}` over an outbound,
end-to-end encrypted channel, with T3 refused off-device. **This is a sketch, not a contract**: remote
identity, reconnection, replay protection and session resumption are unsolved here and need their own
design and proof.

## 15. Conformance fixtures

`plugins/appfactory-core/runtime/protocol/fixtures/` is the single source (vendored into each generated app by `scaffold.py`, so a generated app tests against the same bytes) of truth, consumed by the Python, TypeScript and Kotlin test
suites:
- `signing/*.json` — canonical strings and signatures for request and response, including empty bodies and
  non-ASCII. An implementation that builds the canonical string differently fails here first.
- `messages/*.json` — one file per message, each `{"kind", "valid", "payload", "errors"?}`. Valid fixtures
  must validate; invalid ones must be rejected with the listed error codes.

A mutated fixture must fail in **all three** languages. That is the point of sharing them: a signing bug
that only one side has is otherwise invisible until a device test.
