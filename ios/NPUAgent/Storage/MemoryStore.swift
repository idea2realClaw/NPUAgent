import Foundation

/// Long-term memory: Soul.md + memory.md are injected every turn; work logs are
/// appended by the WebUI after each exchange. Files live in the App sandbox and
/// are seeded from bundled templates on first launch.
final class MemoryStore {
    private let soulURL = AppPaths.memory.appendingPathComponent("Soul.md")
    private let memoryURL = AppPaths.memory.appendingPathComponent("memory.md")
    private let dateFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd"
        f.locale = Locale(identifier: "en_US_POSIX")
        return f
    }()

    init() {
        AppPaths.bootstrapTemplate(resource: "Soul", destination: soulURL)
        AppPaths.bootstrapTemplate(resource: "memory", destination: memoryURL)
    }

    func soul() -> String { read(soulURL) }
    func memory() -> String { read(memoryURL) }

    func write(_ kind: String, content: String) throws {
        let url = kind.lowercased() == "soul" ? soulURL : memoryURL
        try content.write(to: url, atomically: true, encoding: .utf8)
    }

    func appendWorklog(role: String, content: String) {
        let day = dateFormatter.string(from: Date())
        let url = AppPaths.worklog.appendingPathComponent("\(day).md")
        let stamp = ISO8601DateFormatter().string(from: Date())
        let entry = "\n\n## \(stamp) · \(role)\n\n\(String(content.prefix(4000)))\n"
        if let existing = try? String(contentsOf: url, encoding: .utf8) {
            try? (existing + entry).write(to: url, atomically: true, encoding: .utf8)
        } else {
            try? ("# Worklog \(day)" + entry).write(to: url, atomically: true, encoding: .utf8)
        }
    }

    func worklog(day: String) -> String { read(AppPaths.worklog.appendingPathComponent("\(day).md")) }

    private func read(_ url: URL) -> String {
        (try? String(contentsOf: url, encoding: .utf8))?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    }
}
