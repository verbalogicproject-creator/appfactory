package {{APPLICATION_ID}}.bridge.agent

import kotlin.math.abs

/**
 * Every request passes through this one decision (docs/BRIDGE-PROTOCOL.md §3). Pure, so the
 * unit tests can drive every refusal without a phone, and so the route table cannot grow a
 * path that skips it: the server asks this first and routes second.
 *
 * ORDER IS PART OF THE DESIGN. Transport checks run before authentication, so a browser page
 * or a DNS-rebinding attempt is refused without learning whether a session exists. Unsigned
 * requests get the SAME 401 on every path, known or unknown, so an unauthenticated scan
 * cannot map the routes (probe P1 checked five paths, including "/" and a nonexistent one).
 */
object RequestPolicy {
    const val MAX_BODY = 64 * 1024
    const val SKEW_MS = 30_000L

    data class Request(
        val method: String,
        val pathAndQuery: String,
        val host: String?,
        val origin: String?,
        val secFetchSite: String?,
        val contentLength: Long?,
        val transferEncoding: String?,
        val sessionHeader: String?,
        val timestampHeader: String?,
        val nonceHeader: String?,
        val signatureHeader: String?,
    )

    data class Session(val id: String, val secretHex: String)

    sealed class Verdict {
        /** Transport is fine and this is the unauthenticated pairing endpoint. */
        object Pairing : Verdict()
        data class Signed(val session: Session) : Verdict()
        data class Deny(val status: Int, val reason: String) : Verdict()
    }

    const val PAIR_PATH = "/__bridge/pair"

    /** Transport-only checks; they need no body, so an oversized one is refused unread. */
    fun transport(req: Request, port: Int): Verdict.Deny? {
        if (req.host != "127.0.0.1:$port") return Verdict.Deny(421, "bad_host")
        if (req.origin != null) return Verdict.Deny(403, "origin_present")
        // Chrome omitted Origin on a no-cors GET in P1; only this header caught it.
        if (req.secFetchSite != null) return Verdict.Deny(403, "browser_fetch")
        if (req.transferEncoding != null) return Verdict.Deny(411, "chunked_refused")
        if ((req.contentLength ?: 0) > MAX_BODY) return Verdict.Deny(413, "body_too_large")
        return null
    }

    fun decide(
        req: Request,
        port: Int,
        bodySha: String,
        session: Session?,
        nowMs: Long,
        seenNonce: (String, Long) -> Boolean,
    ): Verdict {
        transport(req, port)?.let { return it }
        if (req.pathAndQuery == PAIR_PATH && req.method.uppercase() == "POST") return Verdict.Pairing
        val sid = req.sessionHeader
        val ts = req.timestampHeader
        val nonce = req.nonceHeader
        val sig = req.signatureHeader
        if (sid == null || ts == null || nonce == null || sig == null) return Verdict.Deny(401, "unsigned")
        if (session == null || !BridgeCrypto.constantTimeEquals(sid, session.id)) {
            return Verdict.Deny(401, "unknown_session")
        }
        val tsMs = ts.toLongOrNull() ?: return Verdict.Deny(401, "stale_timestamp")
        if (abs(nowMs - tsMs) > SKEW_MS) return Verdict.Deny(401, "stale_timestamp")
        if (!nonce.matches(NONCE)) return Verdict.Deny(401, "unsigned")
        val expected = BridgeCrypto.hmacHex(
            session.secretHex,
            BridgeCrypto.canonicalRequest(req.method, req.pathAndQuery, bodySha, ts, nonce, sid),
        )
        if (!BridgeCrypto.constantTimeEquals(expected, sig.lowercase())) return Verdict.Deny(401, "bad_signature")
        // Recorded only AFTER the signature verifies, so junk cannot fill the cache.
        if (seenNonce(nonce, nowMs)) return Verdict.Deny(401, "replay")
        return Verdict.Signed(session)
    }

    private val NONCE = Regex("^[0-9a-f]{16,64}$")
}

/** Nonces seen inside the skew window. Bounded by time, not by a count. */
class NonceCache(private val windowMs: Long = RequestPolicy.SKEW_MS * 2) {
    private val seen = LinkedHashMap<String, Long>()

    @Synchronized
    fun seenBefore(nonce: String, nowMs: Long): Boolean {
        val it = seen.entries.iterator()
        while (it.hasNext()) if (nowMs - it.next().value > windowMs) it.remove() else break
        if (seen.containsKey(nonce)) return true
        seen[nonce] = nowMs
        return false
    }
}

/**
 * Revocation versus queued work (docs/BRIDGE-PROTOCOL.md §6). A command takes a ticket when
 * it is accepted and the main thread re-checks it immediately before the effect runs.
 *
 * This exists because a timeout is not a cancellation: CommandServer.dispatchOne posts to the
 * main thread and then stops WAITING, while the posted work still runs. P1 proved the gap by
 * blocking the main thread for 5s, queueing a command behind it, and revoking.
 */
class CommandGate {
    @Volatile private var generation = 0L

    fun ticket(): Long = generation

    fun stillValid(ticket: Long): Boolean = ticket == generation

    @Synchronized
    fun revokeAll() {
        generation++
    }
}
