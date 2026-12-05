import SwiftUI

/// Keyboard to the TV (plan 3.3, 6.9). The brain picks the method: the TV's own keyboard over the
/// network ("network_text") or the gadget's USB keyboard ("hid"). Passwords are hidden and never
/// logged or sent to a model (the text goes straight to `RemoteBrain.text`, not to `request`).
struct KeyboardSheet: View {
    @Environment(BrainController.self) private var brain
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var secret = false
    @FocusState private var focused: Bool

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Group {
                        if secret { SecureField("Text for the TV", text: $text) }
                        else { TextField("Text for the TV", text: $text) }
                    }
                    .focused($focused)
                    .rtvPlainEntry()
                    .submitLabel(.send)
                    .onSubmit { send(submit: true) }
                    Toggle("Hide text (password)", isOn: $secret)
                } footer: {
                    Text(methodText)
                }
                Section {
                    Button("Send") { send(submit: false) }.disabled(text.isEmpty)
                    Button("Send and press Enter") { send(submit: true) }.disabled(text.isEmpty)
                    Button("Delete one character") { Task { await brain.press("backspace") } }
                        .disabled(!brain.caps.textMethods.contains("hid"))
                }
                if let o = brain.lastOutcome, o.source == "text" {
                    Section { Label(o.status.label + (o.detail.isEmpty ? "" : ": \(o.detail)"), systemImage: o.status.systemImage) }
                }
            }
            .navigationTitle("Keyboard")
            .rtvInlineTitle()
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Done") { dismiss() } } }
            .onAppear { focused = true }
        }
    }

    private var methodText: String {
        let m = brain.caps.textMethods
        if m.contains("network_text") && m.contains("hid") {
            return "Uses the TV's keyboard when a text field is open; otherwise types through the gadget's USB keyboard."
        }
        if m.contains("hid") { return "Types through the gadget's USB keyboard." }
        return "Open a search or text field on the TV first; the text goes to the TV's on-screen keyboard."
    }

    private func send(submit: Bool) {
        let t = text
        guard !t.isEmpty else { return }
        text = ""
        Task { await brain.typeText(t, submit: submit) }
    }
}
