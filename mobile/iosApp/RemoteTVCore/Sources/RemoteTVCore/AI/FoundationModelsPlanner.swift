#if canImport(FoundationModels)
import Foundation
import FoundationModels

/// Converts the brain's JSON Schema (the subset used by plan 8.3) to a Foundation Models
/// `GenerationSchema`, so the on-device model's guided generation enforces types, enums and ranges.
///
/// Mapping:
/// - `string` + `enum` → `anyOf` string choices; plain `string` → `String`
/// - `integer` + `minimum`/`maximum` → `Int` with `.range` / `.minimum` / `.maximum`
/// - `boolean` → `Bool`; `number` → `Double`
/// - `array` + `items` → `arrayOf`
/// - `anyOf` → `anyOf` schemas
/// - nullable (`["integer","null"]`, enum containing null) → the property is optional; absent
///   becomes `null` afterwards (`PlannerToolSpec.completeArguments`)
/// - `{"type":"null"}` (reserved, always null) → not offered to the model, filled with `null`
@available(iOS 26.0, macOS 26.0, *)
public enum JSONSchemaConverter {
    public struct Unsupported: Error, CustomStringConvertible {
        public let description: String
    }

    public static func generationSchema(for tool: PlannerToolSpec) throws -> GenerationSchema {
        let root = try objectSchema(name: tool.name + "_args", json: tool.parameters)
        return try GenerationSchema(root: root, dependencies: [])
    }

    static func objectSchema(name: String, json: JSONValue) throws -> DynamicGenerationSchema {
        let props = json["properties"]?.objectValue ?? [:]
        let order = json["required"]?.arrayValue?.compactMap(\.stringValue) ?? props.keys.sorted()
        var out: [DynamicGenerationSchema.Property] = []
        for key in order {
            guard let p = props[key] else { continue }
            if isAlwaysNull(p) { continue }
            let (schema, nullable) = try propertySchema(name: "\(name)_\(key)", json: p)
            out.append(.init(name: key, description: p["description"]?.stringValue, schema: schema, isOptional: nullable))
        }
        return DynamicGenerationSchema(name: name, description: json["description"]?.stringValue, properties: out)
    }

    static func isAlwaysNull(_ json: JSONValue) -> Bool {
        json["type"]?.stringValue == "null"
    }

    /// Returns the schema and whether `null` is allowed.
    static func propertySchema(name: String, json: JSONValue) throws -> (DynamicGenerationSchema, Bool) {
        if let anyOf = json["anyOf"]?.arrayValue {
            var nullable = false
            var choices: [DynamicGenerationSchema] = []
            for (i, alt) in anyOf.enumerated() {
                if isAlwaysNull(alt) { nullable = true; continue }
                let (s, n) = try propertySchema(name: "\(name)_\(i)", json: alt)
                nullable = nullable || n
                choices.append(s)
            }
            if choices.count == 1 { return (choices[0], nullable) }
            return (DynamicGenerationSchema(name: name, anyOf: choices), nullable)
        }

        var types: [String] = []
        if let t = json["type"]?.stringValue { types = [t] }
        else if let ts = json["type"]?.arrayValue { types = ts.compactMap(\.stringValue) }
        var nullable = types.contains("null")
        types.removeAll { $0 == "null" }

        if let e = json["enum"]?.arrayValue {
            if e.contains(.null) { nullable = true }
            let strings = e.compactMap(\.stringValue)
            if !strings.isEmpty {
                return (DynamicGenerationSchema(name: name, anyOf: strings), nullable)
            }
        }

        switch types.first ?? "string" {
        case "string":
            return (DynamicGenerationSchema(type: String.self), nullable)
        case "integer":
            let lo = json["minimum"]?.intValue, hi = json["maximum"]?.intValue
            var guides: [GenerationGuide<Int>] = []
            if let lo, let hi { guides = [.range(lo...hi)] }
            else if let lo { guides = [.minimum(lo)] }
            else if let hi { guides = [.maximum(hi)] }
            return (DynamicGenerationSchema(type: Int.self, guides: guides), nullable)
        case "number":
            return (DynamicGenerationSchema(type: Double.self), nullable)
        case "boolean":
            return (DynamicGenerationSchema(type: Bool.self), nullable)
        case "array":
            let items = json["items"] ?? .object(["type": .string("string")])
            let (itemSchema, _) = try propertySchema(name: "\(name)_item", json: items)
            return (DynamicGenerationSchema(arrayOf: itemSchema,
                                            minimumElements: json["minItems"]?.intValue,
                                            maximumElements: json["maxItems"]?.intValue), nullable)
        case "object":
            return (try objectSchema(name: name, json: json), nullable)
        default:
            throw Unsupported(description: "JSON Schema type \(types) in \(name)")
        }
    }

