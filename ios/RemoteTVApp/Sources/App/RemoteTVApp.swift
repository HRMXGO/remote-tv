import RemoteTVKit
import SwiftUI
import UIKit
import WidgetKit

@main
struct RemoteTVApp: App {
    @State private var store: RemoteStore
    @State private var speechService = SpeechRecognizerService()
    @Environment(\.scenePhase) private var scenePhase

    init() {
        let reloadControls: @Sendable () -> Void = {
            ControlCenter.shared.reloadControls(ofKind: RemoteTVSharedIdentifiers.controlWidgetKind)
            ControlCenter.shared.reloadControls(ofKind: RemoteTVSharedIdentifiers.lockedControlWidgetKind)
        }
        _store = State(initialValue: RemoteStore(onReloadControls: reloadControls))
    }

    var body: some Scene {
        WindowGroup {
            RootView(store: store, speechService: speechService)
                .task {
                    await store.bootstrapSessionIfReady(deviceName: UIDevice.current.name)
                }
                .onChange(of: scenePhase) { _, newPhase in
                    switch newPhase {
                    case .active:
                        Task {
                            await store.handleSceneDidBecomeActive(deviceName: UIDevice.current.name)
                        }
                    case .inactive, .background:
                        // Plan 4.8: send `up` on backgrounding so no key repeats on a stalled link.
                        Task {
                            await store.handleSceneDidEnterBackground()
                        }
                    @unknown default:
                        break
                    }
                }
        }
    }
}
