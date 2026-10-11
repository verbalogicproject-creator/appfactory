package {{APPLICATION_ID}}.bridge.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The refusals, the pairing window, revocation and the state machine. Every case here is one
 * an attacker ran against the P1 spike on a real phone; these are the same checks made cheap
 * enough to run on every build.
 */
class BridgePolicyTest {
    private val port = 47301
    private val session = RequestPolicy.Session("abcd1234abcd1234", "11".repeat(32))
    private val now = 1_789_600_000_000L

    private fun request(
        method: String = "GET",
        path: String = "/__bridge/state",
        body: ByteArray = ByteArray(0),
        ts: Long = now,
        nonce: String = "a".repeat(24),
        secret: String = session.secretHex,
        host: String? = "127.0.0.1:$port",
        origin: String? = null,
        secFetch: String? = null,
    ): Pair<RequestPolicy.Request, String> {
        val sha = BridgeCrypto.sha256Hex(body)
        val sig = BridgeCrypto.hmacHex(
            secret,
            BridgeCrypto.canonicalRequest(method, path, sha, ts.toString(), nonce, session.id),
        )
        return RequestPolicy.Request(
            method, path, host, origin, secFetch, body.size.toLong(), null,
            session.id, ts.toString(), nonce, sig,
        ) to sha
    }

    private fun decide(pair: Pair<RequestPolicy.Request, String>, cache: NonceCache = NonceCache()) =
        RequestPolicy.decide(pair.first, port, pair.second, session, now, cache::seenBefore)

    @Test fun `a correctly signed request passes`() {
        assertTrue(decide(request()) is RequestPolicy.Verdict.Signed)
    }

    @Test fun `wrong secret, tampered body and replay are all refused`() {
        assertEquals(RequestPolicy.Verdict.Deny(401, "bad_signature"), decide(request(secret = "22".repeat(32))))
        val (req, _) = request(method = "POST", body = "{\"a\":1}".toByteArray())
        val tampered = BridgeCrypto.sha256Hex("{\"a\":2}".toByteArray())
        assertEquals(
            RequestPolicy.Verdict.Deny(401, "bad_signature"),
            RequestPolicy.decide(req, port, tampered, session, now, NonceCache()::seenBefore),
        )
        val cache = NonceCache()
        val once = request()
        assertTrue(decide(once, cache) is RequestPolicy.Verdict.Signed)
        assertEquals(RequestPolicy.Verdict.Deny(401, "replay"), decide(once, cache))
    }

    @Test fun `browser-shaped and rebinding requests are refused before authentication`() {
        assertEquals(RequestPolicy.Verdict.Deny(403, "origin_present"), decide(request(origin = "https://evil.example")))
        assertEquals(RequestPolicy.Verdict.Deny(403, "browser_fetch"), decide(request(secFetch = "cross-site")))
        for (host in listOf("localhost:$port", "evil.example:$port", "127.0.0.1", null)) {
            assertEquals("host $host", RequestPolicy.Verdict.Deny(421, "bad_host"), decide(request(host = host)))
        }
    }

    @Test fun `an unsigned request gets the same answer on every path`() {
        val answers = listOf("/__bridge/state", "/__bridge/hello", "/nope", "/").map { path ->
            RequestPolicy.decide(
                RequestPolicy.Request("GET", path, "127.0.0.1:$port", null, null, 0, null, null, null, null, null),
                port, BridgeCrypto.sha256Hex(ByteArray(0)), session, now, NonceCache()::seenBefore,
            )
        }
        assertEquals(listOf(RequestPolicy.Verdict.Deny(401, "unsigned")), answers.distinct())
    }

    @Test fun `oversized and chunked bodies are refused unread`() {
        val base = RequestPolicy.Request("POST", "/x", "127.0.0.1:$port", null, null, null, null, null, null, null, null)
        assertEquals(413, RequestPolicy.transport(base.copy(contentLength = 70_000L), port)?.status)
        assertEquals(411, RequestPolicy.transport(base.copy(transferEncoding = "chunked"), port)?.status)
    }

