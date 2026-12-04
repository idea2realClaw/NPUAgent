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
        uiServer = LocalHTTPServer(port: AppPorts.ui) { request in
            UIRouter(apiToken: token).handle(request)
        }
        proxy = LocalProxyServer(port: AppPorts.api, upstreamPort: AppPorts.engine, apiToken: token)
    }

    func start() {
        guard !started else { return }
        do {
            try uiServer.start()
            try proxy.start()
            started = true
            NSLog("[NPUAgent] local servers ready: ui=\(AppPorts.ui) api=\(AppPorts.api) engine=\(AppPorts.engine)")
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
