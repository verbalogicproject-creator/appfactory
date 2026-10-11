package {{APPLICATION_ID}}.bridge.agent

/**
 * One pairing window (docs/BRIDGE-PROTOCOL.md §2). The code is shown on the phone as
 * `<port>-<6 digits>`; the port is bound BEFORE it is shown, so no other app can hold it
 * and the client never has to scan (probe P1 found scanning invited impersonation).
 *
 * Synchronized so two simultaneous correct submissions cannot both win -- P1 raced them.
 */
class PairingWindow(
    val code: String,
    private val openedAtMs: Long,
    private val ttlMs: Long = 120_000,
    private val maxFailures: Int = 5,
) {
    enum class Outcome { PAIRED, WRONG, LOCKED, EXPIRED, USED }

    private var failures = 0
    private var used = false

    @Synchronized
    fun attempt(submitted: String, nowMs: Long): Outcome {
        if (used) return Outcome.USED
        if (failures >= maxFailures) return Outcome.LOCKED
        if (nowMs - openedAtMs > ttlMs) return Outcome.EXPIRED
        if (!BridgeCrypto.constantTimeEquals(submitted, code)) {
            failures++
            // Locking beats rate limiting here: 10^6 codes and 5 tries is 5e-6, and the
            // user can always open a new window from the screen in front of them.
            return if (failures >= maxFailures) Outcome.LOCKED else Outcome.WRONG
        }
        used = true
        return Outcome.PAIRED
    }

    @Synchronized
    fun describe(nowMs: Long): String = when {
        used -> "used"
        failures >= maxFailures -> "locked"
        nowMs - openedAtMs > ttlMs -> "expired"
        else -> "open (${(ttlMs - (nowMs - openedAtMs)) / 1000}s, $failures failures)"
    }
}
