import Foundation
import SQLite3

/// Tools exposed to the on-device model through `/api/tool`.
/// Scope: the core set aligned with the Android app that does not require an
/// embedded Python runtime (time, calculator, web, workspace files, skills, RAG).
final class LocalTools {
    private let skills = SkillStore()
    private let memory = MemoryStore()
    private let fm = FileManager.default
    private let dateFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd HH:mm:ss z"
        return f
    }()

    func execute(name: String, args: [String: Any]) -> String {
        let normalized = name.trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .replacingOccurrences(of: "[\\s-]+", with: "_", options: .regularExpression)
        do {
            switch normalized {
            case "get_current_time":
                return dateFormatter.string(from: Date())
            case "calculator":
                return try Calculator.evaluate(args["expression"] as? String ?? "")
            case "web_search", "websearch":
                return webSearch(query: args["query"] as? String ?? "", count: args["count"] as? Int ?? 5)
            case "webfetch":
                return try webFetch(url: args["url"] as? String ?? "", maxChars: args["maxChars"] as? Int ?? 12_000)
            case "read":
                return try readFile(path: args["path"] as? String ?? "",
                                    offset: args["offset"] as? Int ?? 1,
                                    limit: args["limit"] as? Int ?? 2000)
            case "write":
                return try writeFile(path: args["path"] as? String ?? "", content: args["content"] as? String ?? "")
            case "edit":
                return try editFile(args)
            case "history_search":
                return searchCorpus(query: args["query"] as? String ?? "",
                                    count: args["k"] as? Int ?? 5,
                                    book: args["book"] as? String ?? "",
                                    corpus: "history")
            case "biography_search":
                return searchCorpus(query: args["query"] as? String ?? "",
                                    count: args["k"] as? Int ?? 5,
                                    book: args["book"] as? String ?? "",
                                    corpus: "biography")
            case "create_skill":
                return try skills.create(name: args["name"] as? String ?? "",
                                         description: args["description"] as? String ?? "",
                                         body: args["body"] as? String ?? "",
                                         tags: args["tags"] as? String ?? "",
                                         match: args["match"] as? String ?? "",
                                         overwrite: args["overwrite"] as? Bool ?? false)
            case "skill_list":
                return skills.list().joined(separator: "\n")
            default:
                return "[tool_error] Unsupported local tool: \(name)"
            }
        } catch {
            return "[tool_error] \(error.localizedDescription)"
        }
    }

    // MARK: - workspace files

    private func resolve(_ path: String) throws -> URL {
        let trimmed = path.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw toolError("path is required") }
        let url: URL
        if trimmed.hasPrefix("/") {
            url = URL(fileURLWithPath: trimmed)
        } else {
            url = AppPaths.documents.appendingPathComponent(trimmed)
        }
        let standardized = url.standardizedFileURL.path
        guard standardized.hasPrefix(AppPaths.documents.path + "/") || standardized == AppPaths.documents.path else {
            throw toolError("path must stay inside the app Documents directory")
        }
        return url
    }

    private func readFile(path: String, offset: Int, limit: Int) throws -> String {
        var url = try resolve(path)
        if (try? url.checkResourceIsReachable()) != true {
            let lower = path.lowercased()
            if lower == "memory/soul.md" { url = AppPaths.memory.appendingPathComponent("Soul.md") }
            else if lower == "memory/memory.md" { url = AppPaths.memory.appendingPathComponent("memory.md") }
        }
        guard let raw = try? String(contentsOf: url, encoding: .utf8) else { throw toolError("file not found: \(path)") }
        let lines = raw.components(separatedBy: .newlines)
        let start = max(0, offset - 1)
        return lines.dropFirst(start).prefix(max(1, min(limit, 2000)))
            .enumerated().map { "\($0.offset + start + 1): \($0.element)" }.joined(separator: "\n")
    }

    private func writeFile(path: String, content: String) throws -> String {
        var url = try resolve(path)
        let lower = path.lowercased()
        if lower == "memory/soul.md" { url = AppPaths.memory.appendingPathComponent("Soul.md") }
        else if lower == "memory/memory.md" { url = AppPaths.memory.appendingPathComponent("memory.md") }
        try? fm.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try content.write(to: url, atomically: true, encoding: .utf8)
        return "Wrote \(path)"
    }

    private func editFile(_ args: [String: Any]) throws -> String {
        let path = args["path"] as? String ?? ""
        let url = try resolve(path)
        guard let raw = try? String(contentsOf: url, encoding: .utf8) else { throw toolError("file not found: \(path)") }
        var text = raw
        var changes = 0
        guard let edits = args["edits"] as? [[String: Any]] else { throw toolError("edits must be an array") }
        for edit in edits {
            let old = edit["oldText"] as? String ?? ""
            let new = edit["newText"] as? String ?? ""
            guard !old.isEmpty else { continue }
            let count = text.components(separatedBy: old).count - 1
            guard count == 1 else { throw toolError("oldText must match exactly once, got \(count)") }
            text = text.replacingOccurrences(of: old, with: new)
            changes += 1
        }
        try text.write(to: url, atomically: true, encoding: .utf8)
        return "Applied \(changes) edit(s) to \(path)"
    }

    // MARK: - web

    private func webSearch(query: String, count: Int) -> String {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return "[tool_error] query is required" }
        let encoded = q.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? q
        let n = max(1, min(count, 10))
        let urls = [
            "https://www.bing.com/search?q=\(encoded)&count=\(n)",
            "https://html.duckduckgo.com/html/?q=\(encoded)",
            "https://www.baidu.com/s?wd=\(encoded)&rn=\(n)",
        ]
        let group = DispatchGroup()
        let lock = NSLock()
        var results: [(title: String, url: String, snippet: String)] = []
        for u in urls {
            group.enter()
            DispatchQueue.global(qos: .utility).async {
                defer { group.leave() }
                guard let result = self.fetchSync(u), !result.isEmpty else { return }
                let found = WebParser.parseSearchHTML(result)
                lock.lock(); results.append(contentsOf: found); lock.unlock()
            }
        }
        group.wait()
        var seen = Set<String>()
        let unique = results.filter { seen.insert($0.url).inserted }
        if unique.isEmpty { return "No web results for: \(q)" }
        let body = unique.prefix(n).enumerated().map { i, r in
            "\(i + 1). \(r.title)\n\(r.url)\n\(r.snippet)"
        }.joined(separator: "\n\n")
        return "Web search results for \(q):\n\n\(body)"
    }

    private func webFetch(url: String, maxChars: Int) throws -> String {
        guard let u = URL(string: url), ["http", "https"].contains(u.scheme?.lowercased() ?? "") else {
            throw toolError("invalid http(s) URL")
        }
        guard let raw = fetchSync(url) else { throw toolError("failed to fetch URL") }
        let text = WebParser.stripTags(raw)
        return String(text.prefix(max(1, maxChars)))
    }

    private func fetchSync(_ url: String) -> String? {
        guard let requestURL = URL(string: url) else { return nil }
        var request = URLRequest(url: requestURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        request.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15", forHTTPHeaderField: "User-Agent")
        let semaphore = DispatchSemaphore(value: 0)
        var result: String?
        URLSession.shared.dataTask(with: request) { data, response, _ in
            defer { semaphore.signal() }
            guard let data = data,
                  let status = (response as? HTTPURLResponse)?.statusCode,
                  (200..<400).contains(status) else { return }
            result = String(data: data, encoding: .utf8)
                ?? String(data: data, encoding: .isoLatin1)
        }.resume()
        _ = semaphore.wait(timeout: .now() + 20)
        return result
    }

    // MARK: - RAG

    func searchCorpus(query: String, count: Int, book: String, corpus: String) -> String {
        let dbName = corpus == "biography" ? "Biographies.db" : "ershisi.db"
        let dbURL = AppPaths.data.appendingPathComponent(dbName)
        guard fm.fileExists(atPath: dbURL.path) else {
            return "[tool_error] \(dbName) not imported. Use the toolbar to import the RAG SQLite index."
        }
        var db: OpaquePointer?
        guard sqlite3_open_v2(dbURL.path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK, let handle = db else {
            return "[tool_error] cannot open \(dbName)"
        }
        defer { sqlite3_close(handle) }

        // LocalLLMTest RAG schema: chunks(id, book, section, text) + fts5(cfts).
        // Older builds selected a non-existent `chunk` column, which produced
        // "no such column: c.chunk". Validate the schema up front so a
        // mismatched index reports a useful error instead of a generic failure.
        var columns: Set<String> = []
        if let stmt = prepare(handle, "PRAGMA table_info(chunks)") {
            defer { sqlite3_finalize(stmt) }
            while sqlite3_step(stmt) == SQLITE_ROW, let ptr = sqlite3_column_text(stmt, 1) {
                columns.insert(String(cString: ptr))
            }
        }
        guard columns.contains("text") else {
            return "[tool_error] \(dbName) schema mismatch: chunks.text missing (columns: \(columns.sorted().joined(separator: ",")))"
        }

        let hasFTS = prepare(handle, "SELECT 1 FROM sqlite_master WHERE type='table' AND name='cfts' LIMIT 1").map { stmt in
            defer { sqlite3_finalize(stmt) }
            return sqlite3_step(stmt) == SQLITE_ROW
        } ?? false

        let terms = query.split(whereSeparator: { $0.isWhitespace }).map(String.init).filter { !$0.isEmpty }
        guard !terms.isEmpty else { return "[tool_error] empty query" }
        func isHan(_ character: Character) -> Bool {
            guard let scalar = character.unicodeScalars.first else { return false }
            return (0x3400...0x9FFF).contains(scalar.value) || (0xF900...0xFAFF).contains(scalar.value)
        }

        // FTS5 unicode61 indexes CJK one character per token. A phrase like
        // "竺可桢" therefore matches nothing, while single-character phrases do.
        // Build the FTS side from single Han characters, and always add a LIKE
        // predicate so multi-character phrases still match contiguous text.
        var ftsTokens: [String] = []
        for term in terms {
            let han = term.filter(isHan)
            let escaped = term.replacingOccurrences(of: "\"", with: "\"\"")
            if han.isEmpty {
                ftsTokens.append("\"\(escaped)\"")
            } else {
                ftsTokens.append(han.map { "\"\($0)\"" }.joined(separator: " AND "))
            }
        }
        let ftsQuery = ftsTokens.map { "(\($0))" }.joined(separator: " AND ")
        let patterns = terms.map { "%\($0)%" } + (book.isEmpty ? [] : ["%\(book)%"])
        let likeWhere = terms.map { _ in "c.text LIKE ?" } + (book.isEmpty ? [] : ["c.book LIKE ?"])
        let limit = max(1, min(count, 10))

        func columnText(_ statement: OpaquePointer, _ index: Int32) -> String {
            guard let ptr = sqlite3_column_text(statement, index) else { return "" }
            return String(cString: ptr)
        }
        func run(_ sql: String, _ bindings: [String]) -> [String] {
            guard let stmt = prepare(handle, sql) else {
                return ["[tool_error] query failed: \(String(cString: sqlite3_errmsg(handle)))"]
            }
            defer { sqlite3_finalize(stmt) }
            for (i, pattern) in bindings.enumerated() {
                sqlite3_bind_text(stmt, Int32(i + 1), pattern, -1, SQLITE_TRANSIENT)
            }
            sqlite3_bind_int(stmt, Int32(bindings.count + 1), Int32(limit))
            var lines: [String] = []
            while sqlite3_step(stmt) == SQLITE_ROW {
                let name = columnText(stmt, 0)
                let section = columnText(stmt, 1)
                let text = columnText(stmt, 2)
                lines.append(section.isEmpty ? "[\(name)] \(text)" : "[\(name) · \(section)] \(text)")
            }
            return lines
        }

        let plainSQL = "SELECT c.book, c.section, c.text FROM chunks c"
            + (likeWhere.isEmpty ? "" : " WHERE " + likeWhere.joined(separator: " AND "))
            + " LIMIT ?"
        if hasFTS {
            let ftsSQL = "SELECT c.book, c.section, c.text FROM chunks c JOIN cfts f ON f.rowid = c.rowid WHERE cfts MATCH ?"
                + (likeWhere.isEmpty ? "" : " AND " + likeWhere.joined(separator: " AND "))
                + " LIMIT ?"
            let hits = run(ftsSQL, [ftsQuery] + patterns)
            if !hits.isEmpty, !hits[0].hasPrefix("[tool_error]") {
                return hits.joined(separator: "\n\n")
            }
        }
        // FTS tokenization can miss mixed-script queries entirely; fall back
        // to a direct scan of chunks.text so Chinese phrases still resolve.
        let hits = run(plainSQL, patterns)
        return hits.isEmpty ? "No results for \(query)" : hits.joined(separator: "\n\n")
    }

    private func prepare(_ handle: OpaquePointer, _ sql: String) -> OpaquePointer? {
        var stmt: OpaquePointer?
        return sqlite3_prepare_v2(handle, sql, -1, &stmt, nil) == SQLITE_OK ? stmt : nil
    }

    private func toolError(_ message: String) -> NSError {
        NSError(domain: "LocalTools", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }
}

// MARK: - calculator

private enum Calculator {
    enum Token {
        case number(Double), op(Character), lparen, rparen
    }

    static func evaluate(_ expression: String) throws -> String {
        let allowed = CharacterSet(charactersIn: "0123456789+-*/%(). ")
        guard expression.unicodeScalars.allSatisfy({ allowed.contains($0) }) else {
            throw NSError(domain: "Calculator", code: 1, userInfo: [NSLocalizedDescriptionKey: "only numbers, spaces, parentheses and + - * / % . are allowed"])
        }
        var tokens: [Token] = []
        var number = ""
        for ch in expression {
            if ch.isNumber || ch == "." {
                number.append(ch)
            } else {
                if !number.isEmpty { tokens.append(.number(Double(number) ?? 0)); number = "" }
                switch ch {
                case "(": tokens.append(.lparen)
                case ")": tokens.append(.rparen)
                default: tokens.append(.op(ch))
                }
            }
        }
        if !number.isEmpty { tokens.append(.number(Double(number) ?? 0)) }
        var index = 0
        func peek() -> Token? { index < tokens.count ? tokens[index] : nil }
        func factor() throws -> Double {
            guard let t = peek() else { throw err() }
            index += 1
            switch t {
            case .number(let v): return v
            case .lparen:
                let v = try sum()
                guard case .rparen? = peek() else { throw err() }
                index += 1
                return v
            default: throw err()
            }
        }
        func product() throws -> Double {
            var value = try factor()
            while let t = peek() {
                if case .op(let op) = t, op == "*" || op == "/" || op == "%" {
                    index += 1
                    let rhs = try factor()
                    switch op {
                    case "*": value *= rhs
                    case "/": value /= rhs
                    default: value = value.truncatingRemainder(dividingBy: rhs)
                    }
                } else { break }
            }
            return value
        }
        func sum() throws -> Double {
            var value = try product()
            while let t = peek() {
                if case .op(let op) = t, op == "+" || op == "-" {
                    index += 1
                    let rhs = try product()
                    value = op == "+" ? value + rhs : value - rhs
                } else { break }
            }
            return value
        }
        let result = try sum()
        guard index == tokens.count else { throw err() }
        if result.isNaN || result.isInfinite { throw err() }
        return result.truncatingRemainder(dividingBy: 1) == 0 ? String(Int(result)) : String(result)
    }

    static func err() -> NSError {
        NSError(domain: "Calculator", code: 2, userInfo: [NSLocalizedDescriptionKey: "invalid expression"])
    }
}

// MARK: - HTML helpers

private enum WebParser {
    static func stripTags(_ html: String) -> String {
        var text = html
        text = text.replacingOccurrences(of: "<script[\\s\\S]*?</script>", with: " ", options: .regularExpression)
        text = text.replacingOccurrences(of: "<style[\\s\\S]*?</style>", with: " ", options: .regularExpression)
        text = text.replacingOccurrences(of: "<[^>]+>", with: " ", options: .regularExpression)
        text = text.replacingOccurrences(of: "&nbsp;", with: " ")
        text = text.replacingOccurrences(of: "&amp;", with: "&")
        text = text.replacingOccurrences(of: "&lt;", with: "<")
        text = text.replacingOccurrences(of: "&gt;", with: ">")
        return text.replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func parseSearchHTML(_ html: String) -> [(title: String, url: String, snippet: String)] {
        var out: [(String, String, String)] = []
        let patterns = [
            "<h2[^>]*>\\s*<a[^>]+href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>[\\s\\S]*?<p[^>]*>([\\s\\S]*?)</p>",
            "class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>[\\s\\S]*?class=\"result__snippet\"[^>]*>([\\s\\S]*?)</a>",
            "<h3[^>]*class=\"t\"[^>]*>\\s*<a[^>]+href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>[\\s\\S]*?<span[^>]*class=\"content-right[\\s\\S]*?>([\\s\\S]*?)</span>",
        ]
        for pattern in patterns {
            guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else { continue }
            let matches = regex.matches(in: html, range: NSRange(html.startIndex..., in: html))
            for match in matches {
                guard match.numberOfRanges >= 4,
                      let u = range(match, 1, in: html),
                      let t = range(match, 2, in: html),
                      let s = range(match, 3, in: html) else { continue }
                out.append((stripTags(String(html[t])), String(html[u]), stripTags(String(html[s]))))
            }
            if !out.isEmpty { break }
        }
        return out
    }

    private static func range(_ match: NSTextCheckingResult, _ index: Int, in text: String) -> Range<String.Index>? {
        let r = match.range(at: index)
        guard r.location != NSNotFound, let swift = Range(r, in: text) else { return nil }
        return swift
    }
}

private let SQLITE_TRANSIENT = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
