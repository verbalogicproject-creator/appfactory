"""The bridge protocol's Python side, checked against the shared fixtures.

These fixtures are the SAME files the TypeScript suite (mcp/protocol) and, from Phase 1a, the
app's Kotlin suite read. A canonicalisation difference between the three is the failure this
file exists to catch, because on a device it surfaces only as an unexplained 401.
"""
import json
import pathlib
import sys

import pytest

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "plugins/appfactory-core/runtime/bin"))

import bridge_protocol as bp  # noqa: E402

FIXTURES = ROOT / "plugins/appfactory-core/runtime/protocol/fixtures"
MESSAGES = sorted((FIXTURES / "messages").glob("*.json"))
SIGNING = sorted((FIXTURES / "signing").glob("*.json"))


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def test_fixtures_exist():
    assert MESSAGES and SIGNING


def test_check_fixtures_all_pass():
    failures, checked = bp.check_fixtures(str(FIXTURES))
    assert failures == []
    assert checked == len(MESSAGES) + len(SIGNING)


@pytest.mark.parametrize("path", SIGNING, ids=lambda p: p.stem)
def test_signing_vector_reproduces(path):
    v = load(path)
    body = v["body"].encode("utf-8")
    canonical = bp.canonical_request(v["method"], v["path"], body, v["timestamp"], v["nonce"], v["session_id"])
    assert canonical == v["canonical_request"]
    assert bp.sha256_hex(body) == v["body_sha256"]
    assert bp.sign(v["secret"], canonical) == v["request_signature"]
    assert bp.verify(v["secret"], canonical, v["request_signature"])
    response = bp.canonical_response(v["nonce"], v["status"], v["response_body"].encode("utf-8"), v["session_id"])
    assert response == v["canonical_response"]
    assert bp.sign(v["secret"], response) == v["response_signature"]


@pytest.mark.parametrize("path", SIGNING, ids=lambda p: p.stem)
@pytest.mark.parametrize("field", ["method", "path", "body", "timestamp", "nonce", "session_id"])
def test_every_signed_field_is_load_bearing(path, field):
    """Mutating any canonical field must break the signature -- otherwise it was decoration."""
    v = load(path)
    mutated = dict(v)
    mutated[field] = v[field] + ("1" if field != "method" else "X") if isinstance(v[field], str) else v[field]
    if field == "method":
        mutated["method"] = "PUT"
    canonical = bp.canonical_request(
        mutated["method"], mutated["path"], mutated["body"].encode("utf-8"),
        mutated["timestamp"], mutated["nonce"], mutated["session_id"],
    )
    assert not bp.verify(v["secret"], canonical, v["request_signature"])


@pytest.mark.parametrize("path", SIGNING, ids=lambda p: p.stem)
def test_response_signature_is_bound_to_the_request_nonce(path):
    """An impersonator replaying yesterday's response must not verify against today's nonce."""
    v = load(path)
    other = bp.canonical_response("f" * 16, v["status"], v["response_body"].encode("utf-8"), v["session_id"])
    assert not bp.verify(v["secret"], other, v["response_signature"])


@pytest.mark.parametrize("path", MESSAGES, ids=lambda p: p.stem)
def test_message_fixture_matches_its_verdict(path):
    fixture = load(path)
    errors = bp.validate(fixture["kind"], fixture["payload"])
    if fixture["valid"]:
        assert errors == []
    else:
        assert set(fixture["errors"]).issubset(set(errors))


@pytest.mark.parametrize("path", [p for p in MESSAGES if load(p)["valid"]], ids=lambda p: p.stem)
def test_dropping_a_required_key_is_caught(path):
    """A mutated fixture must fail: a validator that accepts anything is a false green."""
    fixture = load(path)
    payload = fixture["payload"]
    required = {
        "manifest": "commands", "pair_request": "code", "pair_response": "secret",
        "hello_response": "manifest_hash", "act_request": "command", "receipt": "execution",
        "state_response": "revision", "observe_response": "cursor", "wait_request": "predicate",
        "error_response": "error", "activity_record": "route", "relay_envelope": "seq",
    }[fixture["kind"]]
    mutated = {k: v for k, v in payload.items() if k != required}
    assert bp.validate(fixture["kind"], mutated) != []


def test_manifest_hash_is_stable_and_excludes_itself():
    manifest = load(FIXTURES / "messages/manifest-valid.json")["payload"]
    first = bp.manifest_hash(manifest)
    reordered = dict(reversed(list(manifest.items())))
    assert bp.manifest_hash(reordered) == first == manifest["content_hash"]
    changed = json.loads(json.dumps(manifest))
    changed["commands"][0]["summary"] += "."
    assert bp.manifest_hash(changed) != first


def test_canonical_request_separator_cannot_be_smuggled():
    """A path containing a newline must not be able to forge another field's value."""
    a = bp.canonical_request("GET", "/x\n1789600000000", b"", "1789600000000", "n" * 16, "s" * 16)
    b = bp.canonical_request("GET", "/x", b"", "1789600000000", "n" * 16, "s" * 16)
    assert a != b
    secret = "aa" * 32
    assert bp.sign(secret, a) != bp.sign(secret, b)


def test_receipt_cannot_claim_audibility():
    receipt = load(FIXTURES / "messages/receipt-completed-matched.json")["payload"]
    claim = json.loads(json.dumps(receipt))
    claim["evidence"]["details"]["heard"] = True
    assert "audibility_claim" in bp.validate("receipt", claim)


def test_error_codes_documented_in_the_spec_match_the_implementation():
    spec = (ROOT / "docs/BRIDGE-PROTOCOL.md").read_text(encoding="utf-8")
    missing = [code for code in sorted(bp.ERROR_CODES) if f"`{code}`" not in spec]
    assert missing == []
