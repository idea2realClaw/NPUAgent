using System;
using System.Drawing;
using System.Windows.Forms;

namespace NPUAgentWin
{
    /// <summary>
    /// 引擎日志查看器：可选择/复制的多行文本框，窗体可调整大小，支持实时刷新与保存。
    /// 用于替代不可复制、不可缩放的 MessageBox。
    /// </summary>
    internal sealed class LogViewerForm : Form
    {
        private readonly Func<string> _getLog;
        private readonly TextBox _txt;
        private readonly CheckBox _chkFollow;
        private readonly Timer _timer;
        private string _lastText = null;

        public LogViewerForm(Func<string> getLog, string title = "引擎日志")
        {
            _getLog = getLog;
            Text = title;
            StartPosition = FormStartPosition.CenterParent;
            MinimumSize = new Size(560, 360);
            Size = new Size(1000, 680);
            BackColor = Color.FromArgb(248, 249, 252);
            ShowInTaskbar = false;

            var toolbar = new Panel { Dock = DockStyle.Top, Height = 48, Padding = new Padding(10, 8, 10, 8), BackColor = Color.White };
            var btnCopy = new Button { Text = "复制全部", Dock = DockStyle.Left, Width = 96, Height = 30, FlatStyle = FlatStyle.Flat, Font = new Font("Segoe UI", 9f) };
            btnCopy.Click += (s, e) =>
            {
                try { Clipboard.SetText(_txt.Text); }
                catch { MessageBox.Show(this, "复制失败，请手动选择文本复制。", "提示"); }
            };
            var btnSave = new Button { Text = "保存到文件…", Dock = DockStyle.Left, Width = 110, Height = 30, FlatStyle = FlatStyle.Flat, Font = new Font("Segoe UI", 9f) };
            btnSave.Click += (s, e) => SaveToFile();
            var btnRefresh = new Button { Text = "刷新", Dock = DockStyle.Left, Width = 70, Height = 30, FlatStyle = FlatStyle.Flat, Font = new Font("Segoe UI", 9f) };
            btnRefresh.Click += (s, e) => RefreshLog(force: true);
            _chkFollow = new CheckBox { Text = "自动滚动到最新", Checked = true, Dock = DockStyle.Right, AutoSize = false, Width = 150, Height = 30, Font = new Font("Segoe UI", 9f) };
            toolbar.Controls.Add(_chkFollow);
            toolbar.Controls.Add(btnRefresh);
            toolbar.Controls.Add(btnSave);
            toolbar.Controls.Add(btnCopy);

            _txt = new TextBox
            {
                Dock = DockStyle.Fill,
                Multiline = true,
                ReadOnly = true,
                WordWrap = false,
                ScrollBars = ScrollBars.Both,
                Font = new Font("Consolas", 9f),
                BackColor = Color.White,
                BorderStyle = BorderStyle.FixedSingle,
                ShortcutsEnabled = true,   // 允许 Ctrl+A / Ctrl+C 与默认右键复制菜单
            };
            Controls.Add(_txt);
            Controls.Add(toolbar);

            _timer = new Timer { Interval = 1000 };
            _timer.Tick += (s, e) => RefreshLog(force: false);
            _timer.Start();

            FormClosing += (s, e) => _timer.Stop();
            RefreshLog(force: true);
        }

        private void RefreshLog(bool force)
        {
            string text;
            try { text = _getLog() ?? ""; }
            catch { return; }
            if (!force && text == _lastText) return;
            _lastText = text;

            // 保留用户手动选中的位置（复制时不打断）；否则可选自动滚到底部。
            bool hadSelection = _txt.SelectionLength > 0;
            int selStart = _txt.SelectionStart, selLen = _txt.SelectionLength;
            _txt.Text = text;
            if (hadSelection && selStart < text.Length)
            {
                _txt.SelectionStart = selStart;
                _txt.SelectionLength = Math.Min(selLen, text.Length - selStart);
            }
            else if (_chkFollow.Checked)
            {
                _txt.SelectionStart = text.Length;
                _txt.ScrollToCaret();
            }
        }

        private void SaveToFile()
        {
            using (var sfd = new SaveFileDialog
            {
                Filter = "日志文件|*.log|文本文件|*.txt",
                FileName = "npuagent-engine.log",
            })
            {
                if (sfd.ShowDialog(this) != DialogResult.OK) return;
                try
                {
                    System.IO.File.WriteAllText(sfd.FileName, _txt.Text, new System.Text.UTF8Encoding(false));
                    MessageBox.Show(this, "已保存到 " + sfd.FileName, "保存日志", MessageBoxButtons.OK, MessageBoxIcon.Information);
                }
                catch (Exception ex) { MessageBox.Show(this, "保存失败: " + ex.Message, "保存日志", MessageBoxButtons.OK, MessageBoxIcon.Error); }
            }
        }
    }
}
