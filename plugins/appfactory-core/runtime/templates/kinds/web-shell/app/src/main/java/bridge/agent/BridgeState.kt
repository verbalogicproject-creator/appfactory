package {{APPLICATION_ID}}.bridge.agent

/**
 * The bridge's states and the only legal moves between them (docs/BRIDGE-PROTOCOL.md §10).
 *
 * Pure and separate from the server so "what happens when the page reloads / the process dies /
 * a second agent connects" is answered in one place and unit-tested, rather than emerging from
 * whichever Android callback happened to fire.
 */
enum class BridgeState { OFF, PAIRING, CONNECTED, STOPPING }

sealed class BridgeEvent {
    object UserOn : BridgeEvent()
    object Bound : BridgeEvent()
    object NewCode : BridgeEvent()
    object Paired : BridgeEvent()
    object Revoked : BridgeEvent()
    object UserOff : BridgeEvent()
    object Stopped : BridgeEvent()
    /** The app process died; the secret was memory-only, so the session cannot survive it. */
    object ProcessDeath : BridgeEvent()
}

object BridgeTransitions {
    fun next(state: BridgeState, event: BridgeEvent): BridgeState = when (event) {
        BridgeEvent.UserOn -> if (state == BridgeState.OFF) BridgeState.PAIRING else state
        BridgeEvent.Bound -> state
        BridgeEvent.NewCode -> if (state == BridgeState.OFF) state else BridgeState.PAIRING
        BridgeEvent.Paired -> if (state == BridgeState.PAIRING) BridgeState.CONNECTED else state
        // Revoke keeps the listener: the user can pair again without touching the toggle.
        BridgeEvent.Revoked -> if (state == BridgeState.OFF) state else BridgeState.PAIRING
        BridgeEvent.UserOff -> if (state == BridgeState.OFF) state else BridgeState.STOPPING
        BridgeEvent.Stopped -> BridgeState.OFF
        BridgeEvent.ProcessDeath -> BridgeState.OFF
    }

    /** A page-dependent route needs a live page; without one the answer is 503, not a failure. */
    fun servesPageRoutes(state: BridgeState, pageReady: Boolean): Boolean =
        state == BridgeState.CONNECTED && pageReady
}
