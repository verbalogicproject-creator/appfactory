package {{APPLICATION_ID}}.bridge.agent

import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import {{APPLICATION_ID}}.bridge.NativeBridge

/**
 * The app half of the bridge: one process-wide instance, the manifest it serves, and the
 * commands it can run.
 *
 * A freshly scaffolded app ships ONE built-in command, `bridge.ping`, so the whole path --
 * pair, read state, run a command, verify its effect, revoke -- can be proved on a real
 * release build before the app declares anything of its own. Replace or extend
 * [commands] as the app grows; the manifest is generated from it, so its hash changes with it.
 */
object BridgeHost : BridgeServer.Delegate {

    @Volatile private var server: BridgeServer? = null
    @Volatile private var revision: Long = 0
    @Volatile var pings: Int = 0
        private set

    fun start(context: Context): BridgeServer =
        server ?: BridgeServer(context.applicationContext, this).also { server = it }

    fun current(): BridgeServer? = server

    override fun manifest(): JsonObject {
        val body = buildJsonObject {
            put("manifest_version", 1)
            put("app", buildJsonObject {
                put("package", "{{APPLICATION_ID}}")
                put("version", {{APP_CLASS}}BridgeVersion.NAME)
            })
            put("state_fields", buildJsonArray {
                add(buildJsonObject { put("name", "pings"); put("type", "number") })
                add(buildJsonObject { put("name", "page_ready"); put("type", "boolean") })
            })
            put("commands", buildJsonArray {
                add(buildJsonObject {
                    put("name", "bridge.ping")
                    put("tier", "T1")
                    put("summary", "Increment the bridge's own counter. Proves the command path end to end.")
                    put("tool_schema", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {})
                        put("additionalProperties", false)
                    })
                    put("consequence", buildJsonObject {
                        put("destructive", false)
                        put("external", false)
                        put("sensitive_read", false)
                        put("confirm", "none")
                    })
                    put("expected_effect", buildJsonObject {
                        put("kind", "counter_increase")
                        put("field", "pings")
                        put("op", "gte")
                        put("value", 1)
                        put("within_ms", 500)
                        put("source", "state")
                    })
                })
            })
        }
        return buildJsonObject {
            body.forEach { (k, v) -> put(k, v) }
            put("content_hash", ManifestHash.of(body))
        }
    }

    override fun state(): JsonObject = buildJsonObject {
        put("pings", pings)
        put("page_ready", pageReady())
    }

    override fun stateRevision(): Long = revision

    override fun pageReady(): Boolean = NativeBridge.readyWebView != null

    override fun runCommand(name: String, args: JsonObject): BridgeServer.Delegate.Result = when (name) {
        "bridge.ping" -> {
            pings++
            revision++
            BridgeServer.Delegate.Result(true, details = mapOf("pings" to pings.toString()))
        }
        else -> BridgeServer.Delegate.Result(false, "unknown_command")
    }

    /** Bump when app state changes outside a command, so `state` revisions stay meaningful. */
    fun touch() {
        revision++
    }
}

/** Kept separate so BridgeHost has no BuildConfig import to break a JVM unit test. */
object {{APP_CLASS}}BridgeVersion {
    val NAME: String get() = runCatching { {{APPLICATION_ID}}.BuildConfig.VERSION_NAME }.getOrDefault("0")
}
