import Foundation

/// Swift value types the UI uses. Kotlin objects are converted to these at the bridge
/// (SharedBridge.swift), so views never hold Kotlin references and everything is Sendable.

enum LinkStatus: String, Sendable {
    case absent, connecting, needsPairing, connected, unreachable, denied

    var label: String {
        switch self {
        case .absent: "Not set up"
        case .connecting: "Connecting…"
        case .needsPairing: "Needs pairing"
        case .connected: "Connected"
        case .unreachable: "Unreachable"
        case .denied: "Refused"
        }
    }

    var isUsable: Bool { self == .connected }
}

/// Result statuses (plan 4.7).
enum OutcomeStatus: String, Sendable {
    case verified, sentUnverified = "sent_unverified", failed, unsupported
    case needsConfirmation = "needs_confirmation", cancelled

    /// "Done" only when a signal confirmed the result; otherwise "Sent" (plan 3.4).
    var label: String {
        switch self {
        case .verified: "Done"
        case .sentUnverified: "Sent"
        case .failed: "Failed"
        case .unsupported: "Not supported"
        case .needsConfirmation: "Needs confirmation"
        case .cancelled: "Cancelled"
        }
    }

    var systemImage: String {
        switch self {
        case .verified: "checkmark.circle.fill"
        case .sentUnverified: "paperplane.fill"
        case .failed: "exclamationmark.triangle.fill"
        case .unsupported: "nosign"
        case .needsConfirmation: "questionmark.circle.fill"
        case .cancelled: "xmark.circle"
        }
    }
}

struct TVSnapshotModel: Sendable, Equatable {
    var power: String?           // nil = unknown: show "unknown", never guess (plan 4.4)
    var powerEvidence: String?
    var volume: Int?
    var muted: Bool?
    var app: String?
    var input: String?
    var absoluteVolume: Bool     // slider when true, − / mute / + only when false (plan 3.2)
    var tv: LinkStatus
    var gadget: LinkStatus
    var running: String?

    static let unknown = TVSnapshotModel(power: nil, powerEvidence: nil, volume: nil, muted: nil, app: nil, input: nil,
                                         absoluteVolume: false, tv: .absent, gadget: .absent, running: nil)
}

struct StepModel: Sendable, Equatable, Identifiable {
    var n: Int
    var tool: String
    var argsJSON: String
    var status: OutcomeStatus
    var channel: String?
    var detail: String
    var id: Int { n }
}

struct PromptModel: Sendable, Equatable, Identifiable {
    var id: String
    var question: String
    var options: [String]
}

struct OutcomeModel: Sendable, Equatable, Identifiable {
    var id: String
    var source: String       // key | tool | text | nl
    var input: String
    var status: OutcomeStatus
    var channel: String?
    var detail: String
    var tier: String?
    var steps: [StepModel]
    var prompt: PromptModel?
    var dataJSON: String
    var elapsedMs: Int
    var understood: String?
    var undoable: Bool
    var at: Date = Date()

    /// The one line shown under the talk button: what was understood and how it ended (plan 3.2).
    var summaryLine: String {
        let what = understood ?? (source == "nl" ? "“\(input)”" : input)
        let how = detail.isEmpty ? status.label : "\(status.label): \(detail)"
        return "\(what) — \(how)"
    }

    static func local(_ input: String, status: OutcomeStatus, detail: String) -> OutcomeModel {
        OutcomeModel(id: UUID().uuidString, source: "app", input: input, status: status, channel: nil, detail: detail,
                     tier: nil, steps: [], prompt: nil, dataJSON: "{}", elapsedMs: 0, understood: nil, undoable: false)
    }
}

struct CapsModel: Sendable, Equatable {
    var keys: [String] = []
    var tools: [String] = []
    var textMethods: [String] = ["network_text"]
    var pointer: Bool = false
    var gadget: [String: Bool] = [:]
    var models: [String] = []
}

struct PairOutcome: Sendable, Equatable {
    var ok: Bool
    var state: LinkStatus
    var message: String
    var pinSHA256: String?
}

struct AppItem: Sendable, Equatable, Identifiable, Hashable {
    var appId: String
    var name: String
    var id: String { appId }
}

struct InputItem: Sendable, Equatable, Codable, Identifiable, Hashable {
    var port: String          // "HDMI1"
    var label: String?        // "PlayStation"
    var id: String { port }
}

/// Persistent, non-secret brain settings (secrets live in the keychain via KeychainKeyValueStore).
struct BrainSettings: Codable, Sendable, Equatable {
    var tvHost: String?
    var tvMac: String?
    var tvName: String = "RemoteTV"
    var tvTls: Bool = true
    var gadgetHost: String?
    var gadgetPort: Int = 7878
    var gadgetPinSHA256: String?
    var audioOutput: String = "tv_speakers"     // or "soundbar" / "receiver" → relative volume
    var inputs: [InputItem] = []
    var landing: String = "leave"
    var useAppleIntelligence: Bool = true
    var requireUnlockForControls: Bool = false
    var onboarded: Bool = false
    /// Developer: talk to the Python simulator (`python -m sim --port-base N`) instead of a TV:
    /// REST N+1, WebSocket N+2, UPnP N+197.
    var devPortBase: Int?

    var restPort: Int { devPortBase.map { $0 + 1 } ?? 8001 }
    var wsPort: Int { devPortBase.map { $0 + 2 } ?? 8002 }
    var upnpPort: Int { devPortBase.map { $0 + 197 } ?? 9197 }

    static let key = "brain.settings.v1"

    static func load() -> BrainSettings {
        guard let d = UserDefaults.standard.data(forKey: key),
              let s = try? JSONDecoder().decode(BrainSettings.self, from: d) else { return BrainSettings() }
        return s
    }

    func save() {
        if let d = try? JSONEncoder().encode(self) { UserDefaults.standard.set(d, forKey: Self.key) }
    }
}
