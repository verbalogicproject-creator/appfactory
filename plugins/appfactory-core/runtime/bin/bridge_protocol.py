#!/usr/bin/env python3
"""
bridge_protocol -- the agent bridge wire contract, in Python.

    bridge_protocol.py vectors --out runtime/protocol/fixtures/signing   # regenerate signing vectors
    bridge_protocol.py check   --fixtures runtime/protocol/fixtures      # validate every fixture

Three implementations of this protocol have to agree: this one (device-probe and the repo
tests), the TypeScript one (appfactory-mcp), and the Kotlin one (inside the app). They agree
only if they are checked against the SAME fixtures -- a canonicalisation bug on one side is
otherwise invisible until someone runs a real phone test and gets 401 with no explanation.

So the split is deliberate:
  - the canonical string, signing and verification live here, next to the validator;
  - the fixtures in runtime/protocol/ are data, not code, and every language reads them.

See docs/BRIDGE-PROTOCOL.md. Section numbers in the comments below point at it.
"""
import argparse
import hashlib
import hmac
import json
import os
import re
import sys

PROTOCOL = "AFB1"
MAX_BODY = 64 * 1024
SKEW_MS = 30_000
NONCE_RE = re.compile(r"^[0-9a-f]{16,64}$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
HEX16_RE = re.compile(r"^[0-9a-f]{16}$")
CODE_RE = re.compile(r"^[0-9]{6}$")

EXECUTIONS = ("accepted", "completed", "failed", "outcome_unknown")
VERIFICATIONS = ("matched", "mismatched", "unavailable")
EFFECT_KINDS = ("state_field", "counter_increase", "observation", "operation_scheduled", "none")
EFFECT_OPS = ("eq", "ne", "gte", "lte", "changed", "matches")
TIERS = ("T0", "T1", "T2", "T3")
CONFIRMS = ("none", "on_phone")


# --------------------------------------------------------------------------- signing (§3)

def sha256_hex(body: bytes) -> str:
    return hashlib.sha256(body).hexdigest()


def canonical_request(method: str, path: str, body: bytes, timestamp: str, nonce: str, session_id: str) -> str:
    """The exact bytes both sides sign. LF separated, method uppercased, query included in `path`."""
    return "\n".join([PROTOCOL, method.upper(), path, sha256_hex(body), str(timestamp), nonce, session_id])


def canonical_response(request_nonce: str, status: int, body: bytes, session_id: str) -> str:
    return "\n".join([PROTOCOL + "-RESP", request_nonce, str(status), sha256_hex(body), session_id])


def sign(secret_hex: str, canonical: str) -> str:
    return hmac.new(bytes.fromhex(secret_hex), canonical.encode("utf-8"), hashlib.sha256).hexdigest()


def verify(secret_hex: str, canonical: str, signature: str) -> bool:
    return hmac.compare_digest(sign(secret_hex, canonical), (signature or "").lower())


def canonical_manifest_json(manifest: dict) -> str:
    """Key-sorted, separator-tight JSON; `content_hash` is excluded from its own hash."""
    body = {k: v for k, v in manifest.items() if k != "content_hash"}
    return json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def manifest_hash(manifest: dict) -> str:
    return sha256_hex(canonical_manifest_json(manifest).encode("utf-8"))


# ------------------------------------------------------------------------ validation (§5-§13)

def _req(payload, field, kind, errors, where):
    if field not in payload:
        errors.append(f"missing:{where}.{field}")
        return None
    value = payload[field]
    if kind and not isinstance(value, kind):
        errors.append(f"type:{where}.{field}")
        return None
    return value


def _enum(value, allowed, errors, where):
    if value is not None and value not in allowed:
        errors.append(f"enum:{where}")


def _validate_effect(effect, errors, where):
    if not isinstance(effect, dict):
        errors.append(f"type:{where}")
        return
    kind = _req(effect, "kind", str, errors, where)
    _enum(kind, EFFECT_KINDS, errors, f"{where}.kind")
    if kind in ("state_field", "counter_increase", "observation"):
        _req(effect, "field", str, errors, where)
        _enum(_req(effect, "op", str, errors, where), EFFECT_OPS, errors, f"{where}.op")
        if "value" not in effect and "from_args" not in effect and effect.get("op") != "changed":
            errors.append(f"missing:{where}.value|from_args")
    if "within_ms" in effect and not isinstance(effect["within_ms"], int):
        errors.append(f"type:{where}.within_ms")


def _validate_command(cmd, errors, i):
    where = f"commands[{i}]"
    if not isinstance(cmd, dict):
        errors.append(f"type:{where}")
        return
    _req(cmd, "name", str, errors, where)
    _enum(_req(cmd, "tier", str, errors, where), TIERS, errors, f"{where}.tier")
    _req(cmd, "summary", str, errors, where)
    schema = _req(cmd, "tool_schema", dict, errors, where)
    if isinstance(schema, dict):
        if schema.get("type") != "object":
            errors.append(f"schema_not_object:{where}")
        if schema.get("additionalProperties") is not False:
            # P3: an open object lets an agent invent fields the app then rejects.
            errors.append(f"schema_open:{where}")
        for banned in ("oneOf", "$ref", "$defs", "definitions"):
            if banned in json.dumps(schema):
                errors.append(f"schema_unsupported:{where}.{banned}")
    consequence = _req(cmd, "consequence", dict, errors, where)
    if isinstance(consequence, dict):
        for flag in ("destructive", "external", "sensitive_read"):
            if not isinstance(consequence.get(flag), bool):
                errors.append(f"missing:{where}.consequence.{flag}")
        _enum(consequence.get("confirm"), CONFIRMS, errors, f"{where}.consequence.confirm")
    if "expected_effect" in cmd:
        _validate_effect(cmd["expected_effect"], errors, f"{where}.expected_effect")


def validate(kind: str, payload) -> list:
    """Returns a list of error tags; empty means the message is well formed."""
    errors: list = []
    if not isinstance(payload, dict):
        return ["type:root"]
    w = kind

    if kind == "pair_request":
        _enum(_req(payload, "protocol", str, errors, w), (PROTOCOL,), errors, f"{w}.protocol")
        code = _req(payload, "code", str, errors, w)
        if code is not None and not CODE_RE.match(code):
            errors.append("format:code")
        if "secret" in payload:
            errors.append("secret_present:pair_request")

    elif kind == "pair_response":
        _enum(_req(payload, "protocol", str, errors, w), (PROTOCOL,), errors, f"{w}.protocol")
        sid = _req(payload, "session_id", str, errors, w)
        if sid is not None and not HEX16_RE.match(sid):
            errors.append("format:session_id")
        secret = _req(payload, "secret", str, errors, w)
        if secret is not None and not HEX64_RE.match(secret):
            errors.append("format:secret")
        _req(payload, "port", int, errors, w)
        _req(payload, "boot_id", str, errors, w)

    elif kind == "hello_response":
        _req(payload, "protocol_version", int, errors, w)
        _req(payload, "app", dict, errors, w)
        _req(payload, "boot_id", str, errors, w)
        _req(payload, "session_id", str, errors, w)
        _req(payload, "manifest_hash", str, errors, w)
        limits = _req(payload, "limits", dict, errors, w)
        if isinstance(limits, dict):
            body_cap = limits.get("max_body")
            if not isinstance(body_cap, int) or body_cap > MAX_BODY:
                errors.append("limits:max_body")
        tiers = payload.get("tiers_enabled")
        if not isinstance(tiers, list) or any(t not in TIERS for t in tiers):
            errors.append("enum:tiers_enabled")

    elif kind == "manifest":
        if _req(payload, "manifest_version", int, errors, w) not in (1, None):
            errors.append("version:manifest_version")
        _req(payload, "app", dict, errors, w)
        content_hash = _req(payload, "content_hash", str, errors, w)
        if content_hash is not None and content_hash != manifest_hash(payload):
            errors.append("hash:content_hash")
        commands = _req(payload, "commands", list, errors, w)
        if isinstance(commands, list):
            names = [c.get("name") for c in commands if isinstance(c, dict)]
            if len(names) != len(set(names)):
                errors.append("duplicate:command_name")
            for i, cmd in enumerate(commands):
                _validate_command(cmd, errors, i)

    elif kind == "act_request":
        _req(payload, "command", str, errors, w)
        _req(payload, "args", dict, errors, w)
        _req(payload, "manifest_hash", str, errors, w)
        key = payload.get("idempotency_key")
        if key is not None and (not isinstance(key, str) or not key):
            errors.append("type:idempotency_key")
        if "expected_state_revision" in payload and not isinstance(payload["expected_state_revision"], int):
            errors.append("type:expected_state_revision")

    elif kind == "receipt":
        _enum(_req(payload, "protocol", str, errors, w), (PROTOCOL,), errors, f"{w}.protocol")
        _req(payload, "command", str, errors, w)
        _req(payload, "command_id", str, errors, w)
        _req(payload, "manifest_hash", str, errors, w)
        execution = _req(payload, "execution", str, errors, w)
        _enum(execution, EXECUTIONS, errors, f"{w}.execution")
        verification = _req(payload, "verification", str, errors, w)
        _enum(verification, VERIFICATIONS, errors, f"{w}.verification")
        evidence = _req(payload, "evidence", dict, errors, w)
        if isinstance(evidence, dict):
            source = evidence.get("source")
            _enum(source, ("handler", "state", "telemetry", "none"), errors, f"{w}.evidence.source")
            observed = evidence.get("observed_at_ms")
            if verification in ("matched", "mismatched"):
                # Freshness is the whole point: a verdict needs an observation, and one
                # taken after the command was accepted.
                if not isinstance(observed, int):
                    errors.append("missing:evidence.observed_at_ms")
                if source in (None, "none"):
                    errors.append("evidence:source_required")
                accepted = evidence.get("accepted_at_ms")
                if isinstance(accepted, int) and isinstance(observed, int) and observed < accepted:
                    errors.append("stale_evidence")
            if execution == "outcome_unknown" and verification == "matched":
                errors.append("contradiction:unknown_matched")
        if "audible" in json.dumps(payload) or "heard" in json.dumps(payload):
            errors.append("audibility_claim")
        if execution == "failed" and "error" not in payload:
            errors.append("missing:error")

    elif kind == "state_response":
        _req(payload, "revision", int, errors, w)
        _req(payload, "fields", dict, errors, w)
        _req(payload, "page_instance_id", str, errors, w)

    elif kind == "observe_response":
        _req(payload, "cursor", int, errors, w)
        entries = _req(payload, "entries", list, errors, w)
        if isinstance(entries, list) and len(entries) > 500:
            errors.append("unbounded:entries")

    elif kind == "wait_request":
        _validate_effect(_req(payload, "predicate", dict, errors, w), errors, f"{w}.predicate")
        _req(payload, "timeout_ms", int, errors, w)

    elif kind == "error_response":
        code = _req(payload, "error", str, errors, w)
        if code is not None and code not in ERROR_CODES:
            errors.append("enum:error")

    elif kind == "activity_record":
        for field in ("ts", "route", "decision"):
            _req(payload, field, None, errors, w)
        # A 64-hex VALUE is a secret unless it is one of the hash fields that are meant to
        # be 64 hex. The first version of this check anchored the pattern and then searched,
        # so it matched nothing at all -- a filter that is a blind spot, caught only because
        # the TypeScript side disagreed about the same fixture.
        hash_fields = {"manifest_hash", "content_hash", "body_sha256"}
        for key, value in payload.items():
            if key == "secret" or (isinstance(value, str) and HEX64_RE.match(value) and key not in hash_fields):
                errors.append("secret_in_log")
                break
        if "args" in payload:
            errors.append("args_in_log")

    elif kind == "relay_envelope":
        if _req(payload, "v", int, errors, w) != 1:
            errors.append("version:v")
        for field in ("to", "from", "seq", "payload"):
            _req(payload, field, None, errors, w)

    else:
        errors.append(f"unknown_kind:{kind}")

    return errors


ERROR_CODES = {
    "bad_host", "origin_present", "browser_fetch", "unsigned", "unknown_session", "stale_timestamp",
    "bad_signature", "replay", "chunked_refused", "body_too_large", "wrong", "expired", "used", "locked",
    "no_window", "tier_disabled", "confirm_denied", "confirm_timeout", "stale_manifest",
    "idempotency_conflict", "revision_conflict", "already_connected", "unknown_command", "invalid_args",
    "page_unavailable", "reconnect_required", "repair_needed",
}


# ------------------------------------------------------------------------------- fixtures

VECTORS = [
    {
        "name": "get-empty-body",
        "secret": "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff",
        "session_id": "0123456789abcdef", "method": "GET", "path": "/__bridge/state",
        "body": "", "timestamp": "1789600000000", "nonce": "a1b2c3d4e5f60718", "status": 200,
        "response_body": '{"revision":1}',
    },
    {
        "name": "post-json-body",
        "secret": "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100",
        "session_id": "fedcba9876543210", "method": "POST", "path": "/__bridge/act",
        "body": '{"command":"setTempo","args":{"bpm":128}}', "timestamp": "1789600001234",
        "nonce": "0f1e2d3c4b5a69788796a5b4c3d2e1f0", "status": 200, "response_body": '{"execution":"completed"}',
    },
    {
        "name": "query-and-unicode",
        "secret": "0f0e0d0c0b0a09080706050403020100f0f0e0e0d0d0c0c0b0b0a0a090908080",
        "session_id": "abcdef0123456789", "method": "POST", "path": "/__bridge/act?trace=1",
        "body": '{"command":"savePreset","args":{"name":"cordes chaudes été シンセ"}}',
        "timestamp": "1789600002345", "nonce": "deadbeefdeadbeefdeadbeef", "status": 409,
        "response_body": '{"error":"idempotency_conflict"}',
    },
]


def build_vectors() -> list:
    out = []
    for v in VECTORS:
        body = v["body"].encode("utf-8")
        resp = v["response_body"].encode("utf-8")
        creq = canonical_request(v["method"], v["path"], body, v["timestamp"], v["nonce"], v["session_id"])
        cres = canonical_response(v["nonce"], v["status"], resp, v["session_id"])
        out.append({
            **v,
            "body_sha256": sha256_hex(body),
            "canonical_request": creq,
            "request_signature": sign(v["secret"], creq),
            "canonical_response": cres,
            "response_signature": sign(v["secret"], cres),
        })
    return out


def cmd_vectors(args) -> int:
    os.makedirs(args.out, exist_ok=True)
    for vector in build_vectors():
        path = os.path.join(args.out, vector["name"] + ".json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(vector, handle, indent=2, ensure_ascii=False)
            handle.write("\n")
        print(f"wrote {path}")
    return 0


def check_fixtures(root: str) -> tuple:
    """Returns (failures, checked). Shared by the CLI and the pytest suite."""
    failures, checked = [], 0
    signing_dir = os.path.join(root, "signing")
    for name in sorted(os.listdir(signing_dir)):
        with open(os.path.join(signing_dir, name), encoding="utf-8") as handle:
            v = json.load(handle)
        checked += 1
        body = v["body"].encode("utf-8")
        creq = canonical_request(v["method"], v["path"], body, v["timestamp"], v["nonce"], v["session_id"])
        if creq != v["canonical_request"]:
            failures.append(f"{name}: canonical_request differs")
        if sign(v["secret"], creq) != v["request_signature"]:
            failures.append(f"{name}: request_signature differs")
        cres = canonical_response(v["nonce"], v["status"], v["response_body"].encode("utf-8"), v["session_id"])
        if cres != v["canonical_response"] or sign(v["secret"], cres) != v["response_signature"]:
            failures.append(f"{name}: response signature differs")

    messages_dir = os.path.join(root, "messages")
    for name in sorted(os.listdir(messages_dir)):
        with open(os.path.join(messages_dir, name), encoding="utf-8") as handle:
            fixture = json.load(handle)
        checked += 1
        errors = validate(fixture["kind"], fixture["payload"])
        if fixture["valid"] and errors:
            failures.append(f"{name}: expected valid, got {errors}")
        if not fixture["valid"]:
            expected = set(fixture.get("errors", []))
            if not expected:
                failures.append(f"{name}: invalid fixture must list its errors")
            elif not expected.issubset(set(errors)):
                failures.append(f"{name}: expected {sorted(expected)}, got {errors}")
    return failures, checked


def cmd_check(args) -> int:
    failures, checked = check_fixtures(args.fixtures)
    for failure in failures:
        print(f"FAIL {failure}")
    print(f"{checked - len(failures)}/{checked} fixtures ok")
    return 1 if failures else 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    vectors = sub.add_parser("vectors")
    vectors.add_argument("--out", required=True)
    vectors.set_defaults(func=cmd_vectors)
    check = sub.add_parser("check")
    check.add_argument("--fixtures", required=True)
    check.set_defaults(func=cmd_check)
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
