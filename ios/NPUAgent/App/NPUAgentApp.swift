import SwiftUI
import UIKit

@main
struct NPUAgentApp: App {
    @StateObject private var engine = LlamaEngine.shared
    @Environment(\.scenePhase) private var scenePhase

    init() {
        // Bind loopback services before the WebView asks for :18690.
        LocalServices.shared.start()
        // Keep the display awake while NPUAgent is active: long on-device
        // Metal inference runs must not be interrupted by iOS Auto-Lock.
        UIApplication.shared.isIdleTimerDisabled = true
        // Auto-reload the engine if a native inference fault kills it, so the
        // app recovers instead of staying disconnected until manually restarted.
        engine.startWatchdog()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(engine)
                .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
                .onChange(of: scenePhase) { phase in
                    switch phase {
                    case .active:
                        UIApplication.shared.isIdleTimerDisabled = true
                        BackgroundKeepAlive.shared.stop()
                    case .inactive, .background:
                        // Do not let iOS suspend/jetsam the in-process llama server.
                        BackgroundKeepAlive.shared.start()
                    @unknown default:
                        break
                    }
                }
        }
    }
}
