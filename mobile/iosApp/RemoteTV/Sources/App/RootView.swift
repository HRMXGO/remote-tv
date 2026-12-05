import SwiftUI

struct RootView: View {
    @Environment(BrainController.self) private var brain

    var body: some View {
        @Bindable var brain = brain
        Group {
            if brain.settings.onboarded {
                TabView {
                    RemoteView()
                        .tabItem { Label("Remote", systemImage: "av.remote") }
                    AppGridView()
                        .tabItem { Label("Apps", systemImage: "square.grid.3x3.fill") }
                    ActivityView()
                        .tabItem { Label("Activity", systemImage: "list.bullet.rectangle") }
                    SettingsView()
                        .tabItem { Label("Settings", systemImage: "gearshape") }
                }
            } else {
                OnboardingView()
            }
        }
        .sheet(item: $brain.pendingPrompt) { prompt in
            PromptSheet(prompt: prompt)
                .presentationDetents([.medium])
        }
    }
}

/// Confirmation or question from the brain (`needs_confirmation`, plan 4.7). Ignored prompts
/// expire in the brain (30 s, plan 4.8); dismissing the sheet answers "Cancel".
struct PromptSheet: View {
    @Environment(BrainController.self) private var brain
    @Environment(\.dismiss) private var dismiss
    let prompt: PromptModel
    @State private var answered = false

    var body: some View {
        VStack(spacing: 20) {
            Image(systemName: "questionmark.bubble.fill")
                .font(.largeTitle)
                .foregroundStyle(.tint)
            Text(prompt.question)
                .font(.title3.weight(.semibold))
                .multilineTextAlignment(.center)
            if prompt.options.isEmpty {
                // An explanation (e.g. a refused request): nothing to answer.
                Button("OK") { answered = true; dismiss() }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
            }
            ForEach(prompt.options, id: \.self) { option in
                Button {
                    answered = true
                    Task { await brain.answer(prompt, option: option) }
                    dismiss()
                } label: {
                    Text(option).frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .tint(["cancel", "no"].contains(option.lowercased()) ? .gray : .accentColor)
                .controlSize(.large)
            }
        }
        .padding(24)
        .onDisappear {
            // Swiping the sheet away declines; with no declining option the brain's 30 s timeout cancels.
            guard !answered, let decline = prompt.options.first(where: { ["cancel", "no"].contains($0.lowercased()) })
            else { return }
            Task { await brain.answer(prompt, option: decline) }
        }
    }
}