    /// GeneratedContent → JSON (numbers that are whole become integers).
    public static func json(from content: GeneratedContent) -> JSONValue {
        switch content.kind {
        case .null: return .null
        case .bool(let b): return .bool(b)
        case .number(let d): return d.rounded() == d && abs(d) < 1e15 ? .int(Int(d)) : .double(d)
        case .string(let s): return .string(s)
        case .array(let a): return .array(a.map(json(from:)))
        case .structure(let props, _): return .object(props.mapValues(json(from:)))
        @unknown default: return (try? JSONValue.parse(content.jsonString)) ?? .null
        }
    }
}

/// Records every tool call the model makes; the recorded calls are the plan. Nothing is executed
/// here: the brain validates the whole plan and applies the risk policy before the first step
/// (plan 4.3, 6.10, 6.11).
@available(iOS 26.0, macOS 26.0, *)
final class CallRecorder: @unchecked Sendable {
    private let lock = NSLock()
    private var calls: [PlannerCall] = []
    let limit: Int
    init(limit: Int) { self.limit = limit }

    /// Returns the 1-based step number, or nil when the plan is full.
    func record(_ call: PlannerCall) -> Int? {
        lock.withLock {
            guard calls.count < limit else { return nil }
            calls.append(call)
            return calls.count
        }
    }

    var snapshot: [PlannerCall] { lock.withLock { calls } }
}

@available(iOS 26.0, macOS 26.0, *)
struct RecordingTool: Tool {
    typealias Arguments = GeneratedContent
    typealias Output = String

    let spec: PlannerToolSpec
    let parameters: GenerationSchema
    let recorder: CallRecorder

    var name: String { spec.name }
    var description: String { spec.description }

    func call(arguments: GeneratedContent) async throws -> String {
        var args: [String: JSONValue] = [:]
        if case .object(let o) = JSONSchemaConverter.json(from: arguments) { args = o }
        let full = spec.completeArguments(args)
        guard let step = recorder.record(PlannerCall(name: spec.name, argsJSON: JSONValue.object(full).jsonString)) else {
            return "Plan limit reached (8 steps). Stop calling tools and reply with one short sentence."
        }
        // Every output ends the plan: calls the model makes in parallel in its first round are the plan;
        // later rounds are ignored (FoundationModelsPlanner.firstRound), so tell it to stop.
        return "Recorded as step \(step). The plan is complete: do not call any more tools. Reply with one short sentence."
    }
}

/// Apple Foundation Models adapter core (addendum 01 section 3, iOS order 1).
/// Native tool calling over the 8.3 tools: each tool call the model makes is recorded, in order,
/// as one step of the plan.
@available(iOS 26.0, macOS 26.0, *)
public struct FoundationModelsPlanner: Sendable {
    public static let modelName = "apple-fm"
    public static let maxCalls = 8

    public init() {}

    /// Cheap availability check (no model load).
    public static func availability() -> (available: Bool, reason: String) {
        switch SystemLanguageModel.default.availability {
        case .available:
            return (true, "available")
        case .unavailable(let reason):
            switch reason {
            case .deviceNotEligible: return (false, "this device does not support Apple Intelligence")
            case .appleIntelligenceNotEnabled: return (false, "Apple Intelligence is turned off in Settings")
            case .modelNotReady: return (false, "the model is still downloading")
            @unknown default: return (false, "unavailable")
            }
        @unknown default:
            return (false, "unavailable")
        }
    }