    @Test fun `a stale timestamp is refused`() {
        assertEquals(RequestPolicy.Verdict.Deny(401, "stale_timestamp"), decide(request(ts = now - 31_000)))
    }

    @Test fun `the pairing window locks after five wrong codes, even for the right one`() {
        val window = PairingWindow("123456", openedAtMs = 0)
        repeat(4) { assertEquals(PairingWindow.Outcome.WRONG, window.attempt("000000", 1)) }
        assertEquals(PairingWindow.Outcome.LOCKED, window.attempt("000000", 1))
        assertEquals(PairingWindow.Outcome.LOCKED, window.attempt("123456", 1))
    }

    @Test fun `a code is single use and expires`() {
        val window = PairingWindow("123456", openedAtMs = 0)
        assertEquals(PairingWindow.Outcome.PAIRED, window.attempt("123456", 1))
        assertEquals(PairingWindow.Outcome.USED, window.attempt("123456", 2))
        assertEquals(PairingWindow.Outcome.EXPIRED, PairingWindow("1", 0).attempt("1", 120_001))
    }

    @Test fun `two simultaneous correct submissions produce one session`() {
        val window = PairingWindow("123456", openedAtMs = 0)
        val outcomes = java.util.Collections.synchronizedList(mutableListOf<PairingWindow.Outcome>())
        val threads = (1..8).map { Thread { outcomes.add(window.attempt("123456", 1)) } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, outcomes.count { it == PairingWindow.Outcome.PAIRED })
    }

    @Test fun `revoke invalidates work queued before it`() {
        val gate = CommandGate()
        val queued = gate.ticket()
        gate.revokeAll()
        assertFalse(gate.stillValid(queued))
        assertTrue(gate.stillValid(gate.ticket()))
    }

    @Test fun `the state machine only moves where the protocol allows`() {
        var state = BridgeState.OFF
        state = BridgeTransitions.next(state, BridgeEvent.UserOn)
        assertEquals(BridgeState.PAIRING, state)
        state = BridgeTransitions.next(state, BridgeEvent.Paired)
        assertEquals(BridgeState.CONNECTED, state)
        // Revoke keeps the listener up so the user can pair again.
        assertEquals(BridgeState.PAIRING, BridgeTransitions.next(state, BridgeEvent.Revoked))
        // The secret is memory-only, so process death can only land in OFF.
        assertEquals(BridgeState.OFF, BridgeTransitions.next(state, BridgeEvent.ProcessDeath))
        assertEquals(BridgeState.OFF, BridgeTransitions.next(BridgeState.OFF, BridgeEvent.Paired))
        assertFalse(BridgeTransitions.servesPageRoutes(BridgeState.CONNECTED, pageReady = false))
        assertTrue(BridgeTransitions.servesPageRoutes(BridgeState.CONNECTED, pageReady = true))
    }

    @Test fun `stale evidence never verifies a command`() {
        val accepted = 1_000L
        val stale = Receipts.Evidence(accepted, observedAtMs = accepted - 1, source = "state", null, null)
        assertEquals(Receipts.Verification.UNAVAILABLE, Receipts.verify(Receipts.Execution.COMPLETED, stale, true))
        val fresh = stale.copy(observedAtMs = accepted + 5)
        assertEquals(Receipts.Verification.MATCHED, Receipts.verify(Receipts.Execution.COMPLETED, fresh, true))
        assertEquals(Receipts.Verification.MISMATCHED, Receipts.verify(Receipts.Execution.COMPLETED, fresh, false))
        assertEquals(
            Receipts.Verification.UNAVAILABLE,
            Receipts.verify(Receipts.Execution.OUTCOME_UNKNOWN, fresh, true),
        )
    }
}
