using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace NPUAgentWin
{
    /// <summary>Inference backend / bundled llama-server build to use.</summary>
    internal enum LlamaBackend { Cpu, Vulkan, OpenCL, Htp }

    /// <summary>
    /// Manages the bundled llama-server.exe (ARM64 + Vulkan/Adreno OpenCL, or signed HTP NPU)
    /// as a child process. The OpenAI-compatible API is exposed on :18181 for the WebUI to consume.
    /// </summary>
    internal sealed class LlamaEngine : IDisposable
    {
        private Process _proc;
        private CancellationTokenSource _readCts;
        private readonly StringBuilder _log = new StringBuilder();
        private readonly object _logLock = new object();
        private readonly HttpClient _http = new HttpClient { Timeout = TimeSpan.FromSeconds(2) };
        private int _apiPort;

        public string RepoRoot { get; }
        private LlamaBackend _backend = LlamaBackend.Cpu;

        /// <summary>
        /// Directory holding the runtime DLLs for the active backend. HTP uses the signed
        /// prebuilt package (llama-server-impl.dll + ggml hexagon skels); other backends use
        /// the locally built output directory.
        /// </summary>
        public string RuntimeDir
        {
            get
            {
                if (_backend == LlamaBackend.Htp)
                    return Path.Combine(RepoRoot, "windows", "Signed_llama_cpp_0707");
                var dir = _backend == LlamaBackend.OpenCL ? "llama-opencl" : "llama-vulkan";
                return Path.Combine(RepoRoot, "windows", "build", dir, "bin");
            }
        }

        /// <summary>Path to the llama-server.exe matching the active backend.</summary>
        public string ServerExe => Path.Combine(RuntimeDir, "llama-server.exe");

        public bool IsRunning
        {
            get
            {
                try { return _proc != null && !_proc.HasExited; }
                catch { return false; }
            }
        }

        public event Action<string> Log;
        public event Action<bool> StateChanged;

        public LlamaEngine(string repoRoot)
        {
            RepoRoot = repoRoot;
        }

        public string GetLog()
        {
            lock (_logLock) return _log.ToString();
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

        /// <summary>
        /// Start llama-server with the chosen model and backend.
        /// OpenCL = Adreno build (verified 2026-12-04: all 34 layers offload, correct output, ~15 t/s).
        /// Vulkan = Vulkan build (verified: only -ngl 0..3 correct; >=4 garbled).
        /// Cpu forces gpuLayers=0 regardless of requested value.
        /// Htp = signed prebuilt llama.cpp on Hexagon NPU HTP0 (GGML_HEXAGON_DEVICES=HTP0,
        ///       --device HTP0 --n-gpu-layers all --fit off); gpuLayers is ignored.
        /// </summary>
        public void Start(string modelPath, string mmprojPath, int gpuLayers, int ctxSize, int apiPort, LlamaBackend backend = LlamaBackend.Cpu)
        {
            Stop();
            _apiPort = apiPort;
            _backend = backend;
            if (backend == LlamaBackend.Cpu) gpuLayers = 0;
            bool isHtp = backend == LlamaBackend.Htp;
            if (!File.Exists(ServerExe))
                throw new FileNotFoundException(
                    isHtp
                        ? "未找到签名 HTP 运行时的 llama-server.exe，请确认 windows\\Signed_llama_cpp_0707 完整。"
                        : "未找到 llama-server.exe（" + backend + "），请先编译对应后端。",
                    ServerExe);
            if (!File.Exists(modelPath))
                throw new FileNotFoundException("模型文件不存在。", modelPath);

            var psi = new ProcessStartInfo
            {
                FileName = ServerExe,
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                // HTP 需要从签名包目录启动，才能找到 llama-server-impl.dll 与 HTP skel 文件。
                WorkingDirectory = RuntimeDir,
            };

            // OpenAI-compatible endpoint the WebUI talks to.
            psi.ArgumentList.Add("--host"); psi.ArgumentList.Add("127.0.0.1");
            psi.ArgumentList.Add("--port"); psi.ArgumentList.Add(apiPort.ToString());
            psi.ArgumentList.Add("--model"); psi.ArgumentList.Add(modelPath);
            psi.ArgumentList.Add("--ctx-size"); psi.ArgumentList.Add(ctxSize.ToString());
            psi.ArgumentList.Add("--parallel"); psi.ArgumentList.Add("1");
            bool hasMmproj = !string.IsNullOrWhiteSpace(mmprojPath) && File.Exists(mmprojPath);

            if (isHtp)
            {
                // 与 Android 端和 LocalLLMTestHost.cpp 保持一致的 HTP 启动参数。
                // GGML_HEXAGON_DEVICES 必须在进程启动前设置，否则 HTP0 设备不会注册。
                psi.EnvironmentVariables["GGML_HEXAGON_DEVICES"] = "HTP0";
                psi.ArgumentList.Add("--device"); psi.ArgumentList.Add("HTP0");
                psi.ArgumentList.Add("--n-gpu-layers"); psi.ArgumentList.Add("all");
                psi.ArgumentList.Add("--fit"); psi.ArgumentList.Add("off");
                psi.ArgumentList.Add("--threads"); psi.ArgumentList.Add("4");
                psi.ArgumentList.Add("--jinja");
                psi.ArgumentList.Add("--no-webui");
                psi.ArgumentList.Add("--alias"); psi.ArgumentList.Add(Path.GetFileNameWithoutExtension(modelPath));
                // HTP 下视觉编码器与文本模型共用 HTP0 会话（VIT_COMPUTE=HTP0），
                // 不走 OpenCL 的 --no-mmproj-offload 规避路径。
                if (hasMmproj)
                {
                    psi.ArgumentList.Add("--mmproj"); psi.ArgumentList.Add(mmprojPath);
                }
            }
            else
            {
                psi.ArgumentList.Add("--n-gpu-layers"); psi.ArgumentList.Add(gpuLayers.ToString());
                // 不显式指定 --device：每个本地 build 只编入了单一 GPU 后端
                // （OpenCL build 只有 OpenCL，Vulkan build 只有 Vulkan），省略时自动选中唯一设备。
                // 显式写 "OpenCL0"/"Vulkan0" 会报 invalid device（实测 2026-12-05）。
                if (hasMmproj)
                {
                    psi.ArgumentList.Add("--mmproj"); psi.ArgumentList.Add(mmprojPath);
                    // 实测 2026-12-05：Qwen3.5 F16 mmproj（642MB）offload 到 Adreno OpenCL
                    // 会在 load_model 阶段 0xC0000005 崩溃（Windows 多模态 projector offload 已知问题）。
                    // 主模型仍全卸载 GPU 保持 ~15 t/s；projector 留 CPU，视觉推理实测正常。
                    psi.ArgumentList.Add("--no-mmproj-offload");
                    // projector 在 CPU：一张 1024px 图默认编码 ~768 token，视觉编码耗时 131s（实测）。
                    // 限制到 256 token 后降到 50s（快 2.6x），仍能准确识别颜色/形状/位置；
                    // 128 token 虽更快（36s）但描述变笼统，故取 256 作为质量/速度平衡点。
                    psi.ArgumentList.Add("--image-max-tokens"); psi.ArgumentList.Add("256");
                }
            }
            // Keep logs readable (llama.cpp logs to stderr).
            psi.EnvironmentVariables["GGML_LOG_LEVEL"] = "info";

            Append("> " + ServerExe);
            var sbArgs = new StringBuilder();
            foreach (var a in psi.ArgumentList) { sbArgs.Append(a); sbArgs.Append(' '); }
            Append("> " + sbArgs);

            _proc = new Process { StartInfo = psi, EnableRaisingEvents = true };
            _proc.Exited += (s, e) =>
            {
                Append("[llama-server 已退出，代码 " + (_proc?.ExitCode) + "]");
                StateChanged?.Invoke(false);
            };
            _proc.Start();

            _readCts = new CancellationTokenSource();
            _ = PumpAsync(_proc.StandardError, _readCts.Token);
            _ = PumpAsync(_proc.StandardOutput, _readCts.Token);
            StateChanged?.Invoke(true);
        }

        private async Task PumpAsync(StreamReader reader, CancellationToken ct)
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

        /// <summary>Probe /v1/models. Returns true when the engine answers.</summary>
        public async Task<bool> healthyAsync()
        {
            if (!IsRunning) return false;
            try
            {
                var r = await _http.GetAsync("http://127.0.0.1:" + _apiPort + "/v1/models");
                return r.IsSuccessStatusCode;
            }
            catch { return false; }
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
                    if (!_proc.WaitForExit(5000)) Append("[警告] llama-server 未在 5 秒内退出");
                }
            }
            catch (Exception ex) { Append("[停止异常] " + ex.Message); }
            finally
            {
                try { _proc.Dispose(); } catch { }
                _proc = null;
                StateChanged?.Invoke(false);
            }
        }

        public void Dispose()
        {
            Stop();
            _http.Dispose();
        }
    }
}
