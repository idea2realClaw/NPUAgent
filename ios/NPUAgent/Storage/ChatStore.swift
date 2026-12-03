import Foundation

/// Lightweight JSON-backed chat persistence, matching the `/api/chat/*` endpoints
/// used by the bundled WebUI. Kept intentionally dependency-free on iOS.
final class ChatStore {
    private let url = AppPaths.chatsFile
    private let queue = DispatchQueue(label: "com.idea2realSoft.NPUAgent.chats", attributes: .concurrent)
    private var cache: [[String: Any]] = []

    init() { cache = load() }

    func save(_ payload: [String: Any]) -> [String: Any] {
        var record = payload
        let id = (record["id"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? UUID().uuidString
        record["id"] = id
        if record["updatedAt"] == nil { record["updatedAt"] = ISO8601DateFormatter().string(from: Date()) }
        queue.sync(flags: .barrier) {
            if let index = cache.firstIndex(where: { ($0["id"] as? String) == id }) {
                cache[index] = record
            } else {
                cache.insert(record, at: 0)
            }
            if cache.count > 200 { cache = Array(cache.prefix(200)) }
            persist()
        }
        return record
    }

    func list() -> [[String: Any]] {
        queue.sync { cache.map { item in
            var summary = item
            summary.removeValue(forKey: "messages")
            return summary
        } }
    }

    func get(_ id: String) -> [String: Any]? {
        queue.sync { cache.first { ($0["id"] as? String) == id } }
    }

    private func load() -> [[String: Any]] {
        guard let data = try? Data(contentsOf: url),
              let array = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return array
    }

    private func persist() {
        guard let data = try? JSONSerialization.data(withJSONObject: cache, options: [.prettyPrinted]) else { return }
        try? data.write(to: url, options: .atomic)
    }
}
