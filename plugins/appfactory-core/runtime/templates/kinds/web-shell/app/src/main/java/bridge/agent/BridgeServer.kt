package {{APPLICATION_ID}}.bridge.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import java.util.ArrayDeque
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import {{APPLICATION_ID}}.BuildConfig

/**
 * The agent bridge itself (docs/BRIDGE-PROTOCOL.md). OFF until the user switches it on from
 * the launcher shortcut, and it exists in EVERY build, unlike the debug-only CommandServer.
 *
 * What makes shipping a loopback listener defensible is the floor underneath it, every rule
 * of which was attacked on a real phone before this was written (probe P1, 46/46):
 *   - the pairing code contains the PORT, which the app binds first, so the client never
 *     scans and a hostile app cannot answer in the app's place;
 *   - both loopbacks (127.0.0.1 and ::1) are held, because holding only IPv4 left [::1]
 *     free for a squatter;
 *   - after pairing the secret never crosses the wire: requests are signed, and so are
 *     responses, so an app on a stale port harvests nothing and can forge nothing;
 *   - browsers are refused outright (Origin / Sec-Fetch-Site), the Local Mess defence;
 *   - revoke cancels work that is queued but not yet started.
 *
 * Everything is decided in RequestPolicy, which is pure and unit-tested; this class is the
 * Ktor plumbing around it, and deliberately owns no policy of its own.
 */
class BridgeServer(private val appContext: Context, private val delegate: Delegate) {

    /** What the app supplies: its manifest, its state, and how to run a command. */
    interface Delegate {
        fun manifest(): JsonObject
        fun state(): JsonObject
        fun stateRevision(): Long
        fun pageReady(): Boolean
        /** Runs on the main thread with authorization already re-checked. */
        fun runCommand(name: String, args: JsonObject): Result
        data class Result(val ok: Boolean, val error: String? = null, val details: Map<String, String> = emptyMap())
    }

    enum class Tier { T0, T1 }

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val gate = CommandGate()
    private val log = ArrayDeque<String>()
    private val bodyKey = AttributeKey<ByteArray>("bridge-body")

    @Volatile private var engine: EmbeddedServer<*, *>? = null
    @Volatile private var window: PairingWindow? = null
    @Volatile private var session: RequestPolicy.Session? = null
    @Volatile private var nonces = NonceCache()
    @Volatile private var idempotency = mutableMapOf<String, Pair<String, String>>()

    @Volatile var state: BridgeState = BridgeState.OFF
        private set
    @Volatile var port: Int = -1
        private set
    val bootId: String = BridgeCrypto.newId()

    /** Bumped on every state or log change so the bridge screen can recompose. */
    val version = MutableStateFlow(0)

    private fun now() = System.currentTimeMillis()

    fun pairingDisplay(): String = window?.let { "$port-${it.code} [${it.describe(now())}]" } ?: "-"

    fun sessionId(): String = session?.id ?: "-"

    fun logTail(n: Int): List<String> = synchronized(log) { log.toList().takeLast(n) }

    /**
     * One bounded record per decision (§13). Arguments never appear here: a preset name or a
     * note could carry anything, and this is on screen.
     */
    private fun record(line: String) {
        synchronized(log) {
            log.addLast("${now() / 1000 % 100000}s $line")
            while (log.size > 200) log.removeFirst()
        }
        version.value++
    }

    fun on() {
        if (engine != null) return
        state = BridgeTransitions.next(state, BridgeEvent.UserOn)
        scope.launch {
            for (candidate in PORT_RANGE) {
                if (bind(candidate, listOf("127.0.0.1", "::1"))) return@launch
            }
            // Some devices have no IPv6 loopback at all; say so rather than silently
            // leaving [::1] free for someone else.
            for (candidate in PORT_RANGE) {
                if (bind(candidate, listOf("127.0.0.1"))) {
                    record("WARNING ::1 unavailable; IPv4 loopback only")
                    return@launch
                }
            }
            record("no free port in $PORT_RANGE")
            state = BridgeState.OFF
        }
    }

