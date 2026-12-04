import Foundation
import Darwin

struct HTTPRequest {
    let method: String
    let path: String
    let query: [String: String]
    let headers: [String: String]
    let body: String
}

struct HTTPResponse {
    var status: Int = 200
    var reason: String = "OK"
    var contentType: String = "application/json; charset=utf-8"
    var headers: [String: String] = [:]
    var body: Data = Data()

    static func text(_ value: String, status: Int = 200, contentType: String = "text/plain; charset=utf-8") -> HTTPResponse {
        HTTPResponse(status: status, reason: reason(for: status), contentType: contentType, body: Data(value.utf8))
    }

    static func json(_ object: Any, status: Int = 200) -> HTTPResponse {
        let data = (try? JSONSerialization.data(withJSONObject: object)) ?? Data("{}".utf8)
        return HTTPResponse(status: status, reason: reason(for: status), contentType: "application/json; charset=utf-8", body: data)
    }

    private static func reason(for status: Int) -> String {
        switch status {
        case 200: return "OK"
        case 201: return "Created"
        case 400: return "Bad Request"
        case 401: return "Unauthorized"
        case 404: return "Not Found"
        case 405: return "Method Not Allowed"
        case 503: return "Service Unavailable"
        default: return "Error"
        }
    }
}

/// Tiny loopback-only HTTP/1.1 server. Each connection is handled on a global
/// queue and closed after one response; SSE streaming is handled separately by
/// `LocalProxyServer`, which forwards raw bytes without buffering.
final class LocalHTTPServer {
    private let port: UInt16
    private let handler: (HTTPRequest) -> HTTPResponse
    private var listenFD: Int32 = -1
    private var source: DispatchSourceRead?
    private let acceptQueue = DispatchQueue(label: "npuagent.http.accept")

    init(port: UInt16, handler: @escaping (HTTPRequest) -> HTTPResponse) {
        self.port = port
        self.handler = handler
    }

    func start() throws {
        signal(SIGPIPE, SIG_IGN)
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { throw NSError(domain: "LocalHTTPServer", code: 1, userInfo: [NSLocalizedDescriptionKey: "socket failed"]) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = in_port_t(port.bigEndian)
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")
        let bindResult = withUnsafePointer(to: &addr) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindResult == 0 else {
            close(fd)
            throw NSError(domain: "LocalHTTPServer", code: 2, userInfo: [NSLocalizedDescriptionKey: "bind :\(port) failed (errno \(errno))"])
        }
        guard listen(fd, 64) == 0 else {
            close(fd)
            throw NSError(domain: "LocalHTTPServer", code: 3, userInfo: [NSLocalizedDescriptionKey: "listen failed"])
        }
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
                self.serve(client)
            }
        }
    }

    private func serve(_ fd: Int32) {
        defer { close(fd) }
        guard let request = readRequest(fd) else { return }
        let response = handler(request)
        writeResponse(fd, response)
    }

    private func readRequest(_ fd: Int32) -> HTTPRequest? {
        var buffer = Data()
        let deadline = Date().addingTimeInterval(20)
        let terminator = Data("\r\n\r\n".utf8)
        while buffer.range(of: terminator) == nil, Date() < deadline {
            guard let chunk = readChunk(fd) else { return nil }
            if chunk.isEmpty { return nil }
            buffer.append(chunk)
        }
        guard let headerEnd = buffer.range(of: terminator) else { return nil }
        let headerData = buffer[..<headerEnd.lowerBound]
        var rest = buffer[headerEnd.upperBound...]
        guard let headerText = String(data: headerData, encoding: .utf8) else { return nil }
        let lines = headerText.components(separatedBy: "\r\n")
        guard let first = lines.first else { return nil }
        let parts = first.split(separator: " ", maxSplits: 2, omittingEmptySubsequences: false)
        guard parts.count >= 2 else { return nil }
        let method = String(parts[0]).uppercased()
        let target = String(parts[1])
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            headers[String(line[..<colon]).lowercased()] = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
        }
        let contentLength = Int(headers["content-length"] ?? "0") ?? 0
        while rest.count < contentLength {
            guard let chunk = readChunk(fd) else { return nil }
            if chunk.isEmpty { return nil }
            rest.append(chunk)
        }
        let bodyData = Data(rest.prefix(contentLength))
        let urlComponents = URLComponents(string: target)
        var query: [String: String] = [:]
        for item in urlComponents?.queryItems ?? [] { query[item.name] = item.value }
        return HTTPRequest(method: method,
                           path: urlComponents?.path ?? target,
                           query: query,
                           headers: headers,
                           body: String(data: bodyData, encoding: .utf8) ?? "")
    }

    private func readChunk(_ fd: Int32) -> Data? {
        var bytes = [UInt8](repeating: 0, count: 32 * 1024)
        let count = bytes.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
        if count < 0 { return nil }
        return Data(bytes[..<count])
    }

    private func writeResponse(_ fd: Int32, _ response: HTTPResponse) {
        var header = "HTTP/1.1 \(response.status) \(response.reason)\r\n"
        header += "Content-Type: \(response.contentType)\r\n"
        header += "Content-Length: \(response.body.count)\r\n"
        header += "Cache-Control: no-store, no-transform\r\n"
        header += "X-Accel-Buffering: no\r\n"
        header += "Connection: close\r\n"
        for (key, value) in response.headers { header += "\(key): \(value)\r\n" }
        header += "\r\n"
        _ = LocalHTTPServer.sendAll(fd, Data(header.utf8))
        _ = LocalHTTPServer.sendAll(fd, response.body)
    }

    static func sendAll(_ fd: Int32, _ data: Data) -> Bool {
        var sent = 0
        while sent < data.count {
            let written = data.withUnsafeBytes { raw in
                send(fd, raw.baseAddress!.advanced(by: sent), data.count - sent, 0)
            }
            if written <= 0 { return false }
            sent += written
        }
        return true
    }
}
