import Foundation
import SwiftUI
import Darwin

/// Loads and owns the in-process llama-server. iOS cannot fork a persistent
/// engine process like Android's `:llm` service, so the native server runs on a
/// worker thread and the app keeps the last load arguments for `/recover`.
final class LlamaEngine: ObservableObject {
    struct LoadArgs {
        let model: String
        let mmproj: String
        let context: Int
        let modelID: String
    }

    static let shared = LlamaEngine()

    @Published private(set) var loaded = false
    @Published private(set) var status = "本机推理未加载"
    @Published private(set) var progress = 0

    private let defaults = UserDefaults.standard
    private let workQueue = DispatchQueue(label: "npuagent.engine", qos: .userInitiated)
    private let enginePort = Int(AppPorts.engine)
    private var lastLoad: LoadArgs?
    private var watchdog: DispatchSourceTimer?
    private var isRecovering = false

    /// llama-server writes diagnostics to stdout/stderr; persist them in the
    /// app container so GPU-load failures can be inspected after the fact.
    private static let logRedirect: Void = {
        let path = AppPaths.documents.appendingPathComponent("llama-engine.log").path
        _ = freopen(path, "a", stdout)
        _ = freopen(path, "a", stderr)
    }()

    init() {
        if defaults.bool(forKey: "engine_loaded"),
           let model = defaults.string(forKey: "engine_model_path"), !model.isEmpty {
            lastLoad = LoadArgs(model: model,
                                mmproj: defaults.string(forKey: "engine_mmproj_path") ?? "",
                                context: defaults.integer(forKey: "engine_context"),
                                modelID: defaults.string(forKey: "engine_model_id") ?? "local/model")
        }
    }

    /// Re-read the persisted load arguments from UserDefaults. Called after the
    /// file importer adopts a model at a new path (e.g. after an app update
    /// changes the container UUID), so the watchdog recovers from the current
    /// GGUF instead of a stale path from the old container.
    func refreshLoadArgsFromDefaults() {
        guard defaults.bool(forKey: "engine_loaded"),
              let model = defaults.string(forKey: "model_path"), !model.isEmpty,
              FileManager.default.fileExists(atPath: model) else { return }
        lastLoad = LoadArgs(model: model,
                            mmproj: defaults.string(forKey: "mmproj_path") ?? "",
                            context: contextSize,
                            modelID: defaults.string(forKey: "model_id") ?? "local/model")
        // Keep the mirror keys in sync so a fresh process also sees this path.
        defaults.set(model, forKey: "engine_model_path")
        defaults.set(lastLoad?.mmproj ?? "", forKey: "engine_mmproj_path")
        defaults.set(lastLoad?.context ?? 8192, forKey: "engine_context")
        defaults.set(lastLoad?.modelID ?? "local/model", forKey: "engine_model_id")
    }

    var contextSize: Int {
        get {
            let value = defaults.integer(forKey: "context_size")
            // 8K is the safe default on 6 GB iPhones: larger contexts made the
            // Metal KV cache push the app into Jetsam / std::bad_alloc during
            // long prompts. Users can still opt into a larger value in settings.
            return (4_096...32_768).contains(value) ? value : 8_192
        }
        set { defaults.set(newValue, forKey: "context_size") }
    }

    /// Start the native server and wait for /health. Completion runs on the main queue.
    func load(model: String, mmproj: String, context: Int, modelID: String,
              completion: @escaping (Result<Void, NSError>) -> Void) {
        workQueue.async {
            _ = Self.logRedirect
            print("[NPUAgent] load model=\(model) mmproj=\(mmproj) ctx=\(context) id=\(modelID)")
            self.stopInternal()
            let args = LoadArgs(model: model, mmproj: mmproj, context: context, modelID: modelID)
            guard LlamaEngineBridge.start(withModel: model, mmproj: mmproj, contextSize: context,
                                                   modelId: modelID, port: self.enginePort) else {
                DispatchQueue.main.async { completion(.failure(NSError(domain: "LlamaEngine", code: 1, userInfo: [NSLocalizedDescriptionKey: "llama-server 启动参数无效或引擎已在运行"]))) }
                return
            }
            let deadline = Date().addingTimeInterval(15 * 60)
            var lastReport = -1
            while Date() < deadline {
                if !LlamaEngineBridge.isRunning() {
                    let code = LlamaEngineBridge.exitCode()
                    print("[NPUAgent] engine exited early, code=\(code)")
                    self.stopInternal()
                    DispatchQueue.main.async {
                        completion(.failure(NSError(domain: "LlamaEngine", code: 3,
                            userInfo: [NSLocalizedDescriptionKey: "推理引擎提前退出（代码 \(code)），请查看 llama-engine.log"])))
                    }
                    return
                }
                if self.healthCode() == 200 {
                    self.lastLoad = args
                    self.persist(args)
                    print("[NPUAgent] engine ready")
                    DispatchQueue.main.async {
                        self.loaded = true
                        self.progress = 100
                        self.status = "模型已就绪 · 上下文 \(context / 1024)K · Metal GPU"
                        completion(.success(()))
                    }
                    return
                }
                let elapsed = Int(Date().timeIntervalSince(deadline.addingTimeInterval(-15 * 60)))
                if elapsed / 3 != lastReport {
                    lastReport = elapsed / 3
                    let pct = min(95, elapsed * 2)
                    DispatchQueue.main.async {
                        self.progress = pct
                        self.status = "加载模型 \(pct)% · 已用 \(elapsed / 60)分\(elapsed % 60)秒"
                    }
                }
                Thread.sleep(forTimeInterval: 0.3)
            }
            self.stopInternal()
            DispatchQueue.main.async { completion(.failure(NSError(domain: "LlamaEngine", code: 2, userInfo: [NSLocalizedDescriptionKey: "模型加载超过 15 分钟，请检查 GGUF/mmproj 文件"]))) }
        }
    }