    static let toolDirective = """

    You answer by calling tools. Each call is one step of the plan; nothing runs until you finish. \
    Make the fewest calls, in order, then reply with one short sentence. If nothing fits, call only ask_user.
    """

    /// The tool calls of the model's first round, in order. The model emits every step of a multi-step
    /// plan as parallel calls in that round; later rounds only react to tool outputs (and were seen to
    /// repeat or invent steps on the on-device model), so they are not part of the plan.
    static func firstRound(_ transcript: Transcript, specs: [String: PlannerToolSpec]) -> [PlannerCall]? {
        for entry in transcript {
            guard case .toolCalls(let calls) = entry else { continue }
            return calls.map { call in
                var args: [String: JSONValue] = [:]
                if case .object(let o) = JSONSchemaConverter.json(from: call.arguments) { args = o }
                let full = specs[call.toolName]?.completeArguments(args) ?? args
                return PlannerCall(name: call.toolName, argsJSON: JSONValue.object(full).jsonString)
            }
        }
        return nil
    }

    /// Model-side tidy-up before the brain's validator (which stays the judge):
    /// - `ask_user` must stand alone (prompt rule), so a plan containing it becomes that question only;
    /// - `get_state` used as a "look first" preamble before real steps is dropped (it changes nothing).
    public static func normalize(_ calls: [PlannerCall]) -> [PlannerCall] {
        if let ask = calls.first(where: { $0.name == "ask_user" }) { return [ask] }
        let actions = calls.filter { $0.name != "get_state" }
        return actions.isEmpty ? calls : actions
    }

    public func plan(system: String, user: String, tools specs: [PlannerToolSpec],
                     repairError: String?, timeoutMs: Int) async throws -> PlannerReply {
        let (ok, why) = Self.availability()
        guard ok else { throw PlannerError.unavailable(why) }

        let recorder = CallRecorder(limit: Self.maxCalls)
        var tools: [any Tool] = []
        for spec in specs {
            do {
                tools.append(RecordingTool(spec: spec, parameters: try JSONSchemaConverter.generationSchema(for: spec),
                                           recorder: recorder))
            } catch {
                throw PlannerError.failed("tool \(spec.name): \(error)")
            }
        }
        let instructions = system + Self.toolDirective
        let sessionTools = tools
        var prompt = user
        if let repairError, !repairError.isEmpty {
            prompt += "\n\nYour previous plan was rejected: \(repairError)\nMake a corrected plan."
        }
        let start = Date()
        let deadline = max(500, timeoutMs)
        let specsByName = Dictionary(specs.map { ($0.name, $0) }, uniquingKeysWith: { a, _ in a })
        let outcome: (text: String, firstRound: [PlannerCall]?)
        do {
            outcome = try await withThrowingTaskGroup(of: (text: String, firstRound: [PlannerCall]?).self) { group in
                let finalPrompt = prompt
                group.addTask {
                    let session = LanguageModelSession(model: .default, tools: sessionTools, instructions: instructions)
                    let r = try await session.respond(to: finalPrompt, options: GenerationOptions(sampling: .greedy))
                    return (r.content, Self.firstRound(session.transcript, specs: specsByName))
                }
                group.addTask {
                    try await Task.sleep(nanoseconds: UInt64(deadline) * 1_000_000)
                    throw PlannerError.timeout
                }
                defer { group.cancelAll() }
                return try await group.next() ?? ("", nil)
            }
        } catch let e as PlannerError {
            throw e
        } catch let e as LanguageModelSession.GenerationError {
            switch e {
            case .exceededContextWindowSize: throw PlannerError.contextTooLarge
            case .guardrailViolation, .refusal: throw PlannerError.refused(e.localizedDescription)
            default: throw PlannerError.failed(e.localizedDescription)
            }
        } catch {
            throw PlannerError.failed(error.localizedDescription)
        }
        let calls = outcome.firstRound ?? Array(recorder.snapshot.prefix(1))
        return PlannerReply(calls: Self.normalize(Array(calls.prefix(Self.maxCalls))), text: outcome.text,
                            elapsedMs: Int(Date().timeIntervalSince(start) * 1000))
    }
}
#endif
