import SwiftUI
import Combine
import UniformTypeIdentifiers

struct ContentView: View {
    @StateObject private var model = WebViewModel()
    private let timer = Timer.publish(every: 5, on: .main, in: .common).autoconnect()

    var body: some View {
        VStack(spacing: 0) {
            if !model.focusMode { toolbar }
            MacWebView(model: model)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        .background(Color(nsColor: .windowBackgroundColor))
        .fileImporter(
            isPresented: $model.showingImporter,
            allowedContentTypes: [.data],
            allowsMultipleSelection: false
        ) { result in
            switch result {
            case .success(let urls):
                if let url = urls.first { model.importFile(at: url, kind: model.importKind) }
            case .failure(let error):
                model.status = "导入取消：\(error.localizedDescription)"
            }
        }
        .alert("提示", isPresented: $model.showingError) {
            Button("好", role: .cancel) {}
        } message: {
            Text(model.errorMessage)
        }
        .onReceive(timer) { _ in model.refreshMemory() }
        .onAppear { model.refreshMemory() }
    }

    private var toolbar: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Text(model.status)
                    .font(.system(size: 12))
                    .lineLimit(2)
                    .foregroundColor(.primary)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(RoundedRectangle(cornerRadius: 8).fill(Color(nsColor: .controlBackgroundColor)))
                Spacer(minLength: 4)
                Text(model.availableMemory)
                    .font(.system(size: 11, weight: .medium))
                    .foregroundColor(.secondary)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 5)
                    .background(RoundedRectangle(cornerRadius: 8).stroke(Color.gray.opacity(0.35)))
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    toolButton("导入 GGUF") { model.choose(.model) }
                    toolButton("导入 mmproj") { model.choose(.mmproj) }
                    toolButton(model.loadButtonTitle) { model.toggleModel() }
                    toolButton(model.contextLabel) { model.cycleContext() }
                    toolButton("导入二十四史库") { model.choose(.historyDB) }
                    toolButton("导入传记库") { model.choose(.biographyDB) }
                }
            }
            HStack {
                Text(model.modelInfo)
                    .font(.system(size: 10))
                    .foregroundColor(.secondary)
                    .lineLimit(1)
                if model.importing { ProgressView().scaleEffect(0.7) }
            }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(Color(nsColor: .windowBackgroundColor))
    }

    private func toolButton(_ title: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 12))
                .fixedSize()
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(RoundedRectangle(cornerRadius: 7).fill(Color.accentColor.opacity(0.14)))
        }
        .buttonStyle(.plain)
        .disabled(model.importing)
    }
}
