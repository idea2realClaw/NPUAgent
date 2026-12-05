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
        let engineTestRoute = path == "/api/engine/load" || path == "/api/engine/status" || path == "/api/engine/smoke"
        if (path.hasPrefix("/api/") || path == "/recover") && !engineTestRoute && !authorized(request) {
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
        case ("/api/engine/status", "GET"):
            return .json([
                "loaded": LlamaEngine.shared.loaded || LlamaEngine.shared.isReady,
                "status": LlamaEngine.shared.status,
                "running": LlamaEngineBridge.isRunning(),
                "exit_code": LlamaEngineBridge.exitCode(),
            ])
        case ("/api/engine/load", "POST"):
            let engine = LlamaEngine.shared
            let model = defaults.string(forKey: "model_path") ?? ""
            guard FileManager.default.fileExists(atPath: model) else {
                return .json(["ok": false, "error": "no GGUF model configured"], status: 400)
            }
            // Optional ?context=N overrides the persisted context for this load.
            // Backwards compatible: without it the normal stored value is used.
            let requested = Int(request.query["context"] ?? "")
            let context = (4096...32768).contains(requested ?? 0) ? requested! : engine.contextSize
            engine.load(model: model,
                        mmproj: defaults.string(forKey: "mmproj_path") ?? "",
                        context: context,
                        modelID: defaults.string(forKey: "model_id") ?? "local/model") { result in
                let ok = if case .success = result { true } else { false }
                print("[NPUAgent] load api result: \(ok)")
            }
            return .json(["ok": true, "message": "model load started"])
        case ("/api/engine/smoke", "POST"):
            return smoke()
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
        #if os(macOS)
        let runtime = "llama.cpp-macos-metal"
        #else
        let runtime = "llama.cpp-ios-metal"
        #endif
        return .json([
            "model": modelID,
            "api": "http://127.0.0.1:\(AppPorts.api)",
            "nctx": context > 0 ? context : 16_384,
            "vit_compute": "",
            "model_file": file,
            "runtime": runtime,
        ])
    }

    /// End-to-end check: UI server -> loopback proxy -> llama-server (Metal).
    private func smoke() -> HTTPResponse {
        guard LlamaEngine.shared.isReady else {
            return .json(["ok": false, "error": "engine not loaded"], status: 503)
        }
        var request = URLRequest(url: URL(string: "http://127.0.0.1:\(AppPorts.api)/v1/chat/completions")!)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(LocalServices.shared.apiToken, forHTTPHeaderField: "X-Local-LLM-Token")
        request.timeoutInterval = 180
        let payload: [String: Any] = [
            "model": defaults.string(forKey: "model_id") ?? "local/model",
            "messages": [["role": "user", "content": "请只回复 OK"]],
            "temperature": 0,
            "max_tokens": 16,
            "stream": false,
            "enable_thinking": false,
        ]
        request.httpBody = try? JSONSerialization.data(withJSONObject: payload)

        let semaphore = DispatchSemaphore(value: 0)
        var data: Data?
        var status = -1
        var requestError: Error?
        URLSession.shared.dataTask(with: request) { body, response, error in
            data = body
            status = (response as? HTTPURLResponse)?.statusCode ?? -1
            requestError = error
            semaphore.signal()
        }.resume()
        _ = semaphore.wait(timeout: .now() + 181)

        let body = String(data: data ?? Data(), encoding: .utf8) ?? ""
        return .json([
            "ok": status == 200,
            "http": status,
            "error": requestError?.localizedDescription ?? "",
            "body": String(body.prefix(2000)),
        ], status: status == 200 ? 200 : 502)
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
