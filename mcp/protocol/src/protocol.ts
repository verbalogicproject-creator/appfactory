/**
 * The agent bridge wire contract, in TypeScript.
 *
 * A deliberate second implementation of what runtime/bin/bridge_protocol.py does, checked
 * against the SAME files in protocol/fixtures. Two implementations that agree only with
 * themselves agree on nothing; on a device the disagreement shows up as an unexplained 401.
 *
 * See docs/BRIDGE-PROTOCOL.md.
 */
import { createHash, createHmac, timingSafeEqual } from "node:crypto";

export const PROTOCOL = "AFB1";
export const MAX_BODY = 64 * 1024;
export const SKEW_MS = 30_000;

const NONCE_RE = /^[0-9a-f]{16,64}$/;
const HEX64_RE = /^[0-9a-f]{64}$/;
const HEX16_RE = /^[0-9a-f]{16}$/;
const CODE_RE = /^[0-9]{6}$/;

export const EXECUTIONS = ["accepted", "completed", "failed", "outcome_unknown"] as const;
export const VERIFICATIONS = ["matched", "mismatched", "unavailable"] as const;
const EFFECT_KINDS = ["state_field", "counter_increase", "observation", "operation_scheduled", "none"];
const EFFECT_OPS = ["eq", "ne", "gte", "lte", "changed", "matches"];
const TIERS = ["T0", "T1", "T2", "T3"];
const CONFIRMS = ["none", "on_phone"];

export const ERROR_CODES = new Set([
  "bad_host", "origin_present", "browser_fetch", "unsigned", "unknown_session", "stale_timestamp",
  "bad_signature", "replay", "chunked_refused", "body_too_large", "wrong", "expired", "used", "locked",
  "no_window", "tier_disabled", "confirm_denied", "confirm_timeout", "stale_manifest",
  "idempotency_conflict", "revision_conflict", "already_connected", "unknown_command", "invalid_args",
  "page_unavailable", "reconnect_required", "repair_needed",
]);

// ------------------------------------------------------------------------------- signing (§3)

export const sha256Hex = (body: string | Uint8Array): string =>
  createHash("sha256").update(typeof body === "string" ? Buffer.from(body, "utf8") : body).digest("hex");

export function canonicalRequest(
  method: string, path: string, body: string | Uint8Array,
  timestamp: string | number, nonce: string, sessionId: string,
): string {
  return [PROTOCOL, method.toUpperCase(), path, sha256Hex(body), String(timestamp), nonce, sessionId].join("\n");
}

export function canonicalResponse(
  requestNonce: string, status: number, body: string | Uint8Array, sessionId: string,
): string {
  return [`${PROTOCOL}-RESP`, requestNonce, String(status), sha256Hex(body), sessionId].join("\n");
}

export const sign = (secretHex: string, canonical: string): string =>
  createHmac("sha256", Buffer.from(secretHex, "hex")).update(canonical, "utf8").digest("hex");

export function verify(secretHex: string, canonical: string, signature: string): boolean {
  const expected = Buffer.from(sign(secretHex, canonical), "utf8");
  const got = Buffer.from((signature ?? "").toLowerCase(), "utf8");
  return expected.length === got.length && timingSafeEqual(expected, got);
}

/** Key-sorted, separator-tight JSON; `content_hash` is excluded from its own hash. */
export function canonicalManifestJson(manifest: Record<string, unknown>): string {
  const sortValue = (value: unknown): unknown => {
    if (Array.isArray(value)) return value.map(sortValue);
    if (value && typeof value === "object") {
      return Object.fromEntries(Object.keys(value as object).sort().map((k) => [k, sortValue((value as any)[k])]));
    }
    return value;
  };
  const { content_hash: _drop, ...rest } = manifest;
  return JSON.stringify(sortValue(rest));
}

export const manifestHash = (manifest: Record<string, unknown>): string => sha256Hex(canonicalManifestJson(manifest));

// ----------------------------------------------------------------------- validation (§5-§13)

type Errors = string[];
const isObject = (v: unknown): v is Record<string, unknown> => !!v && typeof v === "object" && !Array.isArray(v);

function req(payload: Record<string, unknown>, field: string, kind: "string" | "number" | "object" | "array" | null,
             errors: Errors, where: string): unknown {
  if (!(field in payload)) { errors.push(`missing:${where}.${field}`); return undefined; }
  const value = payload[field];
  const ok = kind === null ? true
    : kind === "string" ? typeof value === "string"
    : kind === "number" ? typeof value === "number" && Number.isInteger(value)
    : kind === "array" ? Array.isArray(value)
    : isObject(value);
  if (!ok) { errors.push(`type:${where}.${field}`); return undefined; }
  return value;
}

