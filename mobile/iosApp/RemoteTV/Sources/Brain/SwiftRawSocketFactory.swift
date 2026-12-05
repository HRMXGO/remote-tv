#if RTV_SWIFT_SOCKETS
@preconcurrency import Shared
import Foundation
import RemoteTVCore

/// Plugs Network.framework sockets (RemoteTVCore.NWRawSocket) into the KMP executor client, so the
/// gadget's TLS key pin is enforced on iOS (SHARED_API.md "Known iOS limits"). Needs the
/// `RawSocketFactory` hook proposed in docs/impl2/NOTES.md; build with `-D RTV_SWIFT_SOCKETS`
/// (OTHER_SWIFT_FLAGS) once shared-core ships it, and call `SwiftRawSocketFactory.install()` at launch.
final class SwiftRawSocketFactory: NSObject, RawSocketFactory, @unchecked Sendable {
    static func install() { RawSockets.shared.factory = SwiftRawSocketFactory() }

    func open(host: String, port: Int32, tls: Bool, pinSha256: String?, timeoutMs: Int64,
              completionHandler: @escaping ((any RawSocket)?, (any Error)?) -> Void) {
        let done = UncheckedBox(value: completionHandler)
        Task.detached {
            do {
                let s = try await NWRawSocket.open(host: host, port: Int(port), tls: tls, pinSHA256: pinSha256,
                                                   timeoutMs: Int(timeoutMs))
                done.value(SwiftRawSocket(s), nil)
            } catch {
                done.value(nil, error as NSError)
            }
        }
    }
}

final class SwiftRawSocket: NSObject, RawSocket, @unchecked Sendable {
    private let socket: NWRawSocket
    private let lock = NSLock()
    private var pending = Data()      // bytes read but not yet handed to Kotlin

    init(_ socket: NWRawSocket) { self.socket = socket }

    var peerPinSha256: String? { socket.peerPinSHA256 }

    func read(buf: KotlinByteArray, completionHandler: @escaping (KotlinInt?, (any Error)?) -> Void) {
        let done = UncheckedBox(value: completionHandler)
        let target = UncheckedBox(value: buf)
        Task.detached { [self] in
            do {
                var chunk = lock.withLock { () -> Data in let d = pending; pending = Data(); return d }
                if chunk.isEmpty {
                    guard let d = try await socket.read(maxLength: Int(target.value.size)) else {
                        done.value(KotlinInt(int: -1), nil)
                        return
                    }
                    chunk = d
                }
                let n = min(chunk.count, Int(target.value.size))
                for (i, b) in chunk.prefix(n).enumerated() { target.value.set(index: Int32(i), value: Int8(bitPattern: b)) }
                if n < chunk.count { lock.withLock { pending = chunk.dropFirst(n) + pending } }
                done.value(KotlinInt(int: Int32(n)), nil)
            } catch {
                done.value(nil, error as NSError)
            }
        }
    }

    func write(bytes: KotlinByteArray, completionHandler: @escaping ((any Error)?) -> Void) {
        let done = UncheckedBox(value: completionHandler)
        var data = Data(count: Int(bytes.size))
        for i in 0..<Int(bytes.size) { data[i] = UInt8(bitPattern: bytes.get(index: Int32(i))) }
        let payload = data
        Task.detached { [socket] in
            do { try await socket.write(payload); done.value(nil) } catch { done.value(error as NSError) }
        }
    }

    func close() { socket.close() }
}
#endif
