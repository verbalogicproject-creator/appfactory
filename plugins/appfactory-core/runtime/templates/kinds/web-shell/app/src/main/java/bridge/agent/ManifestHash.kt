package {{APPLICATION_ID}}.bridge.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `manifest_hash` (docs/BRIDGE-PROTOCOL.md §5): SHA-256 over the manifest serialized
 * canonically -- keys sorted at every depth, no whitespace, `content_hash` excluded from its
 * own hash.
 *
 * The three implementations must produce the same 64 characters for the same manifest, which
 * is why BridgeProtocolFixtureTest hashes the shared fixture and compares with the value
 * Python wrote into it. Kotlin's default JsonObject.toString() keeps insertion order, so
 * relying on it would have produced a hash that changes when a field moves.
 */
object ManifestHash {
    fun of(manifest: JsonObject): String =
        BridgeCrypto.sha256Hex(canonicalJson(manifest, dropContentHash = true).toByteArray(Charsets.UTF_8))

    fun canonicalJson(element: JsonElement, dropContentHash: Boolean = false): String = when (element) {
        is JsonObject -> element.entries
            .filterNot { dropContentHash && it.key == "content_hash" }
            .sortedBy { it.key }
            .joinToString(",", "{", "}") { (k, v) -> "${JsonPrimitive(k)}:${canonicalJson(v)}" }
        is JsonArray -> element.joinToString(",", "[", "]") { canonicalJson(it) }
        is JsonPrimitive -> element.toString()
    }
}
