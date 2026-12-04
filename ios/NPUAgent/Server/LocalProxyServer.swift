import Foundation
import Darwin

/// Loopback TCP proxy on :18181. It forwards `/v1/*` and `/health` byte-for-byte
/// to llama-server on :18182, so SSE chunks are never buffered and client abort
/// (the WebUI "Stop" button) propagates to the engine immediately.
/// `/recover` is handled locally: restart the engine and reload the last model.
final class LocalProxyServer {
    private let port: UInt16
    private let upstreamPort: UInt16
    private let apiToken: String
    private var listenFD: Int32 = -1
    private var source: DispatchSourceRead?
    private let acceptQueue = DispatchQueue(label: "npuagent.api.accept")

    init(port: UInt16 = 18181, upstreamPort: UInt16 = 18182, apiToken: String) {
        self.port = port
        self.upstreamPort = upstreamPort
        self.apiToken = apiToken
    }

    func start() throws {
        signal(SIGPIPE, SIG_IGN)
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { throw NSError(domain: "LocalProxyServer", code: 1, userInfo: [NSLocalizedDescriptionKey: "socket failed"]) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = in_port_t(port.bigEndian)
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let bound = withUnsafePointer(to: &addr) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        guard bound == 0 else { close(fd); throw NSError(domain: "LocalProxyServer", code: 2, userInfo: [NSLocalizedDescriptionKey: "bind :\(port) failed (errno \(errno))"]) }
        guard listen(fd, 64) == 0 else { close(fd); throw NSError(domain: "LocalProxyServer", code: 3, userInfo: [NSLocalizedDescriptionKey: "listen failed"]) }
        listenFD = fd
        let src = DispatchSource.makeReadSource(fileDescriptor: fd, queue: acceptQueue)
        src.setEventHandler { [weak self] in self?.acceptConnections() }
        src.setCancelHandler { [weak self] in
            if let fd = self?.listenFD, fd >= 0 { close(fd) }
            self?.listenFD = -1
        }
        source = src
        src.resume()
    }

    func stop() {
        source?.cancel()
        source = nil
    }

    private func acceptConnections() {
        while listenFD >= 0 {
            let client = accept(listenFD, nil, nil)
            if client < 0 { return }
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                guard let self else { close(client); return }
                self.handle(client)
            }
        }
    }

    private func handle(_ client: Int32) {
        guard let request = readRawRequest(client) else { close(client); return }
        if request.path == "/recover" {
            handleRecover(client, request)
            close(client)
            return
        }
        guard let upstream = connectUpstream() else {
            let body = Data("{\"error\":{\"message\":\"inference engine unavailable\",\"type\":\"server_error\"}}".utf8)
            var header = "HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json; charset=utf-8\r\n"
            header += "Content-Length: \(body.count)\r\nConnection: close\r\n\r\n"
            _ = LocalHTTPServer.sendAll(client, Data(header.utf8))
            _ = LocalHTTPServer.sendAll(client, body)
            close(client)
            return
        }
        guard LocalHTTPServer.sendAll(upstream, request.raw) else {
            close(upstream); close(client); return
        }
        pump(from: client, to: upstream)
        pump(from: upstream, to: client)
    }

    // MARK: - recover

    private func handleRecover(_ client: Int32, _ request: RawRequest) {
        guard request.headers["x-local-llm-token"] == apiToken else {
            let body = Data("{\"ok\":false,\"error\":\"Unauthorized\"}".utf8)
            var header = "HTTP/1.1 401 Unauthorized\r\nContent-Type: application/json; charset=utf-8\r\n"
            header += "Content-Length: \(body.count)\r\nConnection: close\r\n\r\n"
            _ = LocalHTTPServer.sendAll(client, Data(header.utf8))
            _ = LocalHTTPServer.sendAll(client, body)
            return
        }
        let ok = LlamaEngine.shared.recover()
        let body = Data((ok ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"engine recovery failed\"}").utf8)
        var header = "HTTP/1.1 \(ok ? 200 : 503) \(ok ? "OK" : "Service Unavailable")\r\n"
        header += "Content-Type: application/json; charset=utf-8\r\nContent-Length: \(body.count)\r\n"
        header += "Connection: close\r\n\r\n"
        _ = LocalHTTPServer.sendAll(client, Data(header.utf8))
        _ = LocalHTTPServer.sendAll(client, body)
    }

    // MARK: - socket helpers

    private struct RawRequest {
        let raw: Data
        let path: String
        let headers: [String: String]
    }

    private func readRawRequest(_ fd: Int32) -> RawRequest? {
        var buffer = Data()
        let terminator = Data("\r\n\r\n".utf8)
        let deadline = Date().addingTimeInterval(20)
        while buffer.range(of: terminator) == nil, Date() < deadline {
            var bytes = [UInt8](repeating: 0, count: 16 * 1024)
            let n = bytes.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
            if n <= 0 { return nil }
            buffer.append(contentsOf: bytes[..<n])
        }
        guard let end = buffer.range(of: terminator) else { return nil }
        let head = String(data: buffer[..<end.lowerBound], encoding: .utf8) ?? ""
        let lines = head.components(separatedBy: "\r\n")
        guard let first = lines.first else { return nil }
        let path = first.split(separator: " ").dropFirst().first.map(String.init) ?? "/"
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[String(line[..<colon]).lowercased()] = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
        }
        let contentLength = Int(headers["content-length"] ?? "0") ?? 0
        while buffer.count < end.upperBound + contentLength {
            var bytes = [UInt8](repeating: 0, count: 16 * 1024)
            let n = bytes.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
            if n <= 0 { return nil }
            buffer.append(contentsOf: bytes[..<n])
        }
        return RawRequest(raw: buffer.prefix(end.upperBound + contentLength), path: path, headers: headers)
    }

    private func connectUpstream() -> Int32? {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = in_port_t(upstreamPort.bigEndian)
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let result = withUnsafePointer(to: &addr) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        if result != 0 { close(fd); return nil }
        return fd
    }

    /// One-directional copy. Closing both ends when either side finishes lets
    /// the peer detect EOF, which is how a cancelled fetch stops generation.
    private func pump(from src: Int32, to dst: Int32) {
        DispatchQueue.global(qos: .userInitiated).async {
            var bytes = [UInt8](repeating: 0, count: 64 * 1024)
            while true {
                let n = bytes.withUnsafeMutableBytes { recv(src, $0.baseAddress, $0.count, 0) }
                if n <= 0 { break }
                var sent = 0
                while sent < n {
                    let w = bytes.withUnsafeBytes { send(dst, $0.baseAddress!.advanced(by: sent), n - sent, 0) }
                    if w <= 0 { break }
                    sent += w
                }
                if sent < n { break }
            }
            shutdown(src, SHUT_RDWR)
            shutdown(dst, SHUT_RDWR)
            close(src)
            close(dst)
        }
    }
}
