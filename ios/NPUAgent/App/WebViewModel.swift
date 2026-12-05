import Foundation
import SwiftUI
import SQLite3
import Darwin

@MainActor
final class WebViewModel: ObservableObject {
    enum ImportKind: String, CaseIterable {
        case model, mmproj, historyDB, biographyDB
    }

    @Published var status: String = "准备本机推理服务…"
    @Published var availableMemory: String = "--.- GB"
    @Published var focusMode = false
    @Published var importing = false
    @Published var importKind: ImportKind = .model
    @Published var showingImporter = false
    @Published var showingError = false
    @Published var errorMessage = ""

    let token: String
    private let defaults = UserDefaults.standard
    private let engine = LlamaEngine.shared

    init() {
        token = LocalServices.shared.apiToken
        LocalServices.shared.start()
        adoptPreinstalledModelIfNeeded()
        // adoptPreinstalledModelIfNeeded may have re-pointed model_path to a
        // new container after an app update; refresh the engine's recovery
        // args so the watchdog does not keep retrying the stale old path.
        engine.refreshLoadArgsFromDefaults()
        refreshModelInfo()
    }

    /// Pick up GGUF files placed directly into the app's Documents/models tree
    /// (e.g. copied over USB with devicectl), so the user does not need to
    /// re-import multi-gigabyte files through the file picker.
    private func adoptPreinstalledModelIfNeeded() {
        let fm = FileManager.default
        var configChanged = false

        let candidates = (try? fm.contentsOfDirectory(at: AppPaths.models,
                                                      includingPropertiesForKeys: nil)) ?? []
        let nested = candidates.flatMap { url -> [URL] in
            guard url.hasDirectoryPath,
                  let children = try? fm.contentsOfDirectory(at: url, includingPropertiesForKeys: nil) else { return [] }
            return children
        }
        let all = candidates + nested

        var modelURL: URL?
        if let path = defaults.string(forKey: "model_path"),
           !path.isEmpty, fm.fileExists(atPath: path) {
            modelURL = URL(fileURLWithPath: path)
        } else {
            modelURL = all.first { $0.pathExtension.lowercased() == "gguf" && !$0.lastPathComponent.lowercased().contains("mmproj") }
            if let modelURL {
                defaults.set(modelURL.path, forKey: "model_path")
                defaults.set(AppPaths.modelID(for: modelURL.lastPathComponent), forKey: "model_id")
                configChanged = true
            }
        }

        guard let model = modelURL else { return }
        let siblingDir = model.deletingLastPathComponent()
        let siblings = (try? fm.contentsOfDirectory(at: siblingDir, includingPropertiesForKeys: nil)) ?? []
        var mmprojURL: URL?
        if let mmproj = siblings.first(where: {
            $0.pathExtension.lowercased() == "gguf" && $0.lastPathComponent.lowercased().contains("mmproj")
        }) {
            mmprojURL = mmproj
            if defaults.string(forKey: "mmproj_path") != mmproj.path {
                defaults.set(mmproj.path, forKey: "mmproj_path")
                configChanged = true
            }
        }

        // An app update replaces the container UUID, so persisted model paths
        // point into the old, now-deleted container. When adopt re-points the
        // model to a real file, keep the "user had a model loaded" intent and
        // reload the engine from the fresh path. Otherwise the watchdog keeps
        // retrying the stale path forever and the app never reconnects.
        if configChanged {
            let hadModelLoaded = defaults.bool(forKey: "engine_loaded")
            if hadModelLoaded {
                defaults.set(true, forKey: "engine_loaded")
                let modelID = defaults.string(forKey: "model_id") ?? "local/model"
                engine.load(model: model.path, mmproj: mmprojURL?.path ?? "",
                            context: engine.contextSize, modelID: modelID) { _ in }
            } else {
                defaults.set(false, forKey: "engine_loaded")
            }
        }
    }

    var modelInfo: String {
        let model = defaults.string(forKey: "model_path").map { (($0 as NSString).lastPathComponent) }
        let mmproj = defaults.string(forKey: "mmproj_path").map { (($0 as NSString).lastPathComponent) }
        let main = model.map { "GGUF：\($0)" } ?? "尚未导入 GGUF 模型"
        return main + (mmproj.map { " · mmproj：\($0)" } ?? " · 未导入视觉投影文件")
    }

