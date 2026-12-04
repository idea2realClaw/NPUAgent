import SwiftUI
import UIKit

@main
struct NPUAgentApp: App {
    @StateObject private var engine = LlamaEngine.shared

    init() {
        // Bind loopback services before the WebView asks for :18690.
        LocalServices.shared.start()
        // Keep the display awake while NPUAgent is active: long on-device
        // Metal inference runs must not be interrupted by iOS Auto-Lock.
        // UIKit stops applying this flag once the app leaves the foreground.
        UIApplication.shared.isIdleTimerDisabled = true
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(engine)
                .onAppear { UIApplication.shared.isIdleTimerDisabled = true }
        }
    }
}
