using System;
using System.Windows.Forms;

namespace NPUAgentWin
{
    internal static class Program
    {
        [STAThread]
        private static void Main(string[] args)
        {
            Application.SetHighDpiMode(HighDpiMode.SystemAware);
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            // 默认启动 myAgent 风格的全屏 WebUI；--classic 切回旧的左设置/右对话布局。
            var classic = args != null && Array.Exists(args, a => string.Equals(a, "--classic", StringComparison.OrdinalIgnoreCase));
            Application.Run(classic ? (Form)new MainForm() : new AgentForm());
        }
    }
}