    private fun bind(candidate: Int, hosts: List<String>): Boolean {
        // Ask the OS first. Ktor binds its connectors on its OWN threads, so a busy port
        // arrives as a BindException on a worker -- outside every try/catch around start(),
        // and fatal. Observed on the phone: a second factory app already held 47300 and the
        // app died instead of moving to 47301. The pre-check makes the common case quiet,
        // and the handler below makes the racy case survivable.
        if (!portIsFree(candidate, hosts)) return false
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val guard = kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
            failure.set(error)
            record("bind failed on $candidate: ${error.javaClass.simpleName}")
        }
        val server = scope.embeddedServer(
            CIO,
            connectors = hosts.map { h -> EngineConnectorBuilder().apply { host = h; port = candidate } }
                .toTypedArray(),
            parentCoroutineContext = guard,
            module = { routing { route("{...}") { handle { dispatch(call) } } } },
        )
        val bound = runCatching {
            server.start(wait = false)
            runBlocking { server.engine.resolvedConnectors() }.size == hosts.size
        }.getOrDefault(false) && failure.get() == null
        if (!bound) {
            runCatching { server.stop(0, 200) }
            return false
        }
        engine = server
        port = candidate
        nonces = NonceCache()
        state = BridgeTransitions.next(state, BridgeEvent.Bound)
        record("listener bound ${hosts.joinToString(" + ")}:$candidate")
        newCode()
        return true
    }

    fun newCode() {
        if (engine == null) return
        window = PairingWindow(BridgeCrypto.newCode(), now())
        session = null
        state = BridgeTransitions.next(state, BridgeEvent.NewCode)
        record("pairing window opened")
    }

    fun revoke(reason: String) {
        gate.revokeAll()
        session = null
        window = null
        idempotency = mutableMapOf()
        state = BridgeTransitions.next(state, BridgeEvent.Revoked)
        record("revoked ($reason)")
    }

    fun off() {
        revoke("bridge off")
        state = BridgeTransitions.next(state, BridgeEvent.UserOff)
        val stopping = engine
        engine = null
        port = -1
        scope.launch {
            runCatching { stopping?.stop(100, 500) }
            state = BridgeTransitions.next(state, BridgeEvent.Stopped)
            record("listener closed")
        }
    }

    // ------------------------------------------------------------------ request handling

    private suspend fun dispatch(call: ApplicationCall) {
        val h = call.request.headers
        val req = RequestPolicy.Request(
            method = call.request.local.method.value,
            pathAndQuery = call.request.local.uri,
            host = h["Host"],
            origin = h["Origin"],
            secFetchSite = h["Sec-Fetch-Site"],
            contentLength = h["Content-Length"]?.toLongOrNull(),
            transferEncoding = h["Transfer-Encoding"],
            sessionHeader = h["X-Bridge-Session"],
            timestampHeader = h["X-Bridge-Timestamp"],
            nonceHeader = h["X-Bridge-Nonce"],
            signatureHeader = h["X-Bridge-Signature"],
        )
        RequestPolicy.transport(req, port)?.let { return deny(call, req, it) }
        val body = runCatching { call.receive<ByteArray>() }.getOrDefault(ByteArray(0))
        if (body.size > RequestPolicy.MAX_BODY) {
            return deny(call, req, RequestPolicy.Verdict.Deny(413, "body_too_large"))
        }
        call.attributes.put(bodyKey, body)
        val verdict = RequestPolicy.decide(
            req, port, BridgeCrypto.sha256Hex(body), session, now(), nonces::seenBefore,
        )
        when (verdict) {
            is RequestPolicy.Verdict.Deny -> deny(call, req, verdict)
            RequestPolicy.Verdict.Pairing -> pair(call, body)
            is RequestPolicy.Verdict.Signed -> signed(call, req, verdict.session, body)
        }
    }

    private suspend fun deny(call: ApplicationCall, req: RequestPolicy.Request, d: RequestPolicy.Verdict.Deny) {
        record("DENY ${d.status} ${d.reason} ${req.method} ${req.pathAndQuery}")
        call.respondBytes(
            """{"error":"${d.reason}"}""".toByteArray(),
            ContentType.Application.Json,
            HttpStatusCode.fromValue(d.status),
        )
    }

    private suspend fun pair(call: ApplicationCall, body: ByteArray) {
        val code = runCatching {
            json.parseToJsonElement(body.decodeToString()).jsonObject["code"]?.jsonPrimitive?.content
        }.getOrNull()
        val outcome = window?.let { w -> code?.let { w.attempt(it, now()) } }
        record("pair attempt -> ${outcome?.name?.lowercase() ?: "no_window"}")
        if (outcome != PairingWindow.Outcome.PAIRED) {
            val status = when (outcome) {
                PairingWindow.Outcome.LOCKED -> 423
                null -> 404
                else -> 403
            }
            val reason = outcome?.name?.lowercase() ?: "no_window"
            return call.respondBytes(
                """{"error":"$reason"}""".toByteArray(),
                ContentType.Application.Json,
                HttpStatusCode.fromValue(status),
            )
        }
        gate.revokeAll()
        val fresh = RequestPolicy.Session(BridgeCrypto.newId(), BridgeCrypto.newSecretHex())
        session = fresh
        window = null
        state = BridgeTransitions.next(state, BridgeEvent.Paired)
        record("paired session ${fresh.id}")
        val out = buildJsonObject {
            put("protocol", BridgeCrypto.PROTOCOL)
            put("session_id", fresh.id)
            put("secret", fresh.secretHex)
            put("port", port)
            put("boot_id", bootId)
            put("app", buildJsonObject {
                put("package", appContext.packageName)
                put("version", BuildConfig.VERSION_NAME)
            })
            put("limits", buildJsonObject { put("max_body", RequestPolicy.MAX_BODY) })
        }
        call.respondBytes(out.toString().toByteArray(), ContentType.Application.Json, HttpStatusCode.OK)
    }

    private suspend fun signed(
        call: ApplicationCall,
        req: RequestPolicy.Request,
        session: RequestPolicy.Session,
        body: ByteArray,
    ) {
        val path = req.pathAndQuery.substringBefore('?')
        val (status, payload) = when {
            req.method == "GET" && path == "/__bridge/hello" -> 200 to hello(session)
            req.method == "GET" && path == "/__bridge/manifest" -> 200 to delegate.manifest()
            req.method == "GET" && path == "/__bridge/state" -> stateResponse()
            req.method == "POST" && path == "/__bridge/act" -> act(body)
            req.method == "POST" && path == "/__bridge/revoke" -> {
                revoke("agent request")
                200 to buildJsonObject { put("revoked", true) }
            }
            else -> 404 to buildJsonObject { put("error", "unknown_command") }
        }
        record("OK $status ${req.method} $path")
        val bytes = payload.toString().toByteArray()
        call.response.header(
            "X-Bridge-Signature",
            BridgeCrypto.hmacHex(
                session.secretHex,
                BridgeCrypto.canonicalResponse(
                    req.nonceHeader!!, status, BridgeCrypto.sha256Hex(bytes), session.id,
                ),
            ),
        )
        call.respondBytes(bytes, ContentType.Application.Json, HttpStatusCode.fromValue(status))
    }

    private fun hello(session: RequestPolicy.Session) = buildJsonObject {
        put("protocol_version", 1)
        put("app", buildJsonObject {
            put("package", appContext.packageName)
            put("version", BuildConfig.VERSION_NAME)
        })
        put("boot_id", bootId)
        put("session_id", session.id)
        put("page_instance_id", if (delegate.pageReady()) "page" else "")
        put("manifest_hash", ManifestHash.of(delegate.manifest()))
        put("limits", buildJsonObject { put("max_body", RequestPolicy.MAX_BODY) })
        put("tiers_enabled", buildJsonArray { add(JsonPrimitive("T0")); add(JsonPrimitive("T1")) })
    }

    private fun stateResponse(): Pair<Int, JsonObject> {
        if (!BridgeTransitions.servesPageRoutes(state, delegate.pageReady())) {
            // Not a failure: the page is gone (backgrounded app, or "Don't keep activities").
            return 503 to buildJsonObject { put("error", "page_unavailable") }
        }
        return 200 to buildJsonObject {
            put("revision", delegate.stateRevision())
            put("page_instance_id", "page")
            put("fields", delegate.state())
        }
    }

    private suspend fun act(body: ByteArray): Pair<Int, JsonObject> {
        val request = runCatching { json.parseToJsonElement(body.decodeToString()).jsonObject }.getOrNull()
            ?: return 400 to buildJsonObject { put("error", "invalid_args") }
        val name = request["command"]?.jsonPrimitive?.content
            ?: return 400 to buildJsonObject { put("error", "invalid_args") }
        val args = request["args"] as? JsonObject ?: JsonObject(emptyMap())
        val key = request["idempotency_key"]?.jsonPrimitive?.content
        val sentHash = request["manifest_hash"]?.jsonPrimitive?.content
        val currentHash = ManifestHash.of(delegate.manifest())
        if (sentHash != null && sentHash != currentHash) {
            // Refused BEFORE acceptance: nothing ran, so this is never outcome_unknown.
            return 409 to buildJsonObject { put("error", "stale_manifest") }
        }
        val fingerprint = "$name:${args}"
        key?.let { k ->
            idempotency[k]?.let { (seen, receipt) ->
                return if (seen == fingerprint) {
                    200 to json.parseToJsonElement(receipt).jsonObject
                } else {
                    409 to buildJsonObject { put("error", "idempotency_conflict") }
                }
            }
        }
        val ticket = gate.ticket()
        val acceptedAt = now()
        val revisionBefore = delegate.stateRevision()
        val done = CompletableDeferred<Delegate.Result>()
        main.post {
            // Re-checked here, on the main thread, immediately before the effect: a timeout
            // stops the waiting, not the queued work (P1 proved the difference).
            if (!gate.stillValid(ticket)) {
                record("act $name dropped: revoked while queued")
                done.complete(Delegate.Result(false, "revoked_while_queued"))
                return@post
            }
            done.complete(runCatching { delegate.runCommand(name, args) }
                .getOrElse { Delegate.Result(false, "invalid_args") })
        }
        val result = withTimeoutOrNull(COMMAND_TIMEOUT_MS) { done.await() }
        val observedAt = now()
        val revisionAfter = delegate.stateRevision()
        val execution = when {
            result == null -> Receipts.Execution.OUTCOME_UNKNOWN
            result.ok -> Receipts.Execution.COMPLETED
            else -> Receipts.Execution.FAILED
        }
        val evidence = Receipts.Evidence(
            acceptedAtMs = acceptedAt,
            observedAtMs = if (result == null) null else observedAt,
            source = if (result == null) "none" else "state",
            stateRevisionBefore = revisionBefore,
            stateRevisionAfter = revisionAfter,
            details = result?.details ?: mapOf("reason" to "no answer within ${COMMAND_TIMEOUT_MS}ms"),
        )
        val verification = Receipts.verify(
            execution,
            evidence,
            if (result == null || !result.ok) null else revisionAfter > revisionBefore,
        )
        val receipt = buildJsonObject {
            put("protocol", BridgeCrypto.PROTOCOL)
            put("command", name)
            put("command_id", BridgeCrypto.newId())
            put("session_id", sessionId())
            put("manifest_hash", currentHash)
            put("boot_id", bootId)
            key?.let { put("idempotency_key", it) }
            put("execution", execution.wire)
            put("verification", verification.wire)
            result?.error?.let { put("error", buildJsonObject { put("code", it) }) }
            put("evidence", buildJsonObject {
                put("accepted_at_ms", evidence.acceptedAtMs)
                evidence.observedAtMs?.let { put("observed_at_ms", it) }
                put("source", evidence.source)
                put("state_revision_before", evidence.stateRevisionBefore ?: -1)
                put("state_revision_after", evidence.stateRevisionAfter ?: -1)
                put("details", buildJsonObject { evidence.details.forEach { (k, v) -> put(k, v) } })
            })
        }
        // Only a settled outcome is remembered: replaying "unknown" would hand back a
        // verdict the app never actually reached.
        if (key != null && execution != Receipts.Execution.OUTCOME_UNKNOWN) {
            idempotency[key] = fingerprint to receipt.toString()
        }
        return 200 to receipt
    }

    /** True when every host can hold this port right now. The socket is closed again at once. */
    private fun portIsFree(candidate: Int, hosts: List<String>): Boolean = hosts.all { h ->
        runCatching {
            java.net.ServerSocket(candidate, 1, java.net.InetAddress.getByName(h)).close()
        }.isSuccess
    }

    private companion object {
        val PORT_RANGE = 47300..47399
        const val COMMAND_TIMEOUT_MS = 3_000L
    }
}
