import AppKit

/// macOS termination runs C++ static destructors after applicationShouldTerminate.
/// Stop the in-process llama-server first so Metal contexts are released while
/// the runtime is still healthy; otherwise exit() can abort in
/// ggml_metal_rsets_free.
final class MacAppDelegate: NSObject, NSApplicationDelegate {
    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        LlamaEngine.shared.stopAndWait()
        LocalServices.shared.stop()
        return .terminateNow
    }
}
