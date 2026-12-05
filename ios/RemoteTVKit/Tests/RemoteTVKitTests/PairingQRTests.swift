import Foundation
import Testing
@testable import RemoteTVKit

@Suite("Pairing QR & Endpoint")
struct PairingQRTests {
    @Test("Parses canonical HUB_API.md QR payload")
    func parseCanonicalQR() throws {
        let uri = "rtv://pair?h=hub_3f2a&a=192.168.1.20&p=8443&c=AbCdEf1234567890-_&s=Zm9vYmFyYmF6cXV4MTIzNA"
        let payload = try PairingQRPayload.parse(uri)
        #expect(payload.hubId == "hub_3f2a")
        #expect(payload.address == "192.168.1.20")
        #expect(payload.port == 8443)
        #expect(payload.certSha256 == "AbCdEf1234567890-_")
        #expect(payload.secret == "Zm9vYmFyYmF6cXV4MTIzNA")

        let roundTrip = try PairingQRPayload.parse(payload.toURIString())
        #expect(roundTrip == payload)
    }

    @Test("Defaults port to 8443 when omitted")
    func defaultPort() throws {
        let uri = "rtv://pair?h=hub_1&a=hub_1.local&c=pin123&s=sec123"
        let payload = try PairingQRPayload.parse(uri)
        #expect(payload.port == 8443)
    }

    @Test("Rejects missing fields or wrong scheme")
    func invalidPayloads() {
        #expect(throws: PairingQRPayload.ParseError.unsupportedScheme("https")) {
            _ = try PairingQRPayload.parse("https://pair?h=1&a=1.2.3.4&c=a&s=b")
        }
        #expect(throws: PairingQRPayload.ParseError.missingField("c")) {
            _ = try PairingQRPayload.parse("rtv://pair?h=hub_1&a=1.2.3.4&s=sec")
        }
        #expect(throws: PairingQRPayload.ParseError.invalidPort("99999")) {
            _ = try PairingQRPayload.parse("rtv://pair?h=hub_1&a=1.2.3.4&p=99999&c=pin&s=sec")
        }
    }

    @Test("Formats IPv6 literals with brackets in URLs")
    func ipv6BracketFormatting() throws {
        let endpoint = HubEndpoint(host: "fd00::1", port: 8443, useTLS: true)
        let http = try endpoint.httpURL(path: "/v1/health")
        let ws = try endpoint.webSocketURL()
        #expect(http.absoluteString == "https://[fd00::1]:8443/v1/health")
        #expect(ws.absoluteString == "wss://[fd00::1]:8443/v1/ws")
    }
}
