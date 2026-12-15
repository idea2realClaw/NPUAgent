using System;
using System.Diagnostics;
using System.IO;
using System.Text;
using System.Threading;

namespace NPUAgentWin
{
    /// <summary>
    /// Writes the WebUI config and runs the existing serve.ps1 loopback server (:18690),
    /// which already provides /skills, /memory/*, /api/tool, /api/chat/*, /api/image, etc.
    /// </summary>
    internal sealed class WebServer : IDisposable
    {
        private Process _proc;
        private CancellationTokenSource _readCts;
        private readonly StringBuilder _log = new StringBuilder();
        private readonly object _logLock = new object();

        public string RepoRoot { get; }
        public string ConfigPath => Path.Combine(RepoRoot, "config.json");
        public string ServeScript => Path.Combine(RepoRoot, "serve.ps1");
        public int WebPort { get; private set; }
        public int ApiPort { get; private set; }

        public event Action<string> Log;

        public WebServer(string repoRoot)
        {
            RepoRoot = repoRoot;
        }

        private void Append(string line)
        {
            if (string.IsNullOrWhiteSpace(line)) return;
            lock (_logLock)
            {
                _log.AppendLine(line);
                if (_log.Length > 20000) _log.Remove(0, _log.Length - 20000);
            }
            Log?.Invoke(line);
        }

        public string GetLog()
        {
            lock (_logLock) return _log.ToString();
        }

        public bool IsRunning
        {
            get
            {
                try { return _proc != null && !_proc.HasExited; }
                catch { return false; }
            }
        }

        /// <summary>Write config.json consumed by index.html (model, api, nctx, vit_compute, RAG index paths).</summary>
        public void WriteConfig(string modelId, string api, int nctx, string vitCompute,
            string rag24Data, string rag24Db, string ragBioData, string ragBioDb)
        {
            var json = new StringBuilder();
            json.AppendLine("{");
            json.AppendLine("  \"model\": " + Quote(modelId) + ",");
            json.AppendLine("  \"api\": " + Quote(api) + ",");
            json.AppendLine("  \"nctx\": " + nctx + ",");
            json.AppendLine("  \"vit_compute\": " + Quote(vitCompute ?? "") + ",");
            json.AppendLine("  \"rag24_data\": " + Quote(rag24Data ?? "") + ",");
            json.AppendLine("  \"rag24_db\": " + Quote(rag24Db ?? "") + ",");
            json.AppendLine("  \"ragbio_data\": " + Quote(ragBioData ?? "") + ",");
            json.AppendLine("  \"ragbio_db\": " + Quote(ragBioDb ?? "") + ",");
            json.AppendLine("  \"source\": \"NPUAgent Windows\"");
            json.AppendLine("}");
            File.WriteAllText(ConfigPath, json.ToString(), new UTF8Encoding(false));
            Append("[config] 已写入 " + ConfigPath);
        }

        private static string Quote(string s)
        {
            if (s == null) return "\"\"";
            return "\"" + s.Replace("\\", "\\\\").Replace("\"", "\\\"") + "\"";
        }

        /// <summary>
        /// 清理上一次 App 遗留的 serve.ps1（命令行含本项目 serve.ps1 的 powershell 进程）。
        /// 否则旧实例仍占着 18690，新实例绑定会报"与现有注册冲突"后退出。
        /// 只终止本仓库的 serve.ps1，不碰其它 powershell。
        /// </summary>
        private void KillStaleServeProcesses()
        {
            // serve.ps1 启动时把自己的 PID 写入 .serve.pid。HttpListener 的端口在 netstat
            // 里归属 System(PID 4)，无法反查真实宿主，所以用 PID 文件最可靠。
            try
            {
                var pidFile = Path.Combine(RepoRoot, ".serve.pid");
                if (!File.Exists(pidFile)) return;
                int pid;
                if (!int.TryParse(File.ReadAllText(pidFile).Trim(), out pid)) return;
                if (pid <= 0) return;
                try
                {
                    var p = Process.GetProcessById(pid);
                    // 只终止 powershell 宿主，避免误杀复用 PID 的其它进程。
                    if (p.ProcessName.Equals("powershell", StringComparison.OrdinalIgnoreCase))
                    {
                        Append("[清理] 终止残留 serve.ps1 PID=" + pid);
                        p.Kill();
                        p.WaitForExit(3000);
                    }
                }
                catch { /* 进程已退出 */ }
            }
            catch { }
        }

        public void Start(int webPort, int apiPort, int nctx, string vitCompute)
        {
            Stop();
            KillStaleServeProcesses();   // 先清理旧实例，避免 18690 端口冲突
            WebPort = webPort; ApiPort = apiPort;
            if (!File.Exists(ServeScript))
                throw new FileNotFoundException("未找到 serve.ps1。", ServeScript);

            var psi = new ProcessStartInfo
            {
                FileName = "powershell.exe",
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                WorkingDirectory = RepoRoot,
                Arguments = "-NoProfile -ExecutionPolicy Bypass -File \"" + ServeScript + "\"" +
                            " -Port " + webPort +
                            " -Api " + Quote("http://127.0.0.1:" + apiPort) +
                            " -Nctx " + nctx +
                            (string.IsNullOrWhiteSpace(vitCompute) ? "" : " -VitCompute " + vitCompute),
            };

            Append("> serve.ps1 -Port " + webPort + " -Api 127.0.0.1:" + apiPort);
            _proc = new Process { StartInfo = psi, EnableRaisingEvents = true };
            _proc.Exited += (s, e) => Append("[serve.ps1 已退出，代码 " + (_proc?.ExitCode) + "]");
            _proc.Start();

            _readCts = new CancellationTokenSource();
            _ = PumpAsync(_proc.StandardError, _readCts.Token);
            _ = PumpAsync(_proc.StandardOutput, _readCts.Token);
        }

        private async System.Threading.Tasks.Task PumpAsync(StreamReader reader, CancellationToken ct)
        {
            try
            {
                while (!ct.IsCancellationRequested)
                {
                    var line = await reader.ReadLineAsync();
                    if (line == null) break;
                    Append(line);
                }
            }
            catch (ObjectDisposedException) { }
            catch (IOException) { }
        }

        public void Stop()
        {
            if (_readCts != null) { try { _readCts.Cancel(); } catch { } _readCts = null; }
            if (_proc == null) return;
            try
            {
                if (!_proc.HasExited)
                {
                    _proc.Kill(true);
                    _proc.WaitForExit(5000);
                }
            }
            catch (Exception ex) { Append("[停止异常] " + ex.Message); }
            finally
            {
                try { _proc.Dispose(); } catch { }
                _proc = null;
            }
        }

        public void Dispose() { Stop(); }
    }
}
