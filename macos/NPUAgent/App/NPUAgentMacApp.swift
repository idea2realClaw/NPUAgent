import SwiftUI

@main
struct NPUAgentMacApp: App {
    @NSApplicationDelegateAdaptor(MacAppDelegate.self) private var appDelegate
    @StateObject private var engine = LlamaEngine.shared

    init() {
        // Bind the loopback WebUI (:18690) and OpenAI proxy (:18181) before
        // the WebView asks for them.
        LocalServices.shared.start()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(engine)
                .frame(minWidth: 980, minHeight: 700)
        }
        .windowStyle(.titleBar)
        .windowToolbarStyle(.unified)
    }
}