    func stop() {
        workQueue.async { self.stopInternal() }
    }

    /// Synchronous variant for app termination: Metal contexts must be released
    /// before C++ static destructors run, otherwise exiting can abort in
    /// ggml_metal_rsets_free.
    func stopAndWait(timeout: TimeInterval = 40) {
        let done = DispatchSemaphore(value: 0)
        workQueue.async {
            self.stopInternal()
            done.signal()
        }
        _ = done.wait(timeout: .now() + timeout)
    }

    func recover() -> Bool {
        guard let args = lastLoad else { return false }
        let semaphore = DispatchSemaphore(value: 0)
        var ok = false
        load(model: args.model, mmproj: args.mmproj, context: args.context, modelID: args.modelID) { result in
            ok = if case .success = result { true } else { false }
            semaphore.signal()
        }
        _ = semaphore.wait(timeout: .now() + 16 * 60)
        return ok
    }

    /// True when the native server is alive and answering /health. The @Published
    /// flag can briefly lag behind during concurrent load requests, so API
    /// consumers should use this instead of trusting the flag alone.
    var isReady: Bool {
        LlamaEngineBridge.isRunning() && healthCode() == 200
    }

    /// Watch for an unexpected engine exit (e.g. a native assert that our
    /// build-time patches failed to contain) and reload from the last known
    /// good arguments, so a single inference crash does not leave the app
    /// permanently showing "Local LLM 未连接".
    func startWatchdog() {
        guard watchdog == nil else { return }
        let timer = DispatchSource.makeTimerSource(queue: workQueue)
        timer.schedule(deadline: .now() + 10, repeating: 10)
        timer.setEventHandler { [weak self] in
            guard let self, let args = self.lastLoad, !self.isRecovering else { return }
            guard !LlamaEngineBridge.isRunning() else { return }
            print("[NPUAgent] watchdog: engine not running, auto-recovering")
            self.isRecovering = true
            self.load(model: args.model, mmproj: args.mmproj, context: args.context, modelID: args.modelID) { result in
                self.isRecovering = false
                if case .failure(let error) = result {
                    print("[NPUAgent] watchdog: recover failed: \(error.localizedDescription)")
                }
            }
        }
        watchdog = timer
        timer.resume()
    }

    func stopWatchdog() {
        watchdog?.cancel()
        watchdog = nil
    }

    func healthCode() -> Int {
        guard let url = URL(string: "http://127.0.0.1:\(enginePort)/health") else { return -1 }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 2)
        request.httpMethod = "GET"
        let semaphore = DispatchSemaphore(value: 0)
        var code = -1
        URLSession.shared.dataTask(with: request) { _, response, _ in
            code = (response as? HTTPURLResponse)?.statusCode ?? -1
            semaphore.signal()
        }.resume()
        _ = semaphore.wait(timeout: .now() + 2.5)
        return code
    }

    // MARK: - internal

    private func stopInternal() {
        LlamaEngineBridge.stop()
        defaults.set(false, forKey: "engine_loaded")
        DispatchQueue.main.async {
            self.loaded = false
            self.progress = 0
            self.status = "本机模型已停止"
        }
    }

    private func persist(_ args: LoadArgs) {
        defaults.set(true, forKey: "engine_loaded")
        defaults.set(args.model, forKey: "engine_model_path")
        defaults.set(args.mmproj, forKey: "engine_mmproj_path")
        defaults.set(args.context, forKey: "engine_context")
        defaults.set(args.modelID, forKey: "engine_model_id")
    }
}
