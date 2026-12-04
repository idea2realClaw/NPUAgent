import Foundation

/// App-private storage layout. Mirrors the Android app's `files/` tree so imported
/// models, memory and skills keep the same relative names across platforms.
enum AppPaths {
    static let fm = FileManager.default

    static var documents: URL {
        #if os(macOS)
        // macOS has a shared ~/Documents; keep NPUAgent data in its own
        // Application Support folder so it cannot collide with user files.
        let base = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return ensure(base.appendingPathComponent("NPUAgent", isDirectory: true))
        #else
        return fm.urls(for: .documentDirectory, in: .userDomainMask)[0]
        #endif
    }

    static var models: URL { ensure(documents.appendingPathComponent("models", isDirectory: true)) }
    static var data: URL { ensure(documents.appendingPathComponent("data", isDirectory: true)) }
    static var memory: URL { ensure(documents.appendingPathComponent("Memory", isDirectory: true)) }
    static var worklog: URL { ensure(memory.appendingPathComponent("worklog", isDirectory: true)) }
    static var skills: URL { ensure(documents.appendingPathComponent("skills", isDirectory: true)) }
    static var images: URL { ensure(documents.appendingPathComponent("images", isDirectory: true)) }

    static var chatsFile: URL { documents.appendingPathComponent("chats.json") }
    static var engineStatusFile: URL { documents.appendingPathComponent("engine_status.json") }

    @discardableResult
    static func ensure(_ url: URL) -> URL {
        if !fm.fileExists(atPath: url.path) {
            try? fm.createDirectory(at: url, withIntermediateDirectories: true)
        }
        return url
    }

    /// Copy a bundled template into the sandbox once, so the user can edit it later.
    static func bootstrapTemplate(resource: String, destination: URL) {
        guard !fm.fileExists(atPath: destination.path),
              let source = Bundle.main.url(forResource: resource, withExtension: "md") else { return }
        try? fm.copyItem(at: source, to: destination)
    }

    static func safeFileName(_ name: String) -> String {
        let replaced = name.replacingOccurrences(of: "[^A-Za-z0-9._-]", with: "_", options: .regularExpression)
        return replaced.isEmpty ? "import.bin" : replaced
    }

    static func modelID(for fileName: String) -> String {
        let stem = (fileName as NSString).deletingPathExtension.lowercased()
            .replacingOccurrences(of: "[^a-z0-9._-]+", with: "-", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: "-"))
        return "local/\(String(stem.prefix(48)).isEmpty ? "gguf-model" : String(stem.prefix(48)))"
    }
}