    var contextLabel: String { "上下文 \(engine.contextSize / 1024)K" }

    var loadButtonTitle: String { engine.loaded ? "停止模型" : "加载模型" }

    // MARK: - JS bridge

    func handleBridgeMessage(_ body: [String: Any]) {
        guard let type = body["type"] as? String else { return }
        if type == "focus" {
            focusMode = body["collapsed"] as? Bool ?? false
        }
    }

    // MARK: - toolbar actions

    func choose(_ kind: ImportKind) {
        importKind = kind
        showingImporter = true
    }

    func importFile(at url: URL, kind: ImportKind) {
        importing = true
        status = "正在导入 \(url.lastPathComponent)…"
        DispatchQueue.global(qos: .userInitiated).async {
            // security-scoped URL 必须在整个复制周期内保持访问权限。
            // 之前在主线程用 defer 释放：函数一返回 scope 就失效，后台复制
            // 从「文件」App / 解压 App 选出的大 GGUF 时会报“没有读取权限”。
            let didStart = url.startAccessingSecurityScopedResource()
            defer { if didStart { url.stopAccessingSecurityScopedResource() } }
            do {
                let destination = try Importer.copyImportedFile(url, kind: kind)
                DispatchQueue.main.async {
                    self.importing = false
                    self.refreshModelInfo()
                    self.status = "已导入 \(destination.lastPathComponent)"
                }
            } catch {
                DispatchQueue.main.async {
                    self.importing = false
                    self.presentError("导入失败：\(error.localizedDescription)")
                }
            }
        }
    }

    func toggleModel() {
        if engine.loaded {
            engine.stop()
            status = "本机模型已停止"
        } else {
            loadModel()
        }
    }

    func cycleContext() {
        // 4K/8K are safe on 6 GB iPhones; larger contexts make the Metal KV
        // cache push inference into std::bad_alloc / Jetsam during long prompts.
        let values = [4_096, 8_192, 12_288, 16_384, 32_768]
        let current = engine.contextSize
        let next = values.first { $0 > current } ?? values[0]
        engine.contextSize = next
        status = "上下文已设为 \(next / 1024)K\(engine.loaded ? "，重新加载模型后生效" : "")"
    }

    func refreshModelInfo() { objectWillChange.send() }

    func refreshMemory() {
        #if os(macOS)
        let bytes = Self.macOSAvailableMemory()
        #else
        let bytes = UInt64(os_proc_available_memory())
        #endif
        availableMemory = String(format: "%.1f GB", Double(bytes) / 1_073_741_824.0)
    }

    #if os(macOS)
    private static func macOSAvailableMemory() -> UInt64 {
        var stats = vm_statistics64_data_t()
        var count = mach_msg_type_number_t(
            MemoryLayout<vm_statistics64_data_t>.size / MemoryLayout<integer_t>.size)
        let result = withUnsafeMutablePointer(to: &stats) { pointer in
            pointer.withMemoryRebound(to: integer_t.self, capacity: Int(count)) { raw in
                host_statistics64(mach_host_self(), HOST_VM_INFO64, raw, &count)
            }
        }
        guard result == KERN_SUCCESS else { return 0 }
        let pages = UInt64(stats.free_count) + UInt64(stats.inactive_count)
        return pages * UInt64(vm_page_size)
    }
    #endif

    // MARK: - internals

    private func loadModel() {
        let model = defaults.string(forKey: "model_path") ?? ""
        guard FileManager.default.fileExists(atPath: model) else {
            presentError("请先导入 GGUF 主模型")
            return
        }
        status = "加载模型中…"
        engine.load(model: model,
                    mmproj: defaults.string(forKey: "mmproj_path") ?? "",
                    context: engine.contextSize,
                    modelID: defaults.string(forKey: "model_id") ?? "local/model") { [weak self] result in
            guard let self else { return }
            switch result {
            case .success:
                self.status = "模型已就绪 · \(self.engine.contextSize / 1024)K · Metal GPU"
            case .failure(let error):
                self.presentError(error.localizedDescription)
            }
        }
    }

    private func presentError(_ message: String) {
        errorMessage = message
        showingError = true
        status = message
    }
}

extension FileManager {
    func removeItemIfExists(_ url: URL) throws {
        if fileExists(atPath: url.path) { try removeItem(at: url) }
    }
}
