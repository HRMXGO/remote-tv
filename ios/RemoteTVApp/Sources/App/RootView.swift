import RemoteTVKit
import SwiftUI

/// Root container switching between Onboarding/Pairing (plan 3.1) and the 5-tab daily interface
/// (Remote, Apps, Shortcuts, Activity, Settings; plan 7.1), plus global Keyboard sheet,
/// non-intrusive TV-keyboard pill (plan 3.3), and NL Prompt modal (plan 4.8).
public struct RootView: View {
    @Bindable var store: RemoteStore
    @Bindable var speechService: SpeechRecognizerService
    @State private var selectedTab: MainTab = .remote

    public enum MainTab: Hashable {
        case remote
        case apps
        case shortcuts
        case activity
        case settings
    }

    public init(store: RemoteStore, speechService: SpeechRecognizerService) {
        self.store = store
        self.speechService = speechService
    }

    public var body: some View {
        Group {
            if store.isPaired {
                mainTabs
            } else {
                OnboardingFlowView(store: store)
            }
        }
        .sheet(isPresented: $store.isKeyboardSheetPresented) {
            TVKeyboardSheetView(store: store)
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
        }
        .sheet(item: Binding(
            get: { store.activePrompt },
            set: { newValue in
                if newValue == nil, store.activePrompt != nil {
                    Task { await store.answerPrompt(choice: "no") }
                }
            }
        )) { prompt in
            NLPromptSheetView(store: store, prompt: prompt)
                .presentationDetents([prompt.kind == .gate ? .large : .medium])
                .interactiveDismissDisabled(prompt.kind == .confirm)
        }
    }

    private var mainTabs: some View {
        ZStack(alignment: .bottom) {
            TabView(selection: $selectedTab) {
                RemoteScreenView(store: store, speechService: speechService)
                    .tabItem {
                        Label("Remote", systemImage: "av.remote.fill")
                    }
                    .tag(MainTab.remote)

                AppsGridView(store: store)
                    .tabItem {
                        Label("Apps", systemImage: "square.grid.2x2.fill")
                    }
                    .tag(MainTab.apps)

                ShortcutsView(store: store)
                    .tabItem {
                        Label("Shortcuts", systemImage: "bolt.horizontal.fill")
                    }
                    .tag(MainTab.shortcuts)

                ActivityFeedView(store: store, onEditInRemote: { record in
                    store.loadOutcomeForEditing(record)
                    selectedTab = .remote
                })
                .tabItem {
                    Label("Activity", systemImage: "clock.arrow.circlepath")
                }
                .tag(MainTab.activity)

                SettingsView(store: store)
                    .tabItem {
                        Label("Settings", systemImage: "gearshape.fill")
                    }
                    .tag(MainTab.settings)
            }

            // Non-intrusive TV keyboard pill (plan 3.3): never steals focus from D-pad navigation.
            if store.showTVKeyboardPill && !store.isKeyboardSheetPresented {
                Button {
                    HapticFeedback.keyTap()
                    Task { await store.openKeyboardSheet() }
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "keyboard.fill")
                        Text("TV keyboard is open: tap to type")
                            .font(.subheadline.weight(.semibold))
                    }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(.ultraThinMaterial, in: Capsule())
                    .overlay(Capsule().strokeBorder(.tint.opacity(0.6), lineWidth: 1))
                    .shadow(radius: 6, y: 3)
                }
                .padding(.bottom, 64)
                .transition(.move(edge: .bottom).combined(with: .opacity))
                .accessibilityLabel("TV keyboard is open. Tap to open iPhone keyboard.")
            }
        }
        .animation(.spring(duration: 0.25), value: store.showTVKeyboardPill)
    }
}
