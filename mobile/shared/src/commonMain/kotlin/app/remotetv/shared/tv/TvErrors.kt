package app.remotetv.shared.tv

/** Connection refused / timed out / dropped: delivery provably did not happen. */
class TvUnreachable(msg: String) : Exception(msg)

class TvHttpError(val status: Int, val body: String = "") : Exception("HTTP $status: ${body.take(200)}")

/** Pairing ended in `state` ("denied", "unauthorized", "cert_mismatch"). */
class PairingException(val state: String, val detail: String = "") : Exception("$state: $detail")

class NotConnected(msg: String) : Exception(msg)
