import Foundation
import Testing
@testable import RemoteTVKit

@Suite("ULID")
struct ULIDTests {
    @Test("Generated ULID is 26-char Crockford Base32 and valid")
    func generateFormat() {
        let id = ULID.generate()
        #expect(id.count == 26)
        #expect(ULID.isValid(id))
    }

    @Test("Timestamp prefix sorts chronologically")
    func chronologicalOrder() {
        let earlier = ULID.generate(timestamp: Date(timeIntervalSince1970: 1_700_000_000))
        let later = ULID.generate(timestamp: Date(timeIntervalSince1970: 1_700_000_100))
        #expect(earlier.prefix(10) < later.prefix(10))
    }

    @Test("Rejects invalid lengths and disallowed Crockford characters")
    func validationRejectsBadInput() {
        #expect(!ULID.isValid("short"))
        #expect(!ULID.isValid("01JE7Q8ZK3V5M0C9T2W4X6Y8AI")) // 'I' disallowed
        #expect(!ULID.isValid("01JE7Q8ZK3V5M0C9T2W4X6Y8AL")) // 'L' disallowed
        #expect(!ULID.isValid("01JE7Q8ZK3V5M0C9T2W4X6Y8AO")) // 'O' disallowed
        #expect(!ULID.isValid("01JE7Q8ZK3V5M0C9T2W4X6Y8AU")) // 'U' disallowed
        #expect(!ULID.isValid("81JE7Q8ZK3V5M0C9T2W4X6Y8AB")) // overflow > '7'
        #expect(ULID.isValid("01JE7Q8ZK3V5M0C9T2W4X6Y8AB"))
    }
}
