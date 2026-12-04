import SwiftUI
import WebKit
import UniformTypeIdentifiers

struct WebView: UIViewRepresentable {
    @ObservedObject var model: WebViewModel

    func makeCoordinator() -> Coordinator { Coordinator(model: model) }

    func makeUIView(context: Context) -> WKWebView {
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
        web.scrollView.bounces = false
        web.allowsBackForwardNavigationGestures = false
        context.coordinator.load(in: web)
        return web
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    final class Coordinator: NSObject, WKScriptMessageHandler, WKNavigationDelegate, WKUIDelegate, UIDocumentPickerDelegate {
        private weak var model: WebViewModel?
        private weak var imageTarget: WKWebView?
        private var retries = 0
        private var openPanelHandler: (([URL]?) -> Void)?
        private let uiURL = URL(string: "http://127.0.0.1:\(AppPorts.ui)/")!

        init(model: WebViewModel) { self.model = model }

        // MARK: JS bridge

        func userContentController(_ userContentController: WKUserContentController,
                                   didReceive message: WKScriptMessage) {
            guard let body = message.body as? [String: Any] else { return }
            if body["type"] as? String == "pickImage" {
                imageTarget = message.webView
                let picker = UIDocumentPickerViewController(forOpeningContentTypes: [UTType.image], asCopy: true)
                picker.delegate = self
                Self.topViewController?.present(picker, animated: true)
                return
            }
            DispatchQueue.main.async { [weak self] in self?.model?.handleBridgeMessage(body) }
        }

        // MARK: navigation

        func load(in web: WKWebView) { web.load(URLRequest(url: uiURL)) }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            retries = 0
            webView.evaluateJavaScript("(function(){var e=document.getElementById('appVersion');if(e)e.textContent='iOS v0.1.12';return true;})()", completionHandler: nil)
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
            NSLog("[NPUAgent] UI load failed (%@); retry #%d", error, retries)
            DispatchQueue.main.asyncAfter(deadline: .now() + Double(retries) * 0.8) { [weak self, weak web] in
                guard let self, let web else { return }
                self.load(in: web)
            }
        }

        func webView(_ webView: WKWebView,
                     decidePolicyFor navigationAction: WKNavigationAction,
                     decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
            if let url = navigationAction.request.url, url.host != "127.0.0.1" && url.host != "localhost" {
                UIApplication.shared.open(url)
                decisionHandler(.cancel)
                return
            }
            decisionHandler(.allow)
        }

        // MARK: file input (<input type="file"> in the WebUI)

        @available(iOS 18.4, *)
        func webView(_ webView: WKWebView,
                     runOpenPanelWith parameters: WKOpenPanelParameters,
                     initiatedByFrame frame: WKFrameInfo,
                     completionHandler: @escaping ([URL]?) -> Void) {
            openPanelHandler = completionHandler
            let picker = UIDocumentPickerViewController(forOpeningContentTypes: [UTType.image], asCopy: true)
            picker.delegate = self
            picker.allowsMultipleSelection = parameters.allowsMultipleSelection
            Self.topViewController?.present(picker, animated: true)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            openPanelHandler?(nil)
            openPanelHandler = nil
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            if let handler = openPanelHandler {
                handler(urls)
                openPanelHandler = nil
                return
            }
            guard let url = urls.first else { return }
            processImage(at: url)
        }

        /// Downsample to 768px and hand the WebUI the same data URI format it
        /// produces from its own `<input type="file">` path.
        private func processImage(at url: URL) {
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                guard let data = try? Data(contentsOf: url),
                      let image = UIImage(data: data) else { return }
                let longest = max(image.size.width, image.size.height)
                guard longest > 0 else { return }
                let scale = min(1, 768 / longest)
                let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
                let rendered = UIGraphicsImageRenderer(size: size).image { _ in
                    image.draw(in: CGRect(origin: .zero, size: size))
                }
                guard let jpeg = rendered.jpegData(compressionQuality: 0.85) else { return }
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

        private static var topViewController: UIViewController? {
            let scenes = UIApplication.shared.connectedScenes
                .compactMap { $0 as? UIWindowScene }
                .filter { $0.activationState == .foregroundActive }
            for scene in scenes {
                for window in scene.windows where window.isKeyWindow {
                    var top = window.rootViewController
                    while let presented = top?.presentedViewController { top = presented }
                    return top
                }
            }
            return nil
        }
    }
}
