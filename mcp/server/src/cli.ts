#!/usr/bin/env node
/**
 * Phase 1a slice client: pair, read, act, verify, revoke -- over the real protocol, against a
 * real release APK. Not the MCP server yet (Phase 3 grows this into the bridge-client library
 * plus an MCP front end); its job here is to prove the whole path end to end with a client
 * that is a SEPARATE implementation from the app's.
 *
 *   node src/cli.ts <port> pair <code>      pairs and stores the session at mode 0600
 *   node src/cli.ts <port> hello|state|manifest
 *   node src/cli.ts <port> act <command> [json-args]
 *   node src/cli.ts <port> revoke
 *   node src/cli.ts <port> slice <code>     the full slice, with a pass/fail line per step
 *
 * The client NEVER sends the secret after pairing and refuses any reply whose signature does
 * not verify: an unsigned answer means "not the app", not "the command failed".
 */
import { chmodSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { randomBytes } from "node:crypto";
import { canonicalRequest, canonicalResponse, sha256Hex, sign, validate, verify } from "../../protocol/src/protocol.ts";

const HOST = "127.0.0.1"; // the literal, never "localhost": [::1] is a different address
const STORE = join(homedir(), ".appfactory-mcp");
const sessionFile = (port: number) => join(STORE, `session-${port}.json`);

type Session = { session_id: string; secret: string };

function saveSession(port: number, session: Session) {
  mkdirSync(STORE, { recursive: true, mode: 0o700 });
  writeFileSync(sessionFile(port), JSON.stringify(session), { mode: 0o600 });
  chmodSync(sessionFile(port), 0o600);
}

const loadSession = (port: number): Session => {
  if (!existsSync(sessionFile(port))) throw new Error("repair_needed: no session; pair first");
  return JSON.parse(readFileSync(sessionFile(port), "utf8"));
};

async function pair(port: number, code: string) {
  const body = JSON.stringify({ protocol: "AFB1", code, client: { name: "slice-cli", version: "0.1.0" } });
  const errors = validate("pair_request", JSON.parse(body));
  if (errors.length) throw new Error(`refusing to send a malformed pair request: ${errors}`);
  const res = await fetch(`http://${HOST}:${port}/__bridge/pair`, {
    method: "POST", body, headers: { "content-type": "application/json" },
  });
  const text = await res.text();
  if (!res.ok) throw new Error(`pair failed ${res.status} ${text}`);
  const payload = JSON.parse(text);
  const bad = validate("pair_response", payload);
  if (bad.length) throw new Error(`malformed pair response: ${bad}`);
  saveSession(port, { session_id: payload.session_id, secret: payload.secret });
  return payload;
}

/** One signed call. Returns the parsed body plus whether the app's own signature verified. */
async function call(port: number, method: string, path: string, body?: unknown) {
  const session = loadSession(port);
  const raw = body === undefined ? "" : JSON.stringify(body);
  const timestamp = String(Date.now());
  const nonce = randomBytes(12).toString("hex");
  const signature = sign(session.secret, canonicalRequest(method, path, raw, timestamp, nonce, session.session_id));
  const res = await fetch(`http://${HOST}:${port}${path}`, {
    method,
    body: raw === "" ? undefined : raw,
    headers: {
      host: `${HOST}:${port}`,
      "X-Bridge-Session": session.session_id,
      "X-Bridge-Timestamp": timestamp,
      "X-Bridge-Nonce": nonce,
      "X-Bridge-Signature": signature,
      ...(raw === "" ? {} : { "content-type": "application/json" }),
    },
  });
  const text = await res.text();
  const signed = verify(
    session.secret,
    canonicalResponse(nonce, res.status, text, session.session_id),
    res.headers.get("x-bridge-signature") ?? "",
  );
  return { status: res.status, signed, body: text ? JSON.parse(text) : null };
}

async function slice(port: number, code: string) {
  const results: Array<[string, boolean, string]> = [];
  const check = (name: string, ok: boolean, detail = "") => {
    results.push([name, ok, detail]);
    console.log(`${ok ? "PASS" : "FAIL"} ${name}${detail ? `  -- ${detail}` : ""}`);
  };

  const paired = await pair(port, code);
  check("pair with the code shown on the phone", !!paired.session_id, `session ${paired.session_id}`);

  const hello = await call(port, "GET", "/__bridge/hello");
  check("hello is answered and its signature verifies", hello.status === 200 && hello.signed,
        JSON.stringify(hello.body).slice(0, 110));
  check("hello is a well-formed message", validate("hello_response", hello.body).length === 0,
        String(validate("hello_response", hello.body)));

  const manifest = await call(port, "GET", "/__bridge/manifest");
  check("manifest is valid and its hash is self-consistent",
        manifest.signed && validate("manifest", manifest.body).length === 0,
        String(validate("manifest", manifest.body)));

  const before = await call(port, "GET", "/__bridge/state");
  check("state (T0) is readable", before.status === 200 && before.signed, JSON.stringify(before.body).slice(0, 110));

  const key = randomBytes(6).toString("hex");
  const act = await call(port, "POST", "/__bridge/act", {
    command: "bridge.ping", args: {}, idempotency_key: key, manifest_hash: manifest.body.content_hash,
  });
  const receipt = act.body;
  check("act returns a signed, well-formed receipt",
        act.signed && validate("receipt", receipt).length === 0, String(validate("receipt", receipt)));
  check("the receipt says completed and the effect was verified",
        receipt?.execution === "completed" && receipt?.verification === "matched",
        `${receipt?.execution}/${receipt?.verification}`);
  check("the evidence is fresh (observed at or after acceptance)",
        receipt?.evidence?.observed_at_ms >= receipt?.evidence?.accepted_at_ms,
        `accepted ${receipt?.evidence?.accepted_at_ms}, observed ${receipt?.evidence?.observed_at_ms}`);

  const after = await call(port, "GET", "/__bridge/state");
  check("the state actually changed", after.body.fields.pings === before.body.fields.pings + 1,
        `${before.body.fields.pings} -> ${after.body.fields.pings}`);

  const replay = await call(port, "POST", "/__bridge/act", {
    command: "bridge.ping", args: {}, idempotency_key: key, manifest_hash: manifest.body.content_hash,
  });
  const afterReplay = await call(port, "GET", "/__bridge/state");
  check("the same idempotency key replays the receipt without a second effect",
        replay.body.command_id === receipt.command_id && afterReplay.body.fields.pings === after.body.fields.pings,
        `pings ${afterReplay.body.fields.pings}`);

  const conflict = await call(port, "POST", "/__bridge/act", {
    command: "bridge.ping", args: { extra: 1 }, idempotency_key: key, manifest_hash: manifest.body.content_hash,
  });
  check("the same key with different arguments is a conflict",
        conflict.status === 409 && conflict.body.error === "idempotency_conflict", JSON.stringify(conflict.body));

  const stale = await call(port, "POST", "/__bridge/act", {
    command: "bridge.ping", args: {}, idempotency_key: randomBytes(6).toString("hex"), manifest_hash: "0".repeat(64),
  });
  check("a call carrying an old manifest hash is refused before it runs",
        stale.status === 409 && stale.body.error === "stale_manifest", JSON.stringify(stale.body));

  const revoked = await call(port, "POST", "/__bridge/revoke", {});
  check("revoke is accepted", revoked.status === 200 && revoked.signed, JSON.stringify(revoked.body));
  const afterRevoke = await call(port, "GET", "/__bridge/state");
  check("the next call with the revoked secret is refused",
        afterRevoke.status === 401 && afterRevoke.body.error === "unknown_session", JSON.stringify(afterRevoke.body));

  const passed = results.filter((r) => r[1]).length;
  console.log(`\n${passed}/${results.length} passed`);
  process.exitCode = passed === results.length ? 0 : 1;
}

const [portArg, command, ...rest] = process.argv.slice(2);
const port = Number(portArg);
switch (command) {
  case "pair": console.log(JSON.stringify(await pair(port, rest[0]), null, 1)); break;
  case "slice": await slice(port, rest[0]); break;
  case "hello": case "state": case "manifest":
    console.log(JSON.stringify(await call(port, "GET", `/__bridge/${command}`), null, 1)); break;
  case "act":
    console.log(JSON.stringify(await call(port, "POST", "/__bridge/act", {
      command: rest[0], args: rest[1] ? JSON.parse(rest[1]) : {}, idempotency_key: randomBytes(6).toString("hex"),
    }), null, 1));
    break;
  case "revoke": console.log(JSON.stringify(await call(port, "POST", "/__bridge/revoke", {}), null, 1)); break;
  default: console.error("usage: cli.ts <port> pair|slice|hello|state|manifest|act|revoke [args]"); process.exit(2);
}
