package {{APPLICATION_ID}}.bridge.agent

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The signing half of the agent bridge (docs/BRIDGE-PROTOCOL.md §3).
 *
 * Pure JVM on purpose: BridgeCryptoTest runs it against the SAME fixture files that the
 * factory's pytest suite and mcp/protocol read (.appfactory/protocol/fixtures). Three
 * implementations agree only when all three are pinned to one set of bytes; a
 * canonicalisation difference is otherwise invisible until a device answers 401 and
 * nobody can say why.
 *
 * After pairing the secret NEVER crosses the wire again -- a request proves knowledge of
 * it, and so does the response, which is what stops an app squatting a stale port from
 * harvesting a credential or forging a reply (probe P1).
 */
object BridgeCrypto {
    const val PROTOCOL = "AFB1"

    private val random = SecureRandom()

    fun newSecretHex(): String = hex(ByteArray(32).also { random.nextBytes(it) })

    fun newId(): String = hex(ByteArray(8).also { random.nextBytes(it) })

    /** Six digits, uniformly, leading zeros kept. */
    fun newCode(): String = random.nextInt(1_000_000).toString().padStart(6, '0')

    fun sha256Hex(body: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(body))

    fun hmacHex(secretHex: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(unhex(secretHex), "HmacSHA256"))
        return hex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    fun canonicalRequest(
        method: String,
        pathAndQuery: String,
        bodySha: String,
        timestamp: String,
        nonce: String,
        sessionId: String,
    ): String = listOf(PROTOCOL, method.uppercase(), pathAndQuery, bodySha, timestamp, nonce, sessionId)
        .joinToString("\n")

    fun canonicalResponse(requestNonce: String, status: Int, bodySha: String, sessionId: String): String =
        listOf("$PROTOCOL-RESP", requestNonce, status.toString(), bodySha, sessionId).joinToString("\n")

    /** Constant time over equal lengths; a length mismatch is simply false. */
    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.US_ASCII), b.toByteArray(Charsets.US_ASCII))

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun unhex(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex length" }
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
