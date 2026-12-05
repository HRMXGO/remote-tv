import RemoteTVKit
import SwiftUI
import UIKit

/// Keyboard passthrough sheet per plan 3.3, 6.9 & HUB_API.md.
///
/// Supports:
/// - Whole-field revision streaming (`cmd.text` with monotonic `rev`, 50 ms debounce).
/// - Method switcher (`Auto`, `TV keyboard`, `USB keyboard`) with owner-only "Remember for app".
/// - USB HID "Clear TV field" (`clear_first: true`) and autocorrect off by default under HID.
/// - Password/Secret mode (`secret: true`, never logged or sent to LLM).
/// - AutoFill Content Type selector (Default, Username, Email, Password, One-Time Code) so iOS
///   presents its Passwords key icon for saved credentials (plan 6.9).
public struct TVKeyboardSheetView: View {
    @Bindable var store: RemoteStore

    @State private var selectedMethod: KeyboardMethod = .auto
    @State private var rememberForApp: Bool = false
    @State private var contentTypeChoice: AutoFillFieldType = .standard
    @State private var debounceTask: Task<Void, Never>?
    @FocusState private var fieldFocused: Bool

    public enum AutoFillFieldType: String, CaseIterable, Identifiable {
        case standard = "Text"
        case username = "Username"
        case email = "Email"
        case password = "Password"
        case oneTimeCode = "2FA Code"

        public var id: String { rawValue }

        var uiContentType: UITextContentType? {
            switch self {
            case .standard: return nil
            case .username: return .username
            case .email: return .emailAddress
            case .password: return .password
            case .oneTimeCode: return .oneTimeCode
            }
        }
    }

    public init(store: RemoteStore) {
        self.store = store
    }

    private var isUSBMethod: Bool {
        store.keyboardState.method == .hidTyping
    }

    public var body: some View {
        NavigationStack {
            Form {
                Section("Text Entry on TV") {
                    if store.keyboardState.method == .unsupported {
                        Label("This TV app does not support remote text entry.", systemImage: "exclamationmark.triangle.fill")
                            .foregroundStyle(.orange)
                    } else {
                        if store.keyboardIsSecret || contentTypeChoice == .password {
                            SecureField("Type hidden text for TV…", text: $store.keyboardText)
                                .textContentType(contentTypeChoice.uiContentType)
                                .autocorrectionDisabled(true)
                                .textInputAutocapitalization(.never)
                                .focused($fieldFocused)
                                .submitLabel(.done)
                                .onSubmit { submitText() }
                        } else {
                            TextField("Type for TV…", text: $store.keyboardText)
                                .textContentType(contentTypeChoice.uiContentType)
                                .autocorrectionDisabled(isUSBMethod || contentTypeChoice != .standard)
                                .textInputAutocapitalization(contentTypeChoice == .standard ? .sentences : .never)
                                .focused($fieldFocused)
                                .submitLabel(.done)
                                .onSubmit { submitText() }
                        }

                        if let maxLen = store.keyboardState.constraints?.maxLen {
                            HStack {
                                Text("Method: \(store.keyboardState.method.displayName)")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                Spacer()
                                Text("\(store.keyboardText.count)/\(maxLen)")
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }

                    if let partialReport = store.keyboardPartialReport {
                        VStack(alignment: .leading, spacing: 6) {
                            Label(partialReport, systemImage: "exclamationmark.circle.fill")
                                .font(.caption)
                                .foregroundStyle(.orange)
                            Button("Clear TV Field & Retype") {
                                HapticFeedback.keyTap()
                                Task {
                                    await store.sendKeyboardRevision(text: store.keyboardText, submit: false, clearFirst: true)
                                }
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.small)
                        }
                    }
                }

                Section("Privacy & AutoFill") {
                    Toggle("Hide Text (Secret / Password)", isOn: $store.keyboardIsSecret)
                    Picker("AutoFill Type", selection: $contentTypeChoice) {
                        ForEach(AutoFillFieldType.allCases) { kind in
                            Text(kind.rawValue).tag(kind)
                        }
                    }
                    .onChange(of: contentTypeChoice) { _, newValue in
                        if newValue == .password {
                            store.keyboardIsSecret = true
                        }
                    }
                }

                Section("Typing Method") {
                    Picker("Method", selection: $selectedMethod) {
                        Text("Auto").tag(KeyboardMethod.auto)
                        Text("TV Keyboard").tag(KeyboardMethod.networkText)
                        Text("USB Keyboard").tag(KeyboardMethod.hidTyping)
                    }
                    .pickerStyle(.segmented)
                    .onChange(of: selectedMethod) { _, newMethod in
                        Task { await store.setKeyboardMethod(newMethod, remember: rememberForApp) }
                    }

                    if store.settings.role == .owner {
                        Toggle("Remember method for current app", isOn: $rememberForApp)
                    }

                    if isUSBMethod {
                        Button(role: .destructive) {
                            HapticFeedback.keyTap()
                            store.keyboardText = ""
                            Task {
                                await store.sendKeyboardRevision(text: "", submit: false, clearFirst: true)
                            }
                        } label: {
                            Label("Clear Existing TV Field", systemImage: "delete.backward.fill")
                        }
                    }

                    if let reason = store.keyboardState.reason, !reason.isEmpty {
                        Text(reason)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }

                Section {
                    Button {
                        submitText()
                    } label: {
                        Label("Send & Submit (Enter)", systemImage: "return")
                            .font(.headline)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(store.keyboardState.method == .unsupported)
                }
            }
            .navigationTitle("TV Keyboard")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") {
                        Task { await store.closeKeyboardSheet() }
                    }
                }
            }
            .onAppear {
                selectedMethod = store.keyboardState.method == .unsupported ? .auto : store.keyboardState.method
                fieldFocused = true
                // If opened via `flow` with prefill text (e.g. search_app), send initial revision.
                if !store.keyboardText.isEmpty {
                    scheduleDebouncedSend(store.keyboardText)
                }
            }
            .onChange(of: store.keyboardText) { _, newText in
                scheduleDebouncedSend(newText)
            }
            .onDisappear {
                debounceTask?.cancel()
            }
        }
    }

    private func scheduleDebouncedSend(_ text: String) {
        debounceTask?.cancel()
        debounceTask = Task { @MainActor in
            try? await Task.sleep(for: .milliseconds(50))
            guard !Task.isCancelled else { return }
            await store.sendKeyboardRevision(text: text, submit: false, clearFirst: false)
        }
    }

    private func submitText() {
        debounceTask?.cancel()
        HapticFeedback.primaryAction()
        Task {
            await store.sendKeyboardRevision(text: store.keyboardText, submit: true, clearFirst: false)
            await store.closeKeyboardSheet()
        }
    }
}
