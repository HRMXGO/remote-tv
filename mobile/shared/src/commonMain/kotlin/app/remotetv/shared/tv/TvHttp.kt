package app.remotetv.shared.tv

import io.ktor.client.HttpClient

/**
 * HTTP + WebSocket client for the TV. The TV's certificate is self-signed, so TLS validation is
 * replaced by pinning (6.2): the platform client accepts the TV's certificate and reports the
 * SHA-256 (hex, of the DER leaf certificate) of every peer certificate it sees to [onPeerCert].
 * The client must have the WebSockets plugin installed and `expectSuccess = false`.
 */
expect fun createTvHttpClient(onPeerCert: (host: String, sha256Hex: String) -> Unit): HttpClient
