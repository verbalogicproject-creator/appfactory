package {{APPLICATION_ID}}.bridge.agent

/**
 * Receipts (docs/BRIDGE-PROTOCOL.md §7): what RAN is reported separately from what was
 * OBSERVED, and an observation only counts when it is fresh.
 *
 * The rule is not pedantry. In SAG-synth the voice counter said "playing" while the user heard
 * silence for a whole session, because a stale reading was allowed to stand in for evidence.
 * So: an observation taken before the command was accepted, or not correlated to it, verifies
 * nothing -- and no receipt may ever claim something was audible or visible. A human ear
 * decides that.
 */
object Receipts {
    enum class Execution { ACCEPTED, COMPLETED, FAILED, OUTCOME_UNKNOWN;
        val wire: String get() = name.lowercase()
    }

    enum class Verification { MATCHED, MISMATCHED, UNAVAILABLE;
        val wire: String get() = name.lowercase()
    }

    data class Evidence(
        val acceptedAtMs: Long,
        val observedAtMs: Long?,
        val source: String,
        val stateRevisionBefore: Long?,
        val stateRevisionAfter: Long?,
        val details: Map<String, String> = emptyMap(),
    )

    /** Fresh means: observed at or after the moment the command was accepted. */
    fun isFresh(evidence: Evidence): Boolean =
        evidence.observedAtMs != null && evidence.observedAtMs >= evidence.acceptedAtMs

    /**
     * Decides the verification verdict. Stale or missing evidence is UNAVAILABLE, never
     * MATCHED -- a verdict is only as good as the observation behind it.
     */
    fun verify(execution: Execution, evidence: Evidence, effectHeld: Boolean?): Verification = when {
        execution == Execution.OUTCOME_UNKNOWN -> Verification.UNAVAILABLE
        effectHeld == null -> Verification.UNAVAILABLE
        !isFresh(evidence) || evidence.source == "none" -> Verification.UNAVAILABLE
        effectHeld -> Verification.MATCHED
        else -> Verification.MISMATCHED
    }
}
