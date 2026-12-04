import Foundation

/// User skills are plain Markdown with YAML-ish frontmatter, same format as the
/// Android app. Built-in skills come from the app bundle and are read-only.
final class SkillStore {
    struct Skill {
        var name: String
        var description: String
        var tags: String
        var match: String
        var body: String
    }

    private let fm = FileManager.default

    /// Returns the iOS environment note plus all built-in and user skill text.
    /// The WebUI injects this into every system prompt.
    func allText() -> String {
        let note = """
        # iOS tool environment
        This app runs fully on-device. The workspace is the app-private Documents directory.
        File paths must be relative to that directory, e.g. `Memory/Soul.md`, `skills/my-skill.md`.
        Inference uses llama.cpp with the Metal GPU backend (no Hexagon HTP, no CPU-only NPU claim).
        GGUF models and mmproj projectors are imported through the app toolbar and loaded on demand.
        web_search and webfetch use the device network; results require an active connection.
        Retrieval, when available, is keyword-based SQLite FTS5 over imported indexes.
        Long-term memory lives in Memory/Soul.md and Memory/memory.md; both are injected every turn.
        Work logs are appended to Memory/worklog/YYYY-MM-DD.md.
        User-created skills live in skills/*.md. Use create_skill to add or update them.
        """
        let parts = [note] + bundledSkills().map(\.raw) + userSkills().map(\.raw)
        return parts.filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            .joined(separator: "\n\n")
    }

    func create(name: String, description: String, body: String, tags: String, match: String, overwrite: Bool) throws -> String {
        let clean = name.lowercased()
            .replacingOccurrences(of: "[^a-z0-9._-]+", with: "-", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: "-"))
        guard !clean.isEmpty else { throw NSError(domain: "SkillStore", code: 1, userInfo: [NSLocalizedDescriptionKey: "skill name is empty"]) }
        let url = AppPaths.skills.appendingPathComponent("\(clean).md")
        if fm.fileExists(atPath: url.path) && !overwrite {
            throw NSError(domain: "SkillStore", code: 2, userInfo: [NSLocalizedDescriptionKey: "skill already exists: \(clean) (set overwrite=true)"])
        }
        let text = """
        ---
        name: \(clean)
        description: \(description)
        tags: \(tags)
        match: \(match)
        ---

        \(body)
        """
        try text.write(to: url, atomically: true, encoding: .utf8)
        return "Created skill \(clean) at skills/\(clean).md"
    }

    func list() -> [String] { userSkills().map(\.skill.name) + bundledSkills().map(\.skill.name) }

    // MARK: - parsing

    private func bundledSkills() -> [(skill: Skill, raw: String)] {
        let names = ["history24-search", "Biographies-search", "create-skill"]
        return names.compactMap { name in
            guard let url = Bundle.main.url(forResource: name, withExtension: "md"),
                  let raw = try? String(contentsOf: url, encoding: .utf8) else { return nil }
            return (parse(raw), raw)
        }
    }

    private func userSkills() -> [(skill: Skill, raw: String)] {
        guard let files = try? fm.contentsOfDirectory(at: AppPaths.skills, includingPropertiesForKeys: nil) else { return [] }
        return files.filter { $0.pathExtension.lowercased() == "md" }
            .compactMap { url in
                guard let raw = try? String(contentsOf: url, encoding: .utf8) else { return nil }
                return (parse(raw), raw)
            }
    }

    private func parse(_ raw: String) -> Skill {
        var name = "", description = "", tags = "", match = ""
        var body = raw
        if raw.hasPrefix("---") {
            // Split the YAML-ish frontmatter without relying on the
            // macOS-13-only String.split(separator:maxSplits:) overload.
            let afterFirst = raw.dropFirst(3)
            if let end = afterFirst.range(of: "---") {
                let front = afterFirst[..<end.lowerBound]
                for line in front.split(separator: "\n") {
                    let kv = Self.splitOnce(String(line), ":")
                    guard kv.count == 2 else { continue }
                    let key = kv[0].trimmingCharacters(in: .whitespaces)
                    let value = kv[1].trimmingCharacters(in: .whitespaces)
                    switch key {
                    case "name": name = value
                    case "description": description = value
                    case "tags": tags = value
                    case "match": match = value
                    default: break
                    }
                }
                body = String(afterFirst[end.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
            }
        }
        return Skill(name: name, description: description, tags: tags, match: match, body: body)
    }

    private static func splitOnce(_ text: String, _ separator: String) -> [String] {
        guard let range = text.range(of: separator) else { return [text] }
        return [String(text[..<range.lowerBound]), String(text[range.upperBound...])]
    }
}
