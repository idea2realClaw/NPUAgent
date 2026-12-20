using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.Json;
using System.Windows.Forms;

namespace NPUAgentWin
{
    /// <summary>
    /// JSON-in/JSON-out bridge between the myAgent-style WebUI (WebView2) and the native
    /// engine controls. The page posts {id, action, ...}; C# replies via __agentReply(id, json)
    /// and pushes engine state via __agentPush(json). All UI-touching calls marshal to the
    /// WinForms thread so file dialogs and engine state stay consistent.
    /// </summary>
    internal sealed class AgentBridge
    {
        private readonly Form _owner;
        private readonly LlamaEngine _engine;
        private readonly WebServer _web;
        private readonly Action<string> _reply;   // JS: window.__agentReply(id, json)
        private readonly Action<string> _push;    // JS: window.__agentPush(json)
        private string _modelPath = "", _mmprojPath = "";
        private LlamaBackend _backend = LlamaBackend.OpenCL;
        private int _gpuLayers = -1, _ctx = 32000;

        public AgentBridge(Form owner, LlamaEngine engine, WebServer web, Action<string> reply, Action<string> push)
        {
            _owner = owner; _engine = engine; _web = web; _reply = reply; _push = push;
            LoadSettings();
        }

        private string ConfigPath => Path.Combine(_engine.RepoRoot, "windows", "app-config.json");

        private void LoadSettings()
        {
            try
            {
                if (!File.Exists(ConfigPath)) return;
                foreach (var line in File.ReadAllLines(ConfigPath))
                {
                    var i = line.IndexOf('='); if (i <= 0) continue;
                    var k = line.Substring(0, i).Trim(); var v = line.Substring(i + 1).Trim();
                    if (k == "model") _modelPath = v;
                    else if (k == "mmproj") _mmprojPath = v;
                    else if (k == "backend") _backend = ParseBackend(v);
                    else if (k == "gpuLayers" && int.TryParse(v, out var g)) _gpuLayers = g;
                    else if (k == "ctx" && int.TryParse(v, out var c)) _ctx = c;
                }
            }
            catch { }
        }

        private void SaveSettings()
        {
            try
            {
                var lines = new[]
                {
                    "model=" + _modelPath, "mmproj=" + _mmprojPath,
                    "backend=" + _backend.ToString().ToLowerInvariant(),
                    "gpuLayers=" + _gpuLayers, "ctx=" + _ctx,
                };
                File.WriteAllLines(ConfigPath, lines, new UTF8Encoding(false));
            }
            catch { }
        }

        private static LlamaBackend ParseBackend(string s)
        {
            switch ((s ?? "").ToLowerInvariant())
            {
                case "cpu": return LlamaBackend.Cpu;
                case "vulkan": return LlamaBackend.Vulkan;
                default: return LlamaBackend.OpenCL;
            }
        }

        private static string Js(string s) => (s ?? "").Replace("\\", "\\\\").Replace("\"", "\\\"")
            .Replace("\r", "\\r").Replace("\n", "\\n");

        private string OkJson(string fields = "") => "{\"ok\":true" + (string.IsNullOrEmpty(fields) ? "" : "," + fields) + "}";
        private string ErrJson(string msg) => "{\"ok\":false,\"error\":\"" + Js(msg) + "\"}";

        /// <summary>Handle one postMessage envelope from the page; always replies on the UI thread.</summary>
        public void Handle(string message)
        {
            string id = "", action = "";
            JsonDocument doc = null;
            try
            {
                doc = JsonDocument.Parse(message);
                var root = doc.RootElement;
                if (root.TryGetProperty("id", out var idEl)) id = idEl.GetString() ?? "";
                if (root.TryGetProperty("action", out var actEl)) action = actEl.GetString() ?? "";
                // Marshal to UI thread: file dialogs must be STA, and engine fields are UI-owned.
                if (_owner.InvokeRequired)
                {
                    var captured = root.Clone();
                    _owner.BeginInvoke(new Action(() =>
                    {
                        Reply(id, Dispatch(action, captured));
                        PushState();
                    }));
                    return;
                }
                Reply(id, Dispatch(action, root)); PushState();
            }
            catch (Exception ex)
            {
                if (!string.IsNullOrEmpty(id)) Reply(id, ErrJson(ex.Message));
            }
            finally { doc?.Dispose(); }
        }

        private void Reply(string id, string json)
        {
            if (string.IsNullOrEmpty(id)) return;
            AgentForm.Diag("REPLY " + id + " -> " + json.Substring(0, Math.Min(160, json.Length)));
            // Js() escapes content only; wrap both args in quotes so JS receives two strings.
            try { _reply("window.__agentReply(\"" + Js(id) + "\",\"" + Js(json) + "\");"); }
            catch (Exception ex) { AgentForm.Diag("REPLY FAIL " + ex.Message); }
        }

        private static string Str(JsonElement root, string key)
        {
            return root.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;
        }
        private static int? Int(JsonElement root, string key)
        {
            return root.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetInt32(out var n) ? n : (int?)null;
        }

