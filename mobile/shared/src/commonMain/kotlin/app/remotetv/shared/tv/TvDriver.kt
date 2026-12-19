package app.remotetv.shared.tv

import kotlinx.serialization.json.JsonObject

/** Samsung connection states (Python `ConnState` values), reported by `SamsungTv.connectionState`. */
object ConnState {
    const val IDLE = "idle"
    const val CONNECTING = "connecting"
    const val NEEDS_PAIRING = "needs_pairing"
    const val AWAITING_ALLOW = "awaiting_allow"
    const val CONNECTED = "connected"
    const val DEGRADED = "degraded"
    const val DENIED = "denied"
    const val UNAUTHORIZED = "unauthorized"
    const val UNREACHABLE = "unreachable"
    const val CERT_MISMATCH = "cert_mismatch"
    const val CLOSED = "closed"
}

/** TV event listener: (event, data). Events: "conn_state" {"state","detail"}, "cert_changed",
 *  and every TV event (e.g. "ms.remote.imeStart", "ms.remote.imeEnd"). */
typealias TvListener = (String, JsonObject) -> Unit
