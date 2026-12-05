import SwiftUI

@main
struct RemoteTVApp: App {
    @State private var brain = BrainController()
    @State private var speech = SpeechService()
    @Environment(\.scenePhase) private var scenePhase

    init() {
        #if RTV_SWIFT_SOCKETS
        SwiftRawSocketFactory.install()   // gadget TLS with SPKI pin on Network.framework
        #endif
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environment(brain)
                .environment(speech)
                .task { await brain.startIfConfigured() }
        }
        .onChange(of: scenePhase) { _, phase in
            switch phase {
            case .active:
                Task { await brain.startIfConfigured() }
            case .inactive, .background:
                speech.cancel()
                brain.sceneBecameInactive()
            @unknown default:
                break
            }
        }
    }
}
