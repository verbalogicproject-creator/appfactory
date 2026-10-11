package {{APPLICATION_ID}}.bridge.agent

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app's side of the wire contract, checked against the SAME fixture files the factory's
 * pytest suite and mcp/protocol read (vendored to .appfactory/protocol/fixtures by
 * scaffold.py). If this Kotlin code builds the canonical string even slightly differently,
 * it fails here -- not on a phone, as an unexplained 401 with no way to tell which side is
 * wrong. That is the whole reason the fixtures are data and not code.
 *
 * The JSON is parsed with a deliberately small reader: these files are machine-written,
 * and adding a JSON library to the app's UNIT test classpath to read three fields would be
 * a dependency the shipped APK does not need.
 */
class BridgeProtocolFixtureTest {

    private val fixtures = File("../.appfactory/protocol/fixtures")

    private fun vectors(): List<Map<String, String>> {
        val dir = File(fixtures, "signing")
        assertTrue("missing fixtures at ${dir.absolutePath}; run scaffold.py --refresh-runtime", dir.isDirectory)
        return dir.listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }.map { readFlatJson(it.readText()) }
    }

    @Test
    fun `every signing vector reproduces its canonical string and signature`() {
        val seen = vectors()
        assertTrue("no signing vectors found", seen.isNotEmpty())
        for (v in seen) {
            val bodySha = BridgeCrypto.sha256Hex(v.getValue("body").toByteArray(Charsets.UTF_8))
            assertEquals(v["name"], v.getValue("body_sha256"), bodySha)
            val canonical = BridgeCrypto.canonicalRequest(
                v.getValue("method"), v.getValue("path"), bodySha,
                v.getValue("timestamp"), v.getValue("nonce"), v.getValue("session_id"),
            )
            assertEquals(v["name"], v.getValue("canonical_request"), canonical)
            assertEquals(
                v["name"],
                v.getValue("request_signature"),
                BridgeCrypto.hmacHex(v.getValue("secret"), canonical),
            )
            val responseSha = BridgeCrypto.sha256Hex(v.getValue("response_body").toByteArray(Charsets.UTF_8))
            val response = BridgeCrypto.canonicalResponse(
                v.getValue("nonce"), v.getValue("status").toInt(), responseSha, v.getValue("session_id"),
            )
            assertEquals(v["name"], v.getValue("canonical_response"), response)
            assertEquals(
                v["name"],
                v.getValue("response_signature"),
                BridgeCrypto.hmacHex(v.getValue("secret"), response),
            )
        }
    }

    @Test
    fun `mutating any signed field breaks the signature`() {
        for (v in vectors()) {
            val bodySha = BridgeCrypto.sha256Hex(v.getValue("body").toByteArray(Charsets.UTF_8))
            val good = v.getValue("request_signature")
            val mutations = listOf(
                BridgeCrypto.canonicalRequest("PUT", v.getValue("path"), bodySha, v.getValue("timestamp"), v.getValue("nonce"), v.getValue("session_id")),
                BridgeCrypto.canonicalRequest(v.getValue("method"), v.getValue("path") + "x", bodySha, v.getValue("timestamp"), v.getValue("nonce"), v.getValue("session_id")),
                BridgeCrypto.canonicalRequest(v.getValue("method"), v.getValue("path"), BridgeCrypto.sha256Hex("other".toByteArray()), v.getValue("timestamp"), v.getValue("nonce"), v.getValue("session_id")),
                BridgeCrypto.canonicalRequest(v.getValue("method"), v.getValue("path"), bodySha, v.getValue("timestamp") + "1", v.getValue("nonce"), v.getValue("session_id")),
                BridgeCrypto.canonicalRequest(v.getValue("method"), v.getValue("path"), bodySha, v.getValue("timestamp"), v.getValue("nonce") + "1", v.getValue("session_id")),
                BridgeCrypto.canonicalRequest(v.getValue("method"), v.getValue("path"), bodySha, v.getValue("timestamp"), v.getValue("nonce"), v.getValue("session_id") + "1"),
            )
            for (canonical in mutations) {
                assertFalse(
                    "a mutated field still verified: ${v["name"]}",
                    BridgeCrypto.constantTimeEquals(BridgeCrypto.hmacHex(v.getValue("secret"), canonical), good),
                )
            }
        }
    }

    @Test
    fun `a response signature is bound to its request nonce`() {
        for (v in vectors()) {
            val responseSha = BridgeCrypto.sha256Hex(v.getValue("response_body").toByteArray(Charsets.UTF_8))
            val other = BridgeCrypto.canonicalResponse("f".repeat(16), v.getValue("status").toInt(), responseSha, v.getValue("session_id"))
            assertFalse(
                BridgeCrypto.constantTimeEquals(
                    BridgeCrypto.hmacHex(v.getValue("secret"), other),
                    v.getValue("response_signature"),
                ),
            )
        }
    }

    @Test
    fun `the manifest hash matches the one Python wrote into the fixture`() {
        // The only cross-language check of canonical JSON. Kotlin keeps insertion order, Python
        // sorts keys: without this, two "valid" manifests would hash differently and every
        // stale_manifest check would fire on a manifest that never changed.
        val file = File(fixtures, "messages/manifest-valid.json")
        assertTrue("missing ${file.absolutePath}", file.isFile)
        val fixture = Json.parseToJsonElement(file.readText()).jsonObject
        val manifest = fixture.getValue("payload").jsonObject
        val expected = manifest.getValue("content_hash").jsonPrimitive.content
        assertEquals(expected, ManifestHash.of(manifest))
        // And a manifest that differs by one character must not hash the same.
        val changed = JsonObject(manifest.toMutableMap().apply { put("app", JsonPrimitive("other")) })
        assertTrue(ManifestHash.of(changed) != expected)
    }

    /** Reads the flat string/number fields of one fixture object. Nested values are ignored. */
    private fun readFlatJson(text: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val re = Regex("\"([a-z_0-9]+)\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|-?[0-9]+)")
        for (m in re.findAll(text)) {
            val raw = m.groupValues[2]
            out[m.groupValues[1]] = if (raw.startsWith("\"")) unescape(m.groupValues[3]) else raw
        }
        return out
    }

    private fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\') { sb.append(c); i++; continue }
            when (val esc = s[i + 1]) {
                'n' -> { sb.append('\n'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                'b' -> { sb.append('\b'); i += 2 }
                '/' -> { sb.append('/'); i += 2 }
                'u' -> { sb.append(s.substring(i + 2, i + 6).toInt(16).toChar()); i += 6 }
                else -> { sb.append(esc); i += 2 }
            }
        }
        return sb.toString()
    }
}
