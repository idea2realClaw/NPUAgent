import Foundation

/// Routes served on :18690 — the same surface the Android app exposes to its
/// bundled WebView: static UI, runtime config, memory, skills, chat storage,
/// tool execution and RAG helpers.
final class UIRouter {
    private let apiToken: String
    private let memory = MemoryStore()
    private let skills = SkillStore()
    private let chats = ChatStore()
    private let tools = LocalTools()
    private let defaults = UserDefaults.standard

    init(apiToken: String) { self.apiToken = apiToken }

    func handle(_ request: HTTPRequest) -> HTTPResponse {
        let path = request.path
        if (path.hasPrefix("/api/") || path == "/recover") && !authorized(request) {
            return .json(["ok": false, "error": "Unauthorized local API request"], status: 401)
        }
        switch (path, request.method) {
        case ("/", "GET"), ("/index.html", "GET"):
            return asset("index", "html", contentType: "text/html; charset=utf-8")
        case ("/config.json", "GET"):
            return config()
        case ("/memory/soul", "GET"):
            return .text(memory.soul())
        case ("/memory/memory", "GET"):
            return .text(memory.memory())
        case ("/skills", "GET"):
            return .text(skills.allText())
        case ("/api/chat/save", "POST"):
            guard let object = jsonObject(request.body) else { return badRequest() }
            return .json(["ok": true, "result": chats.save(object)])
        case ("/api/chat/list", "GET"):
            return .json(["ok": true, "result": chats.list()])
        case ("/api/chat/get", "GET"):
            let id = request.query["id"] ?? ""
            return .json(["ok": true, "result": chats.get(id).map { $0 as Any } ?? NSNull()])
        case ("/api/memory/worklog", "POST"):
            guard let object = jsonObject(request.body) else { return badRequest() }
            memory.appendWorklog(role: object["role"] as? String ?? "user",
                                 content: object["content"] as? String ?? "")
            return .json(["ok": true])
        case ("/api/tool", "POST"):
            guard let object = jsonObject(request.body) else { return badRequest() }
            let args = object["arguments"] as? [String: Any] ?? [:]
            let result = tools.execute(name: object["name"] as? String ?? "", args: args)
            return .json(["ok": true, "result": result])
        case ("/api/rag/warmup", "GET"):
            let history = defaults.string(forKey: "history_db_path").map { FileManager.default.fileExists(atPath: $0) } ?? false
            let biography = defaults.string(forKey: "biography_db_path").map { FileManager.default.fileExists(atPath: $0) } ?? false
            return .json(["ok": true, "rag": (history || biography) ? "ready" : "disabled", "backend": "ios-sqlite-keyword"])
        case ("/api/rag/search", "GET"):
            let query = request.query["q"] ?? ""
            let count = Int(request.query["k"] ?? "") ?? 5
            let book = request.query["book"] ?? ""
            let corpus = request.query["corpus"] ?? "history"
            let result = tools.searchCorpus(query: query, count: count, book: book, corpus: corpus)
            return .text(result)
        case ("/api/image", "GET"):
            return image(name: request.query["name"] ?? "")
        default:
            return .text("Not found", status: 404)
        }
    }

    private func config() -> HTTPResponse {
        let modelPath = defaults.string(forKey: "model_path") ?? ""
        let modelID = defaults.string(forKey: "model_id") ?? ""
        let context = defaults.integer(forKey: "context_size")
        let file = (modelPath as NSString).lastPathComponent
        return .json([
            "model": modelID,
            "api": "http://127.0.0.1:18181",
            "nctx": context > 0 ? context : 16_384,
            "vit_compute": "",
            "model_file": file,
            "runtime": "llama.cpp-ios-metal",
        ])
    }

    private func authorized(_ request: HTTPRequest) -> Bool {
        request.headers["x-local-llm-token"] == apiToken
    }

    private func asset(_ name: String, _ ext: String, contentType: String) -> HTTPResponse {
        guard let url = Bundle.main.url(forResource: name, withExtension: ext),
              let data = try? Data(contentsOf: url) else {
            return .text("Asset not found", status: 404)
        }
        var response = HTTPResponse(status: 200, reason: "OK", contentType: contentType, body: data)
        response.headers["Cache-Control"] = "no-store"
        return response
    }

    private func image(name: String) -> HTTPResponse {
        let clean = (name as NSString).lastPathComponent
        guard !clean.isEmpty else { return .text("Image not found", status: 404) }
        let candidates = [
            AppPaths.images.appendingPathComponent(clean),
            AppPaths.documents.appendingPathComponent(clean),
        ]
        for url in candidates {
            guard let data = try? Data(contentsOf: url) else { continue }
            let mime = url.pathExtension.lowercased() == "png" ? "image/png" : "image/jpeg"
            return HTTPResponse(status: 200, reason: "OK", contentType: mime, body: data)
        }
        return .text("Image not found in app workspace", status: 404)
    }

    private func jsonObject(_ text: String) -> [String: Any]? {
        guard let data = text.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return object
    }

    private func badRequest() -> HTTPResponse { .json(["ok": false, "error": "invalid JSON body"], status: 400) }
}
