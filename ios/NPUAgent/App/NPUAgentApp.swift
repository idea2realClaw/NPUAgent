import SwiftUI

@main
struct NPUAgentApp: App {
    @StateObject private var engine = LlamaEngine.shared

    init() {
        // Bind loopback services before the WebView asks for :18690.
        LocalServices.shared.start()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(engine)
        }
    }
}