const enumCheck = (value: unknown, allowed: readonly string[], errors: Errors, where: string) => {
  if (value !== undefined && !allowed.includes(value as string)) errors.push(`enum:${where}`);
};

function validateEffect(effect: unknown, errors: Errors, where: string) {
  if (!isObject(effect)) { errors.push(`type:${where}`); return; }
  const kind = req(effect, "kind", "string", errors, where);
  enumCheck(kind, EFFECT_KINDS, errors, `${where}.kind`);
  if (["state_field", "counter_increase", "observation"].includes(kind as string)) {
    req(effect, "field", "string", errors, where);
    enumCheck(req(effect, "op", "string", errors, where), EFFECT_OPS, errors, `${where}.op`);
    if (!("value" in effect) && !("from_args" in effect) && effect.op !== "changed") {
      errors.push(`missing:${where}.value|from_args`);
    }
  }
  if ("within_ms" in effect && !Number.isInteger(effect.within_ms)) errors.push(`type:${where}.within_ms`);
}

function validateCommand(cmd: unknown, errors: Errors, i: number) {
  const where = `commands[${i}]`;
  if (!isObject(cmd)) { errors.push(`type:${where}`); return; }
  req(cmd, "name", "string", errors, where);
  enumCheck(req(cmd, "tier", "string", errors, where), TIERS, errors, `${where}.tier`);
  req(cmd, "summary", "string", errors, where);
  const schema = req(cmd, "tool_schema", "object", errors, where);
  if (isObject(schema)) {
    if (schema.type !== "object") errors.push(`schema_not_object:${where}`);
    if (schema.additionalProperties !== false) errors.push(`schema_open:${where}`);
    const text = JSON.stringify(schema);
    for (const banned of ["oneOf", "$ref", "$defs", "definitions"]) {
      if (text.includes(banned)) errors.push(`schema_unsupported:${where}.${banned}`);
    }
  }
  const consequence = req(cmd, "consequence", "object", errors, where);
  if (isObject(consequence)) {
    for (const flag of ["destructive", "external", "sensitive_read"]) {
      if (typeof consequence[flag] !== "boolean") errors.push(`missing:${where}.consequence.${flag}`);
    }
    enumCheck(consequence.confirm, CONFIRMS, errors, `${where}.consequence.confirm`);
  }
  if ("expected_effect" in cmd) validateEffect(cmd.expected_effect, errors, `${where}.expected_effect`);
}

