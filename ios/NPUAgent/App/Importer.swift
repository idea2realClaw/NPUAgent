import Foundation
import SQLite3

/// File-import worker. Deliberately non-isolated so large GGUF copies run off
/// the main actor; UI state is updated by the caller on the main queue.
enum Importer {
    static func copyImportedFile(_ url: URL, kind: WebViewModel.ImportKind) throws -> URL {
        let name = url.lastPathComponent
        let fm = FileManager.default
        let defaults = UserDefaults.standard
        switch kind {
        case .model:
            guard name.lowercased().hasSuffix(".gguf") else { throw error("请选择 GGUF 文件") }
            let stem = (name as NSString).deletingPathExtension
                .replacingOccurrences(of: "[^A-Za-z0-9._-]", with: "-", options: .regularExpression)
            let dir = AppPaths.models.appendingPathComponent("\(stem.prefix(64))-\(Int(Date().timeIntervalSince1970))")
            try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            let destination = dir.appendingPathComponent(AppPaths.safeFileName(name))
            try replaceCopy(url, to: destination)
            defaults.set(destination.path, forKey: "model_path")
            defaults.set(AppPaths.modelID(for: name), forKey: "model_id")
            defaults.removeObject(forKey: "mmproj_path")
            if LlamaEngine.shared.loaded { LlamaEngine.shared.stop() }
            return destination
        case .mmproj:
            guard name.lowercased().hasSuffix(".gguf") else { throw error("请选择 mmproj GGUF 文件") }
            guard let model = defaults.string(forKey: "model_path"), !model.isEmpty else {
                throw error("请先导入 GGUF 主模型")
            }
            let destination = (model as NSString).deletingLastPathComponent
                .appending("/\(AppPaths.safeFileName(name))")
            let target = URL(fileURLWithPath: destination)
            try replaceCopy(url, to: target)
            defaults.set(destination, forKey: "mmproj_path")
            if LlamaEngine.shared.loaded { LlamaEngine.shared.stop() }
            return target
        case .historyDB, .biographyDB:
            guard ["db", "sqlite"].contains(url.pathExtension.lowercased()) else { throw error("请选择 SQLite 数据库") }
            let fileName = kind == .historyDB ? "ershisi.db" : "Biographies.db"
            let destination = AppPaths.data.appendingPathComponent(fileName)
            let temp = destination.appendingPathExtension("importing")
            try replaceCopy(url, to: temp)
            try validateRAGDatabase(temp)
            try fm.removeItemIfExists(destination)
            try fm.moveItem(at: temp, to: destination)
            defaults.set(destination.path, forKey: kind == .historyDB ? "history_db_path" : "biography_db_path")
            return destination
        }
    }

    private static func replaceCopy(_ source: URL, to destination: URL) throws {
        try FileManager.default.removeItemIfExists(destination)
        try FileManager.default.copyItem(at: source, to: destination)
    }

    private static func validateRAGDatabase(_ url: URL) throws {
        var db: OpaquePointer?
        guard sqlite3_open_v2(url.path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK, let handle = db else {
            throw error("数据库无法打开")
        }
        defer { sqlite3_close(handle) }
        var stmt: OpaquePointer?
        let sql = "SELECT name FROM sqlite_master WHERE type='table' AND name IN ('chunks','cfts')"
        guard sqlite3_prepare_v2(handle, sql, -1, &stmt, nil) == SQLITE_OK else { throw error("数据库格式不正确") }
        defer { sqlite3_finalize(stmt) }
        var found = Set<String>()
        while let s = stmt, sqlite3_step(s) == SQLITE_ROW, let ptr = sqlite3_column_text(s, 0) {
            found.insert(String(cString: ptr))
        }
        guard found.contains("chunks") else { throw error("不是 LocalLLMTest 的 RAG 索引") }
    }

    private static func error(_ message: String) -> NSError {
        NSError(domain: "NPUAgent", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }
}
