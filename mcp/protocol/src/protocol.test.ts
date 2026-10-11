/** The TypeScript side of the protocol, checked against the shared fixtures in protocol/. */
import { describe, expect, it } from "vitest";
import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import {
  ERROR_CODES, canonicalRequest, canonicalResponse, manifestHash, sha256Hex, sign, validate, verify,
} from "./protocol.ts";

const FIXTURES = join(import.meta.dirname, "../../../plugins/appfactory-core/runtime/protocol/fixtures");
const load = (p: string) => JSON.parse(readFileSync(p, "utf8"));
const signing = readdirSync(join(FIXTURES, "signing")).map((f) => [f, load(join(FIXTURES, "signing", f))] as const);
const messages = readdirSync(join(FIXTURES, "messages")).map((f) => [f, load(join(FIXTURES, "messages", f))] as const);

describe("signing vectors", () => {
  it.each(signing)("%s reproduces the canonical string and both signatures", (_name, v) => {
    const canonical = canonicalRequest(v.method, v.path, v.body, v.timestamp, v.nonce, v.session_id);
    expect(canonical).toBe(v.canonical_request);
    expect(sha256Hex(v.body)).toBe(v.body_sha256);
    expect(sign(v.secret, canonical)).toBe(v.request_signature);
    expect(verify(v.secret, canonical, v.request_signature)).toBe(true);
    const response = canonicalResponse(v.nonce, v.status, v.response_body, v.session_id);
    expect(response).toBe(v.canonical_response);
    expect(sign(v.secret, response)).toBe(v.response_signature);
  });

  it.each(signing)("%s: mutating any signed field breaks the signature", (_name, v) => {
    const mutations: Array<[string, () => string]> = [
      ["method", () => canonicalRequest("PUT", v.path, v.body, v.timestamp, v.nonce, v.session_id)],
      ["path", () => canonicalRequest(v.method, `${v.path}x`, v.body, v.timestamp, v.nonce, v.session_id)],
      ["body", () => canonicalRequest(v.method, v.path, `${v.body} `, v.timestamp, v.nonce, v.session_id)],
      ["timestamp", () => canonicalRequest(v.method, v.path, v.body, `${v.timestamp}1`, v.nonce, v.session_id)],
      ["nonce", () => canonicalRequest(v.method, v.path, v.body, v.timestamp, `${v.nonce}1`, v.session_id)],
      ["session", () => canonicalRequest(v.method, v.path, v.body, v.timestamp, v.nonce, `${v.session_id}1`)],
    ];
    for (const [, build] of mutations) expect(verify(v.secret, build(), v.request_signature)).toBe(false);
  });

  it.each(signing)("%s: a response signature is bound to its request nonce", (_name, v) => {
    const other = canonicalResponse("f".repeat(16), v.status, v.response_body, v.session_id);
    expect(verify(v.secret, other, v.response_signature)).toBe(false);
  });
});

describe("message fixtures", () => {
  it.each(messages)("%s matches its verdict", (_name, fixture) => {
    const errors = validate(fixture.kind, fixture.payload);
    if (fixture.valid) expect(errors).toEqual([]);
    else for (const expected of fixture.errors) expect(errors).toContain(expected);
  });

  const required: Record<string, string> = {
    manifest: "commands", pair_request: "code", pair_response: "secret", hello_response: "manifest_hash",
    act_request: "command", receipt: "execution", state_response: "revision", observe_response: "cursor",
    wait_request: "predicate", error_response: "error", activity_record: "route", relay_envelope: "seq",
  };
  it.each(messages.filter(([, f]) => f.valid))("%s: dropping a required key is caught", (_name, fixture) => {
    const { [required[fixture.kind]]: _drop, ...mutated } = fixture.payload;
    expect(validate(fixture.kind, mutated).length).toBeGreaterThan(0);
  });
});

describe("agreement with the Python side", () => {
  it("hashes a manifest the same way, independent of key order", () => {
    const manifest = load(join(FIXTURES, "messages/manifest-valid.json")).payload;
    const reordered = Object.fromEntries(Object.entries(manifest).reverse());
    expect(manifestHash(manifest)).toBe(manifest.content_hash);
    expect(manifestHash(reordered)).toBe(manifest.content_hash);
  });

  it("uses the same error codes as the spec", () => {
    const spec = readFileSync(join(import.meta.dirname, "../../../docs/BRIDGE-PROTOCOL.md"), "utf8");
    for (const code of ERROR_CODES) expect(spec).toContain(`\`${code}\``);
  });

  it("refuses a receipt that claims audibility", () => {
    const receipt = load(join(FIXTURES, "messages/receipt-completed-matched.json")).payload;
    receipt.evidence.details.heard = true;
    expect(validate("receipt", receipt)).toContain("audibility_claim");
  });

  it("cannot be tricked by a newline inside a canonical field", () => {
    const a = canonicalRequest("GET", "/x\n1789600000000", "", "1789600000000", "n".repeat(16), "s".repeat(16));
    const b = canonicalRequest("GET", "/x", "", "1789600000000", "n".repeat(16), "s".repeat(16));
    expect(a).not.toBe(b);
    expect(sign("aa".repeat(32), a)).not.toBe(sign("aa".repeat(32), b));
  });
});
