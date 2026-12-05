import Foundation

/// A tool as the KMP brain publishes it (`ModelRequest.tools`, SHARED_API.md section 6):
/// name, description and a JSON Schema for the arguments (plan 8.3, hub/remotetv/ai/schema.py).
public struct PlannerToolSpec: Sendable, Equatable {
    public var name: String
    public var description: String
    public var parametersJSON: String

    public init(name: String, description: String, parametersJSON: String) {
        self.name = name
        self.description = description
        self.parametersJSON = parametersJSON
    }

    public var parameters: JSONValue { (try? JSONValue.parse(parametersJSON)) ?? .object([:]) }

    /// Property names in schema order (`required` lists every one: plan 8.3 "every argument required").
    public var propertyNames: [String] {
        if let req = parameters["required"]?.arrayValue?.compactMap(\.stringValue), !req.isEmpty { return req }
        return parameters["properties"]?.objectValue?.keys.sorted() ?? []
    }

    /// Fills absent arguments with `null`, so a model that leaves out a nullable argument still
    /// produces the "required and nullable" shape the validator expects. Unknown keys are kept:
    /// the validator rejects them (it is the single judge, plan 6.10).
    public func completeArguments(_ args: [String: JSONValue]) -> [String: JSONValue] {
        var out = args
        for name in propertyNames where out[name] == nil { out[name] = .null }
        return out
    }
}

public struct PlannerCall: Sendable, Equatable {
    public var name: String
    public var argsJSON: String
    public init(name: String, argsJSON: String) { self.name = name; self.argsJSON = argsJSON }
}

public struct PlannerReply: Sendable, Equatable {
    public var calls: [PlannerCall]
    public var text: String
    public var elapsedMs: Int
    public init(calls: [PlannerCall], text: String, elapsedMs: Int) {
        self.calls = calls; self.text = text; self.elapsedMs = elapsedMs
    }
}

public enum PlannerError: Error, Equatable, CustomStringConvertible {
    case unavailable(String)
    case timeout
    case contextTooLarge
    case refused(String)
    case failed(String)

    public var description: String {
        switch self {
        case .unavailable(let why): "Apple Intelligence unavailable: \(why)"
        case .timeout: "On-device model timed out"
        case .contextTooLarge: "Request too large for the on-device model"
        case .refused(let why): "On-device model refused: \(why)"
        case .failed(let why): "On-device model failed: \(why)"
        }
    }
}

/// The 8.3 tool set, mirrored from hub/remotetv/ai/schema.py. Used only for previews, the
/// verifier and as a fallback; the live list always comes from the KMP brain's ModelRequest.
public enum ReferenceToolSpecs {
    public static let allowedKeys: [String] =
        ["KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT", "KEY_ENTER",
         "KEY_RETURN", "KEY_HOME", "KEY_EXIT", "KEY_INFO", "KEY_GUIDE", "KEY_MENU",
         "KEY_VOLUP", "KEY_VOLDOWN", "KEY_MUTE", "KEY_CHUP", "KEY_CHDOWN",
         "KEY_PLAY", "KEY_PAUSE", "KEY_STOP", "KEY_REWIND", "KEY_FF", "KEY_SOURCE", "KEY_TOOLS"]
        + (0...9).map { "KEY_\($0)" }

    private static func obj(_ props: [(String, String)]) -> String {
        let body = props.map { "\"\($0.0)\":\($0.1)" }.joined(separator: ",")
        let req = props.map { "\"\($0.0)\"" }.joined(separator: ",")
        return "{\"type\":\"object\",\"properties\":{\(body)},\"required\":[\(req)],\"additionalProperties\":false}"
    }

    public static var all: [PlannerToolSpec] {
        let keys = allowedKeys.map { "\"\($0)\"" }.joined(separator: ",")
        return [
            .init(name: "power", description: "Turn the TV on or off.",
                  parametersJSON: obj([("state", #"{"type":"string","enum":["on","off"]}"#)])),
            .init(name: "set_volume", description: "Set the TV volume to an absolute level 0-100.",
                  parametersJSON: obj([("level", #"{"type":"integer","minimum":0,"maximum":100}"#)])),
            .init(name: "adjust_volume",
                  description: "Change the volume by a relative number of steps (positive = louder, negative = quieter).",
                  parametersJSON: obj([("delta", #"{"type":"integer","minimum":-50,"maximum":50}"#)])),
            .init(name: "mute", description: "Mute (true), unmute (false) or toggle mute.",
                  parametersJSON: obj([("on", #"{"anyOf":[{"type":"boolean"},{"type":"string","enum":["toggle"]}]}"#)])),
            .init(name: "switch_input", description: "Switch the TV input source. Use a name from the inputs list.",
                  parametersJSON: obj([("source", #"{"type":"string"}"#)])),
            .init(name: "launch_app",
                  description: "Open an app. `app` must be an app from the catalog (name or id). `content` is reserved: always null.",
                  parametersJSON: obj([("app", #"{"type":"string"}"#), ("content", #"{"type":"null"}"#)])),
            .init(name: "list_apps", description: "List the installed apps.", parametersJSON: obj([])),
            .init(name: "search_app", description: "Open an app and search inside it for `query`.",
                  parametersJSON: obj([("app", #"{"type":"string"}"#), ("query", #"{"type":"string"}"#)])),
            .init(name: "type_text",
                  description: "Type text into the TV's focused text field; submit=true presses Enter afterwards.",
                  parametersJSON: obj([("text", #"{"type":"string"}"#), ("submit", #"{"type":"boolean"}"#)])),
            .init(name: "press_keys",
                  description: "Press remote keys, only when the user asked for specific keys. `repeat` repeats the whole sequence (1-20, null = 1); `interval_ms` null = default.",
                  parametersJSON: obj([
                    ("keys", "{\"type\":\"array\",\"items\":{\"type\":\"string\",\"enum\":[\(keys)]}}"),
                    ("repeat", #"{"type":["integer","null"],"minimum":1,"maximum":20}"#),
                    ("interval_ms", #"{"type":["integer","null"],"minimum":0,"maximum":2000}"#),
                  ])),
            .init(name: "navigate_menu",
                  description: "Run a stored settings path by name (from the paths list only). `value` null if none.",
                  parametersJSON: obj([("target", #"{"type":"string"}"#), ("value", #"{"type":["string","null"]}"#)])),
            .init(name: "media_control", description: "Playback control.",
                  parametersJSON: obj([("action", #"{"type":"string","enum":["play","pause","play_pause","stop","rewind","fast_forward"]}"#)])),
            .init(name: "set_channel",
                  description: "Change channel: either a channel `number` or a `direction` (up/down); the other is null.",
                  parametersJSON: obj([
                    ("number", #"{"type":["integer","null"],"minimum":1,"maximum":9999}"#),
                    ("direction", #"{"type":["string","null"],"enum":["up","down",null]}"#),
                  ])),
            .init(name: "run_macro", description: "Run a stored macro by name (from the macros list only).",
                  parametersJSON: obj([("name", #"{"type":"string"}"#)])),
            .init(name: "get_state", description: "Report the TV's current state (for questions about it).",
                  parametersJSON: obj([])),
            .init(name: "ask_user",
                  description: "Ask the user a short question when the request is ambiguous, unknown, unsafe or out of scope. `options` may be empty.",
                  parametersJSON: obj([("question", #"{"type":"string"}"#),
                                       ("options", #"{"type":"array","items":{"type":"string"}}"#)])),
        ]
    }
}
