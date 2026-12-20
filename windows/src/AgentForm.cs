using System;
using System.Drawing;
using System.IO;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace NPUAgentWin
{
    /// <summary>
    /// Full-screen native shell hosting the myAgent-style WebUI (windows/ui/index.html).
    /// Keeps the proven LlamaEngine + WebServer underneath; the page controls them through
    /// the JSON bridge (WebView2 postMessage, no COM interop).
    /// </summary>
    internal sealed class AgentForm : Form
    {
        private readonly string _repoRoot;
        private readonly LlamaEngine _engine;
        private readonly WebServer _web;
        private readonly AgentBridge _bridge;
        private readonly WebView2 _webView;

        private const int WebPort = 18690;
        private const int ApiPort = 18181;

        public AgentForm()
        {
            _repoRoot = FindRepoRoot();
            _engine = new LlamaEngine(_repoRoot);
            _web = new WebServer(_repoRoot);
            _web.Log += s => System.Diagnostics.Debug.WriteLine("[web] " + s);
            _engine.Log += s => System.Diagnostics.Debug.WriteLine("[llama] " + s);

            Text = "NPUAgent · Agent WebUI";
            Size = new Size(1500, 940);
            MinimumSize = new Size(1000, 640);
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(12, 14, 20);
            var iconPath = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "app.ico");
            if (File.Exists(iconPath)) Icon = new Icon(iconPath);

            _webView = new WebView2 { Dock = DockStyle.Fill, DefaultBackgroundColor = Color.FromArgb(12, 14, 20) };
            Controls.Add(_webView);
            _bridge = new AgentBridge(this, _engine, _web, Eval, Eval);

            FormClosing += (s, e) => { _engine.Stop(); _web.Stop(); };
            _ = StartupAsync();
        }

        private static string FindRepoRoot()
        {
            var dir = AppDomain.CurrentDomain.BaseDirectory;
            while (!string.IsNullOrEmpty(dir))
            {
                if (File.Exists(Path.Combine(dir, "serve.ps1")) && Directory.Exists(Path.Combine(dir, "third_party")))
                    return dir;
                var parent = Directory.GetParent(dir); if (parent == null) break;
                dir = parent.FullName;
            }
            return Path.GetFullPath(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "..", "..", "..", ".."));
        }

        /// <summary>Run a JS snippet, retrying briefly if the page is still navigating.</summary>
        private void Eval(string script)
        {
            var view = _webView;
            if (view == null) return;
            Diag("EVAL " + script.Substring(0, Math.Min(120, script.Length)));
            _ = EvalAsync(view, script, 0);
        }

        internal static void Diag(string line)
        {
            try
            {
                var p = Path.Combine(Path.GetTempPath(), "npuagent_win_diag.log");
                File.AppendAllText(p, DateTime.Now.ToString("HH:mm:ss.fff") + " " + line + "\r\n");
            }
            catch { }
        }

        private async Task EvalAsync(WebView2 view, string script, int attempt)
        {
            try
            {
                if (view.CoreWebView2 == null) throw new InvalidOperationException("WebView2 not ready");
                await view.ExecuteScriptAsync(script);
            }
            catch
            {
                if (attempt < 8) { await Task.Delay(250); await EvalAsync(view, script, attempt + 1); }
            }
        }

        private async Task StartupAsync()
        {
            try
            {
                int ctx = ReadCtx();
                _web.WriteConfig("", "http://127.0.0.1:" + ApiPort, ctx, "");
                _web.Start(WebPort, ApiPort, ctx, "");
            }
            catch (Exception ex) { System.Diagnostics.Debug.WriteLine("[web] start failed: " + ex.Message); }

            try
            {
                var env = await CoreWebView2Environment.CreateAsync(null, Path.Combine(_repoRoot, "data", "webview2"), null);
                await _webView.EnsureCoreWebView2Async(env);
                _webView.CoreWebView2.Profile.PreferredColorScheme = CoreWebView2PreferredColorScheme.Dark;
                    _webView.CoreWebView2.WebMessageReceived += (s, e) =>
                    {
                        var msg = e.TryGetWebMessageAsString();
                        Diag("RECV " + (msg ?? "(null)"));
                        if (!string.IsNullOrEmpty(msg)) _bridge.Handle(msg);
                    };
                _webView.CoreWebView2.NavigationCompleted += (s, e) =>
                {
                    var stateJson = "{\"type\":\"state\",\"engine\":" +
                         (_engine.IsRunning ? "true" : "false") + "}";
                    Eval("window.__agentPush(\"" + Js(stateJson) + "\");");
                    if (AutoLoadEnabled()) _ = AutoLoadAsync();
                };
                _webView.CoreWebView2.Navigate("http://127.0.0.1:" + WebPort + "/agent");
            }
            catch (Exception ex)
            {
                MessageBox.Show(this, "WebView2 初始化失败：" + ex.Message, "NPUAgent", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        private async Task AutoLoadAsync()
        {
            await Task.Delay(900);
            try
            {
                Eval("(function(){var s=document.getElementById('engineModel');" +
                     "if(!s||!s.options.length)return;" +
                     "var b=document.getElementById('engineLoad');if(b&&!b.disabled)b.click();})();");
            }
            catch { }
        }

        private bool AutoLoadEnabled()
        {
            try
            {
                var p = Path.Combine(_repoRoot, "windows", "app-config.json");
                if (!File.Exists(p)) return true;
                foreach (var line in File.ReadAllLines(p))
                {
                    var i = line.IndexOf('=');
                    if (i > 0 && line.Substring(0, i).Trim() == "autoLoad")
                        return line.Substring(i + 1).Trim() != "0";
                }
            }
            catch { }
            return true;
        }

        private int ReadCtx()
        {
            try
            {
                var p = Path.Combine(_repoRoot, "windows", "app-config.json");
                if (!File.Exists(p)) return 32000;
                foreach (var line in File.ReadAllLines(p))
                {
                    var i = line.IndexOf('=');
                    if (i > 0 && line.Substring(0, i).Trim() == "ctx" && int.TryParse(line.Substring(i + 1).Trim(), out var c) && c >= 2048)
                        return c;
                }
            }
            catch { }
            return 32000;
        }

        private static string Js(string s) => (s ?? "").Replace("\\", "\\\\").Replace("\"", "\\\"")
            .Replace("\r", "\\r").Replace("\n", "\\n");
    }
}
