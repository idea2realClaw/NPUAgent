import Foundation

/// Loopback ports used by the in-process WebUI, OpenAI proxy and llama-server.
/// iOS keeps the historical ports; macOS defaults to a second set so it can
/// coexist with the Python/Windows local server already using 18690.
/// Override any of them with UserDefaults keys `ui_port`, `api_port`,
/// `engine_port` if needed.
enum AppPorts {
    static let ui: UInt16 = configured("ui_port", fallback: isMacOS ? 28_690 : 18_690)
    static let api: UInt16 = configured("api_port", fallback: isMacOS ? 28_181 : 18_181)
    static let engine: UInt16 = configured("engine_port", fallback: isMacOS ? 28_182 : 18_182)

    private static let isMacOS: Bool = {
        #if os(macOS)
        return true
        #else
        return false
        #endif
    }()

    private static func configured(_ key: String, fallback: UInt16) -> UInt16 {
        let value = UserDefaults.standard.integer(forKey: key)
        return (1...65_535).contains(value) ? UInt16(value) : fallback
    }
}
