import AppKit
import SwiftUI
import UniformTypeIdentifiers
import WebKit

/// macOS counterpart of the iOS WebView. The WebUI is served by the in-process
/// loopback server, so the only platform-specific pieces are the native file
/// panels and image downsampling.
struct MacWebView: NSViewRepresentable {
    @ObservedObject var model: WebViewModel

    func makeCoordinator() -> Coordinator { Coordinator(model: model) }

    func makeNSView(context: Context) -> WKWebView {
        let configuration = WKWebViewConfiguration()
        let token = model.token
        let bridge = """
        window.__LOCAL_LLM_API_TOKEN = "\(token)";
        window.LocalLLMNative = {
          getApiToken: function() { return "\(token)"; },
          setFocusMode: function(collapsed) {
            window.webkit.messageHandlers.localLLM.postMessage({type:"focus", collapsed: !!collapsed});
          },
          pickImage: function() {
            window.webkit.messageHandlers.localLLM.postMessage({type:"pickImage"});
          },
          showSoftKeyboard: function() {}
        };
        true;
        """
        let script = WKUserScript(source: bridge, injectionTime: .atDocumentStart, forMainFrameOnly: false)
        configuration.userContentController.addUserScript(script)
        configuration.userContentController.add(context.coordinator, name: "localLLM")
        configuration.preferences.setValue(true, forKey: "allowFileAccessFromFileURLs")

        let web = WKWebView(frame: .zero, configuration: configuration)
        web.uiDelegate = context.coordinator
        web.navigationDelegate = context.coordinator
        context.coordinator.load(in: web)
        return web
    }

    func updateNSView(_ nsView: WKWebView, context: Context) {}

    final class Coordinator: NSObject, WKScriptMessageHandler, WKNavigationDelegate, WKUIDelegate {
        private weak var model: WebViewModel?
        private weak var imageTarget: WKWebView?
        private var retries = 0
        private let uiURL = URL(string: "http://127.0.0.1:\(AppPorts.ui)/")!

        init(model: WebViewModel) { self.model = model }

        // MARK: - JS bridge

        func userContentController(_ userContentController: WKUserContentController,
                                   didReceive message: WKScriptMessage) {
            guard let body = message.body as? [String: Any] else { return }
            if body["type"] as? String == "pickImage" {
                imageTarget = message.webView
                chooseImage { [weak self] urls in
                    guard let url = urls?.first else { return }
                    self?.processImage(at: url)
                }
                return
            }
            DispatchQueue.main.async { [weak self] in self?.model?.handleBridgeMessage(body) }
        }

        // MARK: - navigation

        func load(in web: WKWebView) { web.load(URLRequest(url: uiURL)) }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            retries = 0
            webView.evaluateJavaScript(
                "(function(){var e=document.getElementById('appVersion');if(e)e.textContent='macOS v0.1.12';return true;})()",
                completionHandler: nil)
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            retry(in: webView, error: error.localizedDescription)
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            retry(in: webView, error: error.localizedDescription)
        }

        private func retry(in web: WKWebView, error: String) {
            guard retries < 5 else { return }
            retries += 1
            NSLog("[NPUAgent] macOS UI load failed (%@); retry #%d", error, retries)
            DispatchQueue.main.asyncAfter(deadline: .now() + Double(retries) * 0.8) { [weak self, weak web] in
                guard let self, let web else { return }
                self.load(in: web)
            }
        }

        func webView(_ webView: WKWebView,
                     decidePolicyFor navigationAction: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            if let url = navigationAction.request.url,
               url.host != "127.0.0.1" && url.host != "localhost" && url.scheme?.hasPrefix("http") == true {
                NSWorkspace.shared.open(url)
                decisionHandler(.cancel)
                return
            }
            decisionHandler(.allow)
        }

        // MARK: - native file panels

        func webView(_ webView: WKWebView,
                     runOpenPanelWith parameters: WKOpenPanelParameters,
                     initiatedByFrame frame: WKFrameInfo,
                     completionHandler: @escaping ([URL]?) -> Void) {
            let panel = NSOpenPanel()
            panel.canChooseFiles = true
            panel.canChooseDirectories = false
            panel.allowsMultipleSelection = parameters.allowsMultipleSelection
            panel.allowedContentTypes = [.image]
            panel.begin { response in
                completionHandler(response == .OK ? panel.urls : nil)
            }
        }

        private func chooseImage(_ completion: @escaping ([URL]?) -> Void) {
            let panel = NSOpenPanel()
            panel.canChooseFiles = true
            panel.canChooseDirectories = false
            panel.allowsMultipleSelection = false
            panel.allowedContentTypes = [.image]
            panel.begin { response in
                completion(response == .OK ? panel.urls : nil)
            }
        }

        /// Same 768px JPEG data URI format the WebUI produces from its own
        /// `<input type="file">` path.
        private func processImage(at url: URL) {
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                guard let data = try? Data(contentsOf: url),
                      let image = NSImage(data: data) else { return }
                let longest = max(image.size.width, image.size.height)
                guard longest > 0 else { return }
                let scale = min(1, 768 / longest)
                let size = NSSize(width: image.size.width * scale, height: image.size.height * scale)
                let resized = NSImage(size: size)
                resized.lockFocus()
                image.draw(in: NSRect(origin: .zero, size: size),
                           from: NSRect(origin: .zero, size: image.size),
                           operation: .sourceOver, fraction: 1)
                resized.unlockFocus()
                guard let tiff = resized.tiffRepresentation,
                      let bitmap = NSBitmapImageRep(data: tiff),
                      let jpeg = bitmap.representation(using: .jpeg, properties: [.compressionFactor: 0.85]) else { return }
                let uri = "data:image/jpeg;base64," + jpeg.base64EncodedString()
                let arrayJSON = (try? JSONSerialization.data(withJSONObject: [uri])) ?? Data("[]".utf8)
                let quoted = String(data: arrayJSON, encoding: .utf8) ?? "[]"
                let literal = String(quoted.dropFirst().dropLast())
                let script = "window.acceptNativeImageDataUri(\(literal)); true;"
                DispatchQueue.main.async { [weak self] in
                    self?.imageTarget?.evaluateJavaScript(script, completionHandler: nil)
                }
            }
        }
    }
}