        private string Dispatch(string action, JsonElement env)
        {
            switch (action)
            {
                case "getState":
                    return OkJson(StateFields());

                case "listModels":
                    return OkJson("\"models\":" + ModelsJson() + ",\"model\":\"" + Js(_modelPath) + "\"");

                case "pickModel":
                case "pickMmproj":
                    {
                        using (var ofd = new OpenFileDialog { Filter = "GGUF 模型|*.gguf|所有文件|*.*", CheckFileExists = true })
                        {
                            if (ofd.ShowDialog(_owner) != DialogResult.OK) return OkJson("\"picked\":\"\"");
                            var p = ofd.FileName;
                            if (action == "pickModel") _modelPath = p; else _mmprojPath = p;
                            SaveSettings();
                            return OkJson("\"picked\":\"" + Js(p) + "\"");
                        }
                    }

                case "setSettings":
                    {
                        var model = Str(env, "model"); var mmproj = Str(env, "mmproj");
                        var backend = Str(env, "backend");
                        var layers = Int(env, "gpuLayers"); var ctx = Int(env, "ctx");
                        if (model != null) _modelPath = model;
                        if (mmproj != null) _mmprojPath = mmproj;
                        if (backend != null) _backend = ParseBackend(backend);
                        if (layers.HasValue) _gpuLayers = layers.Value;
                        if (ctx.HasValue && ctx.Value >= 2048) _ctx = ctx.Value;
                        SaveSettings();
                        return OkJson(StateFields());
                    }

                case "loadModel":
                    {
                        AgentForm.Diag("LOADMODEL begin");
                        var model = Str(env, "model"); var mmproj = Str(env, "mmproj");
                        var backend = Str(env, "backend");
                        var layers = Int(env, "gpuLayers"); var ctx = Int(env, "ctx");
                        if (!string.IsNullOrWhiteSpace(model)) _modelPath = model;
                        if (mmproj != null) _mmprojPath = mmproj;
                        if (backend != null) _backend = ParseBackend(backend);
                        if (layers.HasValue) _gpuLayers = layers.Value;
                        if (ctx.HasValue && ctx.Value >= 2048) _ctx = ctx.Value;
                        if (string.IsNullOrWhiteSpace(_modelPath) || !File.Exists(_modelPath))
                            return ErrJson("模型文件不存在：" + _modelPath);
                        SaveSettings();
                        try
                        {
                            _engine.Start(_modelPath, _mmprojPath, _gpuLayers, _ctx, 18181, _backend);
                            _web.WriteConfig(_modelPath, "http://127.0.0.1:18181", _ctx, "");
                            // serve.ps1 snapshots config at startup; restart it so /config.json
                            // reflects the loaded model (core JS reads it before every send).
                            _web.Stop();
                            _web.Start(18690, 18181, _ctx, "");
                            return OkJson("\"model\":\"" + Js(_modelPath) + "\",\"backend\":\"" + _backend.ToString().ToLowerInvariant() + "\"");
                        }
                        catch (Exception ex) { return ErrJson(ex.Message); }
                    }

                case "stopModel":
                    _engine.Stop();
                    return OkJson();

                case "getLogs":
                    {
                        var text = (_engine.GetLog() + "\n" + _web.GetLog()).Replace("\r", "");
                        if (text.Length > 12000) text = text.Substring(text.Length - 12000);
                        return OkJson("\"logs\":\"" + Js(text) + "\"");
                    }

                default:
                    return ErrJson("未知 action: " + action);
            }
        }

        private string StateFields()
        {
            return "\"engine\":" + (_engine.IsRunning ? "true" : "false") +
                   ",\"backend\":\"" + _backend.ToString().ToLowerInvariant() + "\"" +
                   ",\"model\":\"" + Js(_modelPath) + "\",\"mmproj\":\"" + Js(_mmprojPath) + "\"" +
                   ",\"gpuLayers\":" + _gpuLayers + ",\"ctx\":" + _ctx +
                   ",\"models\":" + ModelsJson();
        }

        private string ModelsJson()
        {
            var models = ListModels();
            var sb = new StringBuilder("[");
            for (int i = 0; i < models.Count; i++)
                sb.Append((i > 0 ? "," : "") + "\"" + Js(models[i]) + "\"");
            return sb.Append("]").ToString();
        }

        private void PushState()
        {
            try { _push("window.__agentPush(\"" + Js("{\"type\":\"state\"," + StateFields() + "}") + "\");"); } catch { }
        }

        private List<string> ListModels()
        {
            var dir = Path.Combine(_engine.RepoRoot, "data", "models");
            var list = new List<string>();
            try
            {
                if (Directory.Exists(dir))
                    list.AddRange(Directory.GetFiles(dir, "*.gguf", SearchOption.AllDirectories)
                        .Where(f => f.IndexOf("mmproj", StringComparison.OrdinalIgnoreCase) < 0)
                        .OrderBy(f => f).ToList());
            }
            catch { }
            if (!string.IsNullOrWhiteSpace(_modelPath) && !list.Contains(_modelPath)) list.Insert(0, _modelPath);
            return list;
        }
    }
}
