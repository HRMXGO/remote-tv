@preconcurrency import Shared
import Foundation
import RemoteTVCore

/// `LocalModel` on Apple Foundation Models (addendum 01 section 3, iOS order 1).
///
/// The KMP brain sends the system prompt, the `<tv_data>`/`<request>` user message and the 8.3
/// tools as JSON Schema. The tools become Foundation Models tools with guided generation
/// (JSONSchemaConverter); the calls the model makes in its first round are returned as
/// `ModelReply.calls`. The brain validates the plan and applies the risk policy exactly as for any
/// other model (plan 6.10, 6.11). On iPhones without Apple Intelligence this reports unavailable
/// and the chain falls to Tier 1 only (order 3).
final class AppleFoundationModel: NSObject, LocalModel, @unchecked Sendable {
    let name = "apple-fm"
    private let enabled: @Sendable () -> Bool

    init(enabled: @escaping @Sendable () -> Bool) {
        self.enabled = enabled
    }

    static var availabilityText: String {
        if #available(iOS 26.0, macOS 26.0, *) {
            let a = FoundationModelsPlanner.availability()
            return a.available ? "Apple Intelligence ready" : "Unavailable: \(a.reason)"
        }
        return "Needs iOS 26 and an Apple Intelligence iPhone"
    }

    static var isSupported: Bool {
        if #available(iOS 26.0, macOS 26.0, *) { return FoundationModelsPlanner.availability().available }
        return false
    }

    func isAvailable(completionHandler: @escaping (KotlinBoolean?, (any Error)?) -> Void) {
        completionHandler(KotlinBoolean(bool: enabled() && Self.isSupported), nil)
    }

    func complete(request: ModelRequest, completionHandler: @escaping (ModelReply?, (any Error)?) -> Void) {
        let done = UncheckedBox(value: completionHandler)
        guard #available(iOS 26.0, macOS 26.0, *) else {
            done.value(nil, PlannerError.unavailable("needs iOS 26"))
            return
        }
        let system = request.system
        let user = request.user
        let repair = request.repairError
        let timeout = Int(request.timeoutMs)
        let specs = request.tools.map {
            PlannerToolSpec(name: $0.name, description: $0.description_, parametersJSON: $0.parametersJson)
        }
        Task.detached(priority: .userInitiated) {
            do {
                let reply = try await FoundationModelsPlanner().plan(system: system, user: user, tools: specs,
                                                                    repairError: repair, timeoutMs: timeout)
                let calls = reply.calls.map { ModelToolCall(name: $0.name, argsJson: $0.argsJSON) }
                done.value(ModelReply(calls: calls, text: reply.text), nil)
            } catch {
                // Any error makes the brain fall through to the next model (SHARED_API.md section 6).
                done.value(nil, error as NSError)
            }
        }
    }
}
