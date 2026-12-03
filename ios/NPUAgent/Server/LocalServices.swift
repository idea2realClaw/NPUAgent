import Foundation

/// Owns the two loopback servers and the process-scoped API token, mirroring
/// the Android app's :18690 (UI/API) and :18181 (OpenAI proxy) layout.
final class LocalServices {
    static let shared = LocalServices()

    let apiToken: String
    private let uiServer: LocalHTTPServer
    private let proxy: LocalProxyServer
    private var started = false

    private init() {
        let token = UUID().uuidString
        apiToken = token
        uiServer = LocalHTTPServer(port: 18_690) { request in
            UIRouter(apiToken: token).handle(request)
        }
        proxy = LocalProxyServer(port: 18_181, upstreamPort: 18_182, apiToken: token)
    }

    func start() {
        guard !started else { return }
        do {
            try uiServer.start()
            try proxy.start()
            started = true
            NSLog("[NPUAgent] local servers ready: ui=18690 api=18181 engine=18182")
        } catch {
            NSLog("[NPUAgent] failed to start local servers: \(error.localizedDescription)")
        }
    }

    func stop() {
        uiServer.stop()
        proxy.stop()
        started = false
    }
}