export function validate(kind: string, payload: unknown): Errors {
  const errors: Errors = [];
  if (!isObject(payload)) return ["type:root"];
  const w = kind;

  switch (kind) {
    case "pair_request": {
      enumCheck(req(payload, "protocol", "string", errors, w), [PROTOCOL], errors, `${w}.protocol`);
      const code = req(payload, "code", "string", errors, w);
      if (typeof code === "string" && !CODE_RE.test(code)) errors.push("format:code");
      if ("secret" in payload) errors.push("secret_present:pair_request");
      break;
    }
    case "pair_response": {
      enumCheck(req(payload, "protocol", "string", errors, w), [PROTOCOL], errors, `${w}.protocol`);
      const sid = req(payload, "session_id", "string", errors, w);
      if (typeof sid === "string" && !HEX16_RE.test(sid)) errors.push("format:session_id");
      const secret = req(payload, "secret", "string", errors, w);
      if (typeof secret === "string" && !HEX64_RE.test(secret)) errors.push("format:secret");
      req(payload, "port", "number", errors, w);
      req(payload, "boot_id", "string", errors, w);
      break;
    }
    case "hello_response": {
      req(payload, "protocol_version", "number", errors, w);
      req(payload, "app", "object", errors, w);
      req(payload, "boot_id", "string", errors, w);
      req(payload, "session_id", "string", errors, w);
      req(payload, "manifest_hash", "string", errors, w);
      const limits = req(payload, "limits", "object", errors, w);
      if (isObject(limits)) {
        const cap = limits.max_body;
        if (!Number.isInteger(cap) || (cap as number) > MAX_BODY) errors.push("limits:max_body");
      }
      const tiers = payload.tiers_enabled;
      if (!Array.isArray(tiers) || tiers.some((t) => !TIERS.includes(t))) errors.push("enum:tiers_enabled");
      break;
    }
    case "manifest": {
      if (req(payload, "manifest_version", "number", errors, w) !== 1 && "manifest_version" in payload) {
        errors.push("version:manifest_version");
      }
      req(payload, "app", "object", errors, w);
      const hash = req(payload, "content_hash", "string", errors, w);
      if (typeof hash === "string" && hash !== manifestHash(payload)) errors.push("hash:content_hash");
      const commands = req(payload, "commands", "array", errors, w);
      if (Array.isArray(commands)) {
        const names = commands.filter(isObject).map((c) => c.name);
        if (new Set(names).size !== names.length) errors.push("duplicate:command_name");
        commands.forEach((cmd, i) => validateCommand(cmd, errors, i));
      }
      break;
    }
    case "act_request": {
      req(payload, "command", "string", errors, w);
      req(payload, "args", "object", errors, w);
      req(payload, "manifest_hash", "string", errors, w);
      if ("idempotency_key" in payload && (typeof payload.idempotency_key !== "string" || !payload.idempotency_key)) {
        errors.push("type:idempotency_key");
      }
      if ("expected_state_revision" in payload && !Number.isInteger(payload.expected_state_revision)) {
        errors.push("type:expected_state_revision");
      }
      break;
    }
    case "receipt": {
      enumCheck(req(payload, "protocol", "string", errors, w), [PROTOCOL], errors, `${w}.protocol`);
      req(payload, "command", "string", errors, w);
      req(payload, "command_id", "string", errors, w);
      req(payload, "manifest_hash", "string", errors, w);
      const execution = req(payload, "execution", "string", errors, w);
      enumCheck(execution, EXECUTIONS, errors, `${w}.execution`);
      const verification = req(payload, "verification", "string", errors, w);
      enumCheck(verification, VERIFICATIONS, errors, `${w}.verification`);
      const evidence = req(payload, "evidence", "object", errors, w);
      if (isObject(evidence)) {
        enumCheck(evidence.source, ["handler", "state", "telemetry", "none"], errors, `${w}.evidence.source`);
        const observed = evidence.observed_at_ms;
        if (verification === "matched" || verification === "mismatched") {
          if (!Number.isInteger(observed)) errors.push("missing:evidence.observed_at_ms");
          if (evidence.source === undefined || evidence.source === "none") errors.push("evidence:source_required");
          const accepted = evidence.accepted_at_ms;
          if (Number.isInteger(accepted) && Number.isInteger(observed) && (observed as number) < (accepted as number)) {
            errors.push("stale_evidence");
          }
        }
        if (execution === "outcome_unknown" && verification === "matched") errors.push("contradiction:unknown_matched");
      }
      const blob = JSON.stringify(payload);
      if (blob.includes("audible") || blob.includes("heard")) errors.push("audibility_claim");
      if (execution === "failed" && !("error" in payload)) errors.push("missing:error");
      break;
    }
    case "state_response":
      req(payload, "revision", "number", errors, w);
      req(payload, "fields", "object", errors, w);
      req(payload, "page_instance_id", "string", errors, w);
      break;
    case "observe_response": {
      req(payload, "cursor", "number", errors, w);
      const entries = req(payload, "entries", "array", errors, w);
      if (Array.isArray(entries) && entries.length > 500) errors.push("unbounded:entries");
      break;
    }
    case "wait_request":
      validateEffect(req(payload, "predicate", "object", errors, w), errors, `${w}.predicate`);
      req(payload, "timeout_ms", "number", errors, w);
      break;
    case "error_response": {
      const code = req(payload, "error", "string", errors, w);
      if (typeof code === "string" && !ERROR_CODES.has(code)) errors.push("enum:error");
      break;
    }
    case "activity_record": {
      for (const field of ["ts", "route", "decision"]) req(payload, field, null, errors, w);
      // A 64-hex VALUE is a secret unless the key is one of the fields that are meant to
      // carry a hash. See the same comment in bridge_protocol.py: the two sides disagreed
      // here first, which is what the shared fixtures are for.
      const hashFields = new Set(["manifest_hash", "content_hash", "body_sha256"]);
      for (const [key, value] of Object.entries(payload)) {
        if (key === "secret" || (typeof value === "string" && HEX64_RE.test(value) && !hashFields.has(key))) {
          errors.push("secret_in_log");
          break;
        }
      }
      if ("args" in payload) errors.push("args_in_log");
      break;
    }
    case "relay_envelope": {
      if (req(payload, "v", "number", errors, w) !== 1) errors.push("version:v");
      for (const field of ["to", "from", "seq", "payload"]) req(payload, field, null, errors, w);
      break;
    }
    default:
      errors.push(`unknown_kind:${kind}`);
  }
  return errors;
}

export const isFreshEvidence = (acceptedAtMs: number, observedAtMs: number): boolean => observedAtMs >= acceptedAtMs;
export const nonceLooksValid = (nonce: string): boolean => NONCE_RE.test(nonce);
