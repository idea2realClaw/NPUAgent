using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading.Tasks;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace NPUAgentWin
{
    /// <summary>
    /// Native Windows shell: settings on the left, chat WebUI on the right.
    /// Mirrors the macOS/iOS structure (native shell + WebView + in-process loopback services).
    /// </summary>
    internal sealed class MainForm : Form
    {
        private readonly string _repoRoot;
        private readonly LlamaEngine _engine;
        private readonly WebServer _web;
        private WebView2 _webView;
        private Label _lblStatus, _lblEngine, _lblGpu, _backendHint;
        private TextBox _txtModel, _txtMmproj, _txtRag24, _txtRagBio;
        private ComboBox _cmbBackend, _cmbGpuLayers, _cmbCtx;
        private Button _btnLoad, _btnPickModel, _btnPickMmproj, _btnPickRag24, _btnPickRagBio;
        private CheckBox _chkAutoStart;
        private ComboBox _cmbModelPreset;
        private static Image _folderIcon;

        private const int WebPort = 18690;
        private const int ApiPort = 18181;

        public MainForm()
        {
            _repoRoot = FindRepoRoot();
            _engine = new LlamaEngine(_repoRoot);
            _web = new WebServer(_repoRoot);
            _engine.Log += s => SafeLog("[llama] " + s);
            _web.Log += s => SafeLog("[web] " + s);
            _engine.StateChanged += on => BeginInvoke(new Action(() =>
            {
                _lblEngine.Text = on ? "● 推理引擎在线" : "○ 推理引擎离线";
                _lblEngine.ForeColor = on ? Color.SeaGreen : Color.Gray;
                _btnLoad.Text = on ? "停止模型" : "加载模型";
            }));

            Text = "NPUAgent Windows · llama.cpp 推理";
            Size = new Size(1500, 940);
            MinimumSize = new Size(1100, 680);
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(248, 249, 252);
            var iconPath = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "app.ico");
            if (File.Exists(iconPath)) Icon = new Icon(iconPath);   // 与 Android 版同一图标
            FormClosing += (s, e) => { _engine.Stop(); _web.Stop(); };

            BuildLeftPanel();
            BuildRightPanel();
            LoadSettings();
            RefreshModelList();
            _ = StartupAsync();
        }

        private static string FindRepoRoot()
        {
            var dir = AppDomain.CurrentDomain.BaseDirectory;
            while (!string.IsNullOrEmpty(dir))
            {
                if (File.Exists(Path.Combine(dir, "serve.ps1")) && Directory.Exists(Path.Combine(dir, "third_party")))
                    return dir;
                var parent = Directory.GetParent(dir);
                if (parent == null) break;
                dir = parent.FullName;
            }
            // Fallback for running from windows/src/bin/... during development.
            return Path.GetFullPath(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "..", "..", "..", ".."));
        }

        // 统一字体：所有普通控件同一字号（师父要求"字体一样大"）。
        private static readonly Font UiFont = new Font("Segoe UI", 9f);
        private static readonly Font UiFontBold = new Font("Segoe UI", 9f, FontStyle.Bold);
        private static readonly Font UiFontMono = new Font("Consolas", 9f);
        private static readonly Font TitleFont = new Font("Segoe UI", 15f, FontStyle.Bold);

        // 把控件放进 TableLayoutPanel：每行一个控件，行高由控件决定，行间留白固定。
        // 这样不会出现绝对定位下 AutoSize 标签互相压住的问题。
        private void BuildLeftPanel()
        {
            var left = new Panel { Dock = DockStyle.Left, Width = 430, BackColor = Color.White, Padding = new Padding(12, 10, 14, 10) };
            var scroll = new Panel { Dock = DockStyle.Fill, AutoScroll = true };

            var rows = new TableLayoutPanel
            {
                Dock = DockStyle.Top,
                AutoSize = true,
                ColumnCount = 1,
                BackColor = Color.White,
                Padding = new Padding(4, 4, 4, 4),
            };
            rows.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));

            const int ctrlH = 32;   // 输入类控件统一高度
            int row = 0;

            // 每加一行：RowStyle 用 AutoSize，行间用 Margin 制造留白。
            void AddRow(Control c, int marginBottom = 10)
            {
                rows.RowStyles.Add(new RowStyle(SizeType.AutoSize));
                c.Dock = DockStyle.Top;
                c.Margin = new Padding(2, 2, 2, marginBottom);
                rows.Controls.Add(c, 0, row++);
            }
            Label Lbl(string text, Font font, Color color, int mb = 6) => new Label
            {
                Text = text, Font = font, ForeColor = color, AutoSize = true, MaximumSize = new Size(360, 0)
            };

            // --- 标题区 ---
            AddRow(new Label { Text = "NPUAgent", Font = TitleFont, ForeColor = Color.FromArgb(92, 84, 232), AutoSize = true }, 2);
            AddRow(Lbl("Windows · llama.cpp (OpenCL / Vulkan / CPU)", UiFont, Color.Gray, 12));

            _lblEngine = new Label { Text = "○ 推理引擎离线", Font = UiFontBold, ForeColor = Color.Gray, AutoSize = true };
            AddRow(_lblEngine, 4);
            _lblStatus = new Label { Text = "就绪", Font = UiFont, ForeColor = Color.DimGray, AutoSize = true, MaximumSize = new Size(360, 0) };
            AddRow(_lblStatus, 14);

            // --- 模型区 ---
            AddRow(SectionLabel("模型"), 8);

            var tip = new ToolTip();   // 悬停提示：解释没有文字标签的图标控件
            AddRow(Lbl("本机模型预设（自动扫描下列目录，选中即填入下方路径）", UiFont, Color.Gray), 4);
            var modelRow = new Panel { Height = ctrlH, Dock = DockStyle.Top, Margin = new Padding(2, 2, 2, 10) };
            _cmbModelPreset = new ComboBox { Dock = DockStyle.Left, Width = 288, DropDownStyle = ComboBoxStyle.DropDownList, Font = UiFont };
            tip.SetToolTip(_cmbModelPreset, "本机模型预设：自动列出 data\\models 下的 .gguf，选中即填入下方路径。");
            _cmbModelPreset.SelectedIndexChanged += (s, e) =>
            {
                if (_cmbModelPreset.SelectedItem is ModelInfo mi) _txtModel.Text = mi.Path;
            };
            var btnRefresh = new Button { Text = "↻ 刷新", Dock = DockStyle.Right, Width = 72, Font = UiFont };
            tip.SetToolTip(btnRefresh, "重新扫描本机模型目录（data\\models、当前模型所在目录、下载目录），刷新上方预设列表。");
            btnRefresh.Click += (s, e) => RefreshModelList();
            modelRow.Controls.Add(btnRefresh);
            modelRow.Controls.Add(_cmbModelPreset);
            rows.RowStyles.Add(new RowStyle(SizeType.Absolute, ctrlH + 12));
            rows.Controls.Add(modelRow, 0, row++);

            var pathRow = new Panel { Height = ctrlH, Dock = DockStyle.Top, Margin = new Padding(2, 2, 2, 10) };
            _txtModel = new TextBox { Dock = DockStyle.Left, Width = 288, ReadOnly = true, Font = UiFontMono };
            _btnPickModel = new Button { Image = FolderIcon(), ImageAlign = ContentAlignment.MiddleCenter, Dock = DockStyle.Right, Width = 34, Font = UiFont };
            tip.SetToolTip(_btnPickModel, "选择模型文件（.gguf）");
            _btnPickModel.Click += (s, e) => PickFile(_txtModel, "GGUF 模型|*.gguf|所有文件|*.*");
            pathRow.Controls.Add(_btnPickModel);
            pathRow.Controls.Add(_txtModel);
            rows.RowStyles.Add(new RowStyle(SizeType.Absolute, ctrlH + 12));
            rows.Controls.Add(pathRow, 0, row++);

            AddRow(Lbl("mmproj（视觉，可选）", UiFont, Color.Gray), 6);
            var mmprojRow = new Panel { Height = ctrlH, Dock = DockStyle.Top, Margin = new Padding(2, 2, 2, 16) };
            _txtMmproj = new TextBox { Dock = DockStyle.Left, Width = 288, ReadOnly = true, Font = UiFontMono };
            _btnPickMmproj = new Button { Image = FolderIcon(), ImageAlign = ContentAlignment.MiddleCenter, Dock = DockStyle.Right, Width = 34, Font = UiFont };
            tip.SetToolTip(_btnPickMmproj, "选择 mmproj 视觉投影文件（.gguf）");
            _btnPickMmproj.Click += (s, e) => PickFile(_txtMmproj, "mmproj GGUF|*.gguf|所有文件|*.*");
            mmprojRow.Controls.Add(_btnPickMmproj);
            mmprojRow.Controls.Add(_txtMmproj);
            rows.RowStyles.Add(new RowStyle(SizeType.Absolute, ctrlH + 16));
            rows.Controls.Add(mmprojRow, 0, row++);

            // --- 知识库数据库区 ---
            AddRow(SectionLabel("知识库数据库"), 8);
            AddRow(Lbl("选择 .db 后自动复制到项目 data 目录；留空则用默认（data\\ershisi / data\\Biographies）", UiFont, Color.Gray), 6);

            AddRow(Lbl("二十四史数据库", UiFont, Color.Gray), 4);
            var rag24Row = new Panel { Height = ctrlH, Dock = DockStyle.Top, Margin = new Padding(2, 2, 2, 10) };
            _txtRag24 = new TextBox { Dock = DockStyle.Left, Width = 288, ReadOnly = true, Font = UiFontMono };
            _btnPickRag24 = new Button { Image = FolderIcon(), ImageAlign = ContentAlignment.MiddleCenter, Dock = DockStyle.Right, Width = 34, Font = UiFont };
            tip.SetToolTip(_btnPickRag24, "选择二十四史索引数据库（.db）；选中后自动复制到 data\\ershisi\\ershisi.db");
            _btnPickRag24.Click += (s, e) =>
            {
                PickFile(_txtRag24, "RAG 索引数据库|*.db|所有文件|*.*");
                ImportRagDb(_txtRag24, "ershisi.db", new[] { "ershisi" });
                SaveSettings();
                PushWebConfig();
            };
            rag24Row.Controls.Add(_btnPickRag24);
            rag24Row.Controls.Add(_txtRag24);
            rows.RowStyles.Add(new RowStyle(SizeType.Absolute, ctrlH + 12));
            rows.Controls.Add(rag24Row, 0, row++);

            AddRow(Lbl("传记数据库", UiFont, Color.Gray), 4);
            var ragBioRow = new Panel { Height = ctrlH, Dock = DockStyle.Top, Margin = new Padding(2, 2, 2, 16) };
            _txtRagBio = new TextBox { Dock = DockStyle.Left, Width = 288, ReadOnly = true, Font = UiFontMono };
            _btnPickRagBio = new Button { Image = FolderIcon(), ImageAlign = ContentAlignment.MiddleCenter, Dock = DockStyle.Right, Width = 34, Font = UiFont };
            tip.SetToolTip(_btnPickRagBio, "选择传记索引数据库（.db）；选中后自动复制到 data\\Biographies\\ 与 data\\ershisi\\");
            _btnPickRagBio.Click += (s, e) =>
            {
                PickFile(_txtRagBio, "RAG 索引数据库|*.db|所有文件|*.*");
                ImportRagDb(_txtRagBio, "Biographies.db", new[] { "Biographies", "ershisi" });
                SaveSettings();
                PushWebConfig();
            };
            ragBioRow.Controls.Add(_btnPickRagBio);
            ragBioRow.Controls.Add(_txtRagBio);
            rows.RowStyles.Add(new RowStyle(SizeType.Absolute, ctrlH + 16));
            rows.Controls.Add(ragBioRow, 0, row++);

            // --- 推理设备区 ---
            AddRow(SectionLabel("推理设备"), 8);
            _lblGpu = new Label { Text = "GPU: 检测中…", Font = UiFont, ForeColor = Color.SeaGreen, AutoSize = true, MaximumSize = new Size(360, 0) };
            AddRow(_lblGpu, 8);

            AddRow(Lbl("推理后端", UiFont, Color.Gray), 6);
            _cmbBackend = new ComboBox { Height = ctrlH, DropDownStyle = ComboBoxStyle.DropDownList, Font = UiFont };
            _cmbBackend.Items.AddRange(new object[] {
                "OpenCL · Adreno（推荐 · 全卸载正常 ~15 t/s）",
                "CPU（稳定 · ~2 t/s）",
                "Vulkan（实验 · ≥4 层乱码）",
                "HTP · 骁龙 NPU（签名运行时 · 需 HTP 驱动）",
            });
            _cmbBackend.SelectedIndex = 0;   // OpenCL 实测最优：全卸载正确且比 CPU 快 7 倍
            _cmbBackend.SelectedIndexChanged += (s, e) => ApplyBackendPreset();
            AddRow(_cmbBackend, 8);

            AddRow(Lbl("GPU 卸载层数（-1=全部，0=纯 CPU）", UiFont, Color.Gray), 6);
            _cmbGpuLayers = new ComboBox { Height = ctrlH, DropDownStyle = ComboBoxStyle.DropDownList, Font = UiFont };
            // items 与 SelectedIndex 由下方 ApplyBackendPreset() 统一填充（此时 ComboBox 还是空的）
            AddRow(_cmbGpuLayers, 8);
            _backendHint = new Label
            {
                Text = "", Font = UiFont, ForeColor = Color.Firebrick, AutoSize = true, MaximumSize = new Size(360, 0)
            };
            AddRow(_backendHint, 14);
            ApplyBackendPreset();   // 按默认后端填充层数选项与提示

            AddRow(Lbl("上下文长度", UiFont, Color.Gray), 6);
            _cmbCtx = new ComboBox { Height = ctrlH, DropDownStyle = ComboBoxStyle.DropDownList, Font = UiFont };
            _cmbCtx.Items.AddRange(new object[] { "4096", "8192", "16384", "32000", "65536" });
            _cmbCtx.SelectedIndex = 3;
            AddRow(_cmbCtx, 16);

            _btnLoad = new Button { Text = "加载模型", Height = 42, BackColor = Color.FromArgb(92, 84, 232), ForeColor = Color.White, FlatStyle = FlatStyle.Flat, Font = UiFontBold };
            _btnLoad.FlatAppearance.BorderSize = 0;
            _btnLoad.Click += BtnLoad_Click;
            AddRow(_btnLoad, 10);

            _chkAutoStart = new CheckBox { Text = "启动时自动加载模型", Font = UiFont, AutoSize = true, Checked = true };
            AddRow(_chkAutoStart, 16);

            // --- 维护区 ---
            AddRow(SectionLabel("维护"), 8);
            var btnOpenWeb = new Button { Text = "在浏览器打开对话", Height = 36, Font = UiFont };
            btnOpenWeb.Click += (s, e) => Process.Start(new ProcessStartInfo("http://127.0.0.1:" + WebPort + "/") { UseShellExecute = true });
            AddRow(btnOpenWeb, 10);
            var btnLog = new Button { Text = "查看引擎日志", Height = 36, Font = UiFont };
            btnLog.Click += (s, e) =>
            {
                using (var viewer = new LogViewerForm(() => _engine.GetLog() + "\n" + _web.GetLog(), "引擎日志（可复制 · 可缩放）"))
                    viewer.ShowDialog(this);
            };
            AddRow(btnLog, 16);

            AddRow(Lbl("模型与设置保存在 windows\\app-config.json", UiFont, Color.Gray), 8);

            scroll.Controls.Add(rows);
            left.Controls.Add(scroll);
            Controls.Add(left);

            _ = DetectGpuAsync();
        }

        private static Label SectionLabel(string text) => new Label
        {
            Text = text, Font = UiFontBold,
            ForeColor = Color.FromArgb(92, 84, 232), AutoSize = true
        };

        /// <summary>
        /// 用 GDI 直接绘制一个简洁的文件夹图标，避免依赖外部图片资源。
        /// 缓存复用，供模型 / mmproj / 数据库选择按钮共用。
        /// </summary>
        private static Image FolderIcon()
        {
            if (_folderIcon != null) return _folderIcon;
            const int w = 20, h = 16;
            var bmp = new Bitmap(w, h);
            using (var g = Graphics.FromImage(bmp))
            {
                g.Clear(Color.Transparent);
                g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                // 后片（文件夹上沿标签）
                using (var b = new SolidBrush(Color.FromArgb(240, 185, 80)))
                    g.FillRectangle(b, 1, 3, 8, 3);
                // 主体（文件夹本体）
                using (var b = new SolidBrush(Color.FromArgb(255, 205, 105)))
                    g.FillRectangle(b, 1, 5, 18, 10);
                using (var p = new Pen(Color.FromArgb(180, 140, 50)))
                {
                    g.DrawRectangle(p, 1, 5, 18, 10);
                    g.DrawLine(p, 1, 5, 9, 5);
                }
            }
            _folderIcon = bmp;
            return bmp;
        }

        /// <summary>
        /// Repopulate GPU-layer options and hint text to match the selected backend.
        /// Verified 2026-12-04 on Adreno X1-85 (Qwen3.5-4B-Q4_0):
        ///   OpenCL  : all 34 layers offload fine, correct output, ~15 t/s (with Qualcomm bin kernels).
        ///   Vulkan  : only -ngl 0..3 correct; >=4 garbled (QMM driver compute bug).
        ///   CPU     : layer count ignored.
        ///   HTP     : signed runtime loads all layers on HTP0; layer count fixed.
        /// </summary>
        private void ApplyBackendPreset()
        {
            if (_cmbGpuLayers == null || _cmbBackend == null) return;
            int idx = _cmbBackend.SelectedIndex;
            _cmbGpuLayers.Items.Clear();
            if (idx == 0) // OpenCL
            {
                _cmbGpuLayers.Items.AddRange(new object[] {
                    "-1（全部卸载 · 实测正常 ~15 t/s）", "8（部分 · 正常）", "16（部分 · 正常）", "0（纯 CPU）"
                });
                _backendHint.Text = "✅ OpenCL 实测：全卸载 34/34 层输出正常，比 CPU 快约 7 倍（Qualcomm 官方 kernel）";
                _backendHint.ForeColor = Color.SeaGreen;
                _cmbGpuLayers.SelectedIndex = 0;
            }
            else if (idx == 1) // CPU
            {
                _cmbGpuLayers.Items.Add("0（纯 CPU · 稳定）");
                _backendHint.Text = "CPU 模式稳定但较慢（~2 t/s），层数设置会被忽略。";
                _backendHint.ForeColor = Color.Gray;
                _cmbGpuLayers.SelectedIndex = 0;
            }
            else if (idx == 3) // HTP (signed NPU runtime)
            {
                _cmbGpuLayers.Items.Add("-1（全部卸载 · HTP0 固定）");
                _backendHint.Text = "✅ HTP 模式：使用签名运行时把模型全部加载到骁龙 NPU（HTP0），需 OEM HTP 驱动与固件。";
                _backendHint.ForeColor = Color.SeaGreen;
                _cmbGpuLayers.SelectedIndex = 0;
            }
            else // Vulkan
            {
                _cmbGpuLayers.Items.AddRange(new object[] {
                    "0（纯 CPU · 稳定）", "1（正常）", "2（正常）", "3（实测上限）",
                    "-1（全部 · 实测乱码）", "8（实测乱码）"
                });
                _backendHint.Text = "⚠ Vulkan 实测：卸载 ≤3 层正常；≥4 层或全卸载乱码（Adreno 驱动限制）。建议改用 OpenCL。";
                _backendHint.ForeColor = Color.Firebrick;
                _cmbGpuLayers.SelectedIndex = 0;
            }
        }

        private void BuildRightPanel()
        {
            var right = new Panel { Dock = DockStyle.Fill, Padding = new Padding(8, 8, 8, 8), BackColor = Color.FromArgb(248, 249, 252) };
            _webView = new WebView2 { Dock = DockStyle.Fill, DefaultBackgroundColor = Color.White };
            right.Controls.Add(_webView);
            Controls.Add(right);
            // Right panel must be added before left so Dock=Left doesn't shrink it incorrectly.
            Controls.SetChildIndex(right, 0);
        }

        /// <summary>
        /// Start the WebUI service immediately (so the right-hand chat pane is usable on
        /// launch), then load the WebView. Model loading remains an explicit user action.
        /// </summary>
        private async Task StartupAsync()
        {
            try
            {
                int ctx = int.Parse(_cmbCtx.SelectedItem.ToString());
                PushWebConfig();
                _web.Start(WebPort, ApiPort, ctx, "");
                await Task.Delay(1500);
            }
            catch (Exception ex) { SafeStatus("WebUI 服务启动失败: " + ex.Message); }
            await InitWebViewAsync();
            if (_chkAutoStart.Checked && File.Exists(_txtModel.Text.Trim()))
                await LoadModelAsync();
        }

        private async Task InitWebViewAsync()
        {
            try
            {
                var env = await CoreWebView2Environment.CreateAsync(null, Path.Combine(_repoRoot, "data", "webview2"), null);
                await _webView.EnsureCoreWebView2Async(env);
                _webView.CoreWebView2.Profile.PreferredColorScheme = CoreWebView2PreferredColorScheme.Light;
                _webView.CoreWebView2.Navigate("http://127.0.0.1:" + WebPort + "/");
                _webView.CoreWebView2.NavigationCompleted += (s, e) =>
                {
                    SafeStatus("对话界面已就绪");
                    _webView.CoreWebView2.ExecuteScriptAsync(
                        "(function(){var e=document.getElementById('appVersion');if(e)e.textContent='Windows v0.2.0 (" +
                        ParseBackend(_cmbBackend.SelectedIndex) + ")';return true;})()");
                };
            }
            catch (Exception ex)
            {
                SafeStatus("WebView2 初始化失败: " + ex.Message);
            }
        }

        private async Task DetectGpuAsync()
        {
            try
            {
                var psi = new ProcessStartInfo
                {
                    FileName = _engine.ServerExe,
                    Arguments = "--list-devices", UseShellExecute = false,
                    RedirectStandardOutput = true, RedirectStandardError = true, CreateNoWindow = true,
                };
                var p = Process.Start(psi);
                var outp = await p.StandardOutput.ReadToEndAsync();
                var errp = await p.StandardError.ReadToEndAsync();
                p.WaitForExit(5000);
                var all = outp + "\n" + errp;
                var line = all.Split('\n').FirstOrDefault(l => l.Contains("GPUOpenCL") || l.Contains("Vulkan") || l.Contains("Adreno"));
                if (string.IsNullOrWhiteSpace(line)) line = "未检测到 GPU（可用 CPU 模式）";
                BeginInvoke(new Action(() => _lblGpu.Text = "GPU: " + line.Trim()));
            }
            catch (Exception ex)
            {
                BeginInvoke(new Action(() => _lblGpu.Text = "GPU 检测失败: " + ex.Message));
            }
        }

        private void RefreshModelList()
        {
            string current = (_txtModel.Text ?? "").Trim();
            _cmbModelPreset.Items.Clear();

            // 收集候选目录：项目 data\models + 当前模型所在目录 + 当前 mmproj 所在目录 + 用户下载目录
            var dirs = new List<string>
            {
                Path.Combine(_repoRoot, "data", "models"),
            };
            void AddParent(string p)
            {
                if (string.IsNullOrWhiteSpace(p)) return;
                try
                {
                    var dir = Path.GetDirectoryName(Path.GetFullPath(p));
                    if (!string.IsNullOrEmpty(dir) && !dirs.Contains(dir, StringComparer.OrdinalIgnoreCase))
                        dirs.Add(dir);
                }
                catch { /* 路径非法则跳过 */ }
            }
            AddParent(current);
            AddParent(_txtMmproj.Text);
            try
            {
                var downloads = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads");
                if (Directory.Exists(downloads) && !dirs.Contains(downloads, StringComparer.OrdinalIgnoreCase))
                    dirs.Add(downloads);
            }
            catch { }

            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            ModelInfo match = null;
            foreach (var dir in dirs)
            {
                if (!Directory.Exists(dir)) continue;
                string[] files;
                try { files = Directory.GetFiles(dir, "*.gguf", SearchOption.TopDirectoryOnly); }
                catch { continue; }
                foreach (var f in files)
                {
                    var name = Path.GetFileName(f);
                    if (name.IndexOf("mmproj", StringComparison.OrdinalIgnoreCase) >= 0) continue;
                    if (!seen.Add(f)) continue;
                    var info = new ModelInfo(name, f);
                    _cmbModelPreset.Items.Add(info);
                    if (match == null && string.Equals(f, current, StringComparison.OrdinalIgnoreCase)) match = info;
                }
            }

            // 关键：不要无条件选第一项覆盖用户已加载的模型；优先选中与当前路径一致的项。
            if (match != null) _cmbModelPreset.SelectedItem = match;
        }

        private sealed class ModelInfo
        {
            public string Name; public string Path;
            public ModelInfo(string n, string p) { Name = n; Path = p; }
            public override string ToString() => Name;
        }

        private void PickFile(TextBox target, string filter)
        {
            using (var ofd = new OpenFileDialog { Filter = filter, CheckFileExists = true })
            {
                if (ofd.ShowDialog(this) == DialogResult.OK) target.Text = ofd.FileName;
            }
        }

        /// <summary>
        /// 把选中的 RAG 索引 .db 自动复制进项目 data 目录，让 serve.ps1 / rag_server 能稳定找到。
        /// 同时复制同目录的 embeddings.npy（若存在）；多个目标子目录时，主目标为第一个，
        /// 文本框与 config.json 指向主目标（项目内路径，ResolveRagPaths 会算出相对 data/db）。
        /// </summary>
        private void ImportRagDb(TextBox target, string canonicalName, string[] destSubdirs)
        {
            var src = target.Text.Trim();
            if (string.IsNullOrWhiteSpace(src) || !File.Exists(src)) return;
            try
            {
                src = Path.GetFullPath(src);
                var srcDir = Path.GetDirectoryName(src);
                string primary = null;
                var copied = new List<string>();
                foreach (var sub in destSubdirs)
                {
                    var destDir = Path.Combine(_repoRoot, "data", sub);
                    Directory.CreateDirectory(destDir);
                    var destDb = Path.Combine(destDir, canonicalName);
                    if (!string.Equals(src, destDb, StringComparison.OrdinalIgnoreCase))
                    {
                        File.Copy(src, destDb, true);
                        copied.Add(destDb);
                    }
                    // 索引可能带向量文件；有就一起复制，rag_server 会自动使用
                    var srcNpy = Path.Combine(srcDir ?? "", "embeddings.npy");
                    if (File.Exists(srcNpy))
                    {
                        var destNpy = Path.Combine(destDir, "embeddings.npy");
                        if (!string.Equals(srcNpy, destNpy, StringComparison.OrdinalIgnoreCase))
                            File.Copy(srcNpy, destNpy, true);
                    }
                    if (primary == null) primary = destDb;
                }
                if (primary != null && File.Exists(primary))
                {
                    target.Text = primary;   // 指向项目内副本，避免依赖外部路径
                    SafeStatus("索引已导入：" + string.Join("、", copied));
                }
            }
            catch (Exception ex)
            {
                SafeStatus("索引复制失败：" + ex.Message);
            }
        }

        /// <summary>
        /// 把 UI 上的数据库路径写进磁盘 config.json（serve.ps1 的 /config.json 会实时读磁盘），
        /// 前端 history_search 工具据此把 data/db 传给 RAG 服务。留空时用仓库内默认索引。
        /// </summary>
        private void PushWebConfig()
        {
            string d24, f24, dbio, fbio;
            ResolveRagPaths(out d24, out f24, out dbio, out fbio);
            int ctx;
            if (!int.TryParse(_cmbCtx.SelectedItem?.ToString(), out ctx)) ctx = 32000;
            string vit = ParseBackend(_cmbBackend.SelectedIndex) == LlamaBackend.Htp ? "HTP0" : "";
            _web.WriteConfig(_txtModel.Text.Trim(), "http://127.0.0.1:" + ApiPort, ctx, vit, d24, f24, dbio, fbio);
        }

        /// <summary>
        /// 计算两套 RAG 索引的 data 目录与 db 文件名。
        /// rag_server 要求 data 位于项目根内，因此优先取选中 .db 的父目录相对 repoRoot 的路径；
        /// 若选中文件在项目外则给空值（回退到 rag_server 启动默认索引）。
        /// </summary>
        private void ResolveRagPaths(out string d24, out string f24, out string dbio, out string fbio)
        {
            d24 = f24 = dbio = fbio = "";
            ResolveOneRag(_txtRag24.Text.Trim(), out d24, out f24);
            ResolveOneRag(_txtRagBio.Text.Trim(), out dbio, out fbio);
        }

        private void ResolveOneRag(string dbPath, out string data, out string db)
        {
            data = db = "";
            if (string.IsNullOrWhiteSpace(dbPath) || !File.Exists(dbPath)) return;
            db = Path.GetFileName(dbPath);
            var dir = Path.GetDirectoryName(dbPath);
            if (string.IsNullOrWhiteSpace(dir)) return;
            try
            {
                var full = Path.GetFullPath(dir).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
                var root = Path.GetFullPath(_repoRoot).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
                if (full.StartsWith(root, StringComparison.OrdinalIgnoreCase) && full.Length > root.Length)
                    data = full.Substring(root.Length + 1).Replace('\\', '/');
            }
            catch { /* 路径异常则留空，回退默认 */ }
        }

        private async void BtnLoad_Click(object sender, EventArgs e)
        {
            if (_engine.IsRunning)
            {
                _engine.Stop();
                _web.Stop();
                SafeStatus("已停止模型与服务");
                return;
            }
            await LoadModelAsync();
        }

        private async Task LoadModelAsync()
        {
            try
            {
                var model = _txtModel.Text.Trim();
                if (!File.Exists(model)) { MessageBox.Show("请先选择有效的 GGUF 模型文件。"); return; }
                var mmproj = _txtMmproj.Text.Trim();
                var backend = ParseBackend(_cmbBackend.SelectedIndex);
                int gpuLayers = ParseGpuLayers(_cmbBackend.SelectedIndex, _cmbGpuLayers.SelectedIndex);
                int ctx = int.Parse(_cmbCtx.SelectedItem.ToString());

                _btnLoad.Enabled = false;
                bool isHtp = backend == LlamaBackend.Htp;
                string deviceDesc = isHtp ? "NPU HTP0 · 全部卸载" : "GPU 卸载 " + gpuLayers + " 层";
                SafeStatus("正在启动 llama-server（" + backend + " · " + deviceDesc + "，上下文 " + ctx + "）…");
                await Task.Run(() => _engine.Start(model, mmproj, gpuLayers, ctx, ApiPort, backend));

                // Wait (up to 60s) for model load + API readiness.
                SafeStatus("模型加载中，请稍候…");
                bool ok = false;
                for (int i = 0; i < 60; i++)
                {
                    await Task.Delay(1000);
                    ok = await _engine.healthyAsync();
                    if (ok) break;
                    if (!_engine.IsRunning) break;
                }
                if (!ok)
                {
                    SafeStatus("引擎未能在 60 秒内就绪，请查看日志。");
                    MessageBox.Show("引擎启动失败或未就绪。请点「查看引擎日志」。");
                    return;
                }

                // Tell the WebUI which model to use (model id = file path works with llama-server).
                // HTP 模式下视觉编码器与文本模型共用 HTP0 会话，避免落到 HTP1 崩溃。
                string vitCompute = isHtp ? "HTP0" : "";
                string d24, f24, dbio, fbio;
                ResolveRagPaths(out d24, out f24, out dbio, out fbio);
                _web.WriteConfig(model, "http://127.0.0.1:" + ApiPort, ctx, vitCompute, d24, f24, dbio, fbio);
                if (!_web.IsRunning) _web.Start(WebPort, ApiPort, ctx, vitCompute);
                await Task.Delay(600);
                _webView.CoreWebView2?.Reload();
                SaveSettings();
                SafeStatus("已就绪 · 模型=" + Path.GetFileName(model) + " · " + deviceDesc);
            }
            catch (Exception ex)
            {
                SafeStatus("启动失败: " + ex.Message);
                MessageBox.Show(ex.Message, "启动失败");
            }
            finally
            {
                _btnLoad.Enabled = true;
            }
        }

        private static LlamaBackend ParseBackend(int idx)
        {
            switch (idx)
            {
                case 0: return LlamaBackend.OpenCL;
                case 1: return LlamaBackend.Cpu;
                case 2: return LlamaBackend.Vulkan;
                case 3: return LlamaBackend.Htp;
                default: return LlamaBackend.OpenCL;
            }
        }

        private static int BackendToIndex(string name)
        {
            switch ((name ?? "").ToLowerInvariant())
            {
                case "cpu": return 1;
                case "vulkan": return 2;
                case "opencl": return 0;
                case "htp": return 3;
                default: return 0;
            }
        }

        // 层数索引含义随后端不同（见 ApplyBackendPreset 里的选项顺序）。
        private static int ParseGpuLayers(int backendIdx, int layerIdx)
        {
            if (backendIdx == 0) // OpenCL: [-1, 8, 16, 0]
                return new[] { -1, 8, 16, 0 }[Math.Min(layerIdx, 3)];
            if (backendIdx == 2) // Vulkan: [0, 1, 2, 3, -1, 8]
                return new[] { 0, 1, 2, 3, -1, 8 }[Math.Min(layerIdx, 5)];
            if (backendIdx == 3) return -1; // HTP: all layers on NPU
            return 0; // CPU
        }

        private static int GpuLayersToIndex(int backendIdx, int g)
        {
            if (backendIdx == 0)
            {
                if (g == -1) return 0;
                if (g == 8) return 1;
                if (g == 16) return 2;
                return 3;
            }
            if (backendIdx == 2)
            {
                if (g == 0) return 0;
                if (g == 1) return 1;
                if (g == 2) return 2;
                if (g == 3) return 3;
                if (g == -1) return 4;
                if (g == 8) return 5;
                return 0;
            }
            if (backendIdx == 3) return 0; // HTP: single fixed option
            return 0;
        }

        private string ConfigPath => Path.Combine(_repoRoot, "windows", "app-config.json");

        private void LoadSettings()
        {
            try
            {
                if (!File.Exists(ConfigPath)) return;
                var lines = File.ReadAllLines(ConfigPath);
                foreach (var line in lines)
                {
                    var i = line.IndexOf('=');
                    if (i <= 0) continue;
                    var k = line.Substring(0, i).Trim();
                    var v = line.Substring(i + 1).Trim();
                    if (k == "model") _txtModel.Text = v;
                    else if (k == "mmproj") _txtMmproj.Text = v;
                    else if (k == "rag24db") _txtRag24.Text = v;
                    else if (k == "ragbiodb") _txtRagBio.Text = v;
                    else if (k == "backend") _cmbBackend.SelectedIndex = BackendToIndex(v);
                    else if (k == "gpuLayers" && int.TryParse(v, out var g))
                    {
                        ApplyBackendPreset();  // 确保层数列表已是当前后端的选项
                        _cmbGpuLayers.SelectedIndex = GpuLayersToIndex(_cmbBackend.SelectedIndex, g);
                    }
                    else if (k == "ctx" && int.TryParse(v, out var c))
                    {
                        for (int j = 0; j < _cmbCtx.Items.Count; j++) if (_cmbCtx.Items[j].ToString() == v) _cmbCtx.SelectedIndex = j;
                    }
                }
                // 缺省视觉投影：配置为空（首次运行 / 升级覆盖）时自动填入仓库内 mmproj。
                // 路径随配置一起被 SaveSettings() 写回，重启与升级都不用重新选择。
                if (string.IsNullOrWhiteSpace(_txtMmproj.Text))
                {
                    var def = DefaultMmprojPath();
                    if (!string.IsNullOrEmpty(def))
                    {
                        _txtMmproj.Text = def;
                        SaveSettings();   // 立即写回配置：升级/清空后也能自动恢复，无需重选
                    }
                }
                // 启动时同步一次：旧配置里的 db 若在项目外（如刚从 Downloads 选的），
                // 自动复制进项目 data 目录，避免 serve.ps1 报 "data\ershisi\ershisi.db is missing"。
                SyncConfiguredRagDb(_txtRag24, "ershisi.db", new[] { "ershisi" });
                SyncConfiguredRagDb(_txtRagBio, "Biographies.db", new[] { "Biographies", "ershisi" });
            }
            catch { }
        }

        /// <summary>仅当配置的 db 在项目 data 目录之外时才导入（项目内已有的选择不覆盖）。</summary>
        private void SyncConfiguredRagDb(TextBox target, string canonicalName, string[] destSubdirs)
        {
            var p = target.Text.Trim();
            if (string.IsNullOrWhiteSpace(p) || !File.Exists(p)) return;
            try
            {
                var full = Path.GetFullPath(p);
                var dataRoot = Path.GetFullPath(Path.Combine(_repoRoot, "data"));
                if (full.StartsWith(dataRoot + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase))
                    return;   // 已在项目内，无需再复制
            }
            catch { return; }
            ImportRagDb(target, canonicalName, destSubdirs);
            SaveSettings();
        }

        /// <summary>缺省 mmproj：优先 Qwen3.5-4B 配套文件，否则 models 下任意 mmproj。</summary>
        private string DefaultMmprojPath()
        {
            var specific = Path.Combine(_repoRoot, "data", "models", "Qwen3.5_4B", "qwen35-4b-mmproj-f16.gguf");
            if (File.Exists(specific)) return specific;
            try
            {
                var modelsDir = Path.Combine(_repoRoot, "data", "models");
                if (Directory.Exists(modelsDir))
                    return Directory.GetFiles(modelsDir, "*mmproj*.gguf", SearchOption.AllDirectories).FirstOrDefault() ?? "";
            }
            catch { }
            return "";
        }

        private void SaveSettings()
        {
            try
            {
                var backend = ParseBackend(_cmbBackend.SelectedIndex);
                var lines = new[]
                {
                    "model=" + _txtModel.Text.Trim(),
                    "mmproj=" + _txtMmproj.Text.Trim(),
                    "rag24db=" + _txtRag24.Text.Trim(),
                    "ragbiodb=" + _txtRagBio.Text.Trim(),
                    "backend=" + backend.ToString().ToLowerInvariant(),
                    "gpuLayers=" + ParseGpuLayers(_cmbBackend.SelectedIndex, _cmbGpuLayers.SelectedIndex),
                    "ctx=" + _cmbCtx.SelectedItem,
                };
                File.WriteAllLines(ConfigPath, lines, new UTF8Encoding(false));
            }
            catch { }
        }

        private void SafeStatus(string text)
        {
            if (InvokeRequired) { BeginInvoke(new Action(() => _lblStatus.Text = text)); return; }
            _lblStatus.Text = text;
        }

        private void SafeLog(string text)
        {
            Debug.WriteLine(text);
        }
    }
}
