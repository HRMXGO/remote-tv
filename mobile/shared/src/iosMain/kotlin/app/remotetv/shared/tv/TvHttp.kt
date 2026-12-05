package app.remotetv.shared.tv

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.credentialForTrust
import platform.Foundation.serverTrust

/**
 * Darwin client that accepts the TV's self-signed certificate. Pin learning is not reported on
 * iOS yet (onPeerCert is never called), so the driver behaves as with no pin ("warn" policy).
 * The app's Info.plist needs NSAllowsLocalNetworking (REST/UPnP are plain http on the LAN) and
 * NSLocalNetworkUsageDescription.
 */
@OptIn(ExperimentalForeignApi::class)
actual fun createTvHttpClient(onPeerCert: (host: String, sha256Hex: String) -> Unit): HttpClient =
    HttpClient(Darwin) {
        expectSuccess = false
        install(WebSockets)
        engine {
            handleChallenge { _, _, challenge, completionHandler ->
                val space = challenge.protectionSpace
                val trust = space.serverTrust
                if (space.authenticationMethod == NSURLAuthenticationMethodServerTrust && trust != null) {
                    completionHandler(NSURLSessionAuthChallengeUseCredential.convert(), NSURLCredential.credentialForTrust(trust))
                } else {
                    completionHandler(NSURLSessionAuthChallengePerformDefaultHandling.convert(), null)
                }
            }
        }
    }
