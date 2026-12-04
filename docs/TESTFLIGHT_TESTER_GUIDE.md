# NPUAgent iOS 测试版 · 朋友安装指南

> 版本：0.4.1 (build 3) · 分发方式：TestFlight 外部测试 · 更新：2026-12-04

## 一、安装 TestFlight 版 NPUAgent

### 前置条件
- iPhone 或 iPad，系统 **iOS / iPadOS 16.4 及以上**
- 一个 Apple ID（你收到邀请时用的那个邮箱）
- 手机能访问 App Store（TestFlight App 需要从 App Store 下载）

### 安装步骤
1. 在 App Store 搜索并安装 **TestFlight**（Apple 官方 App，白色图标、蓝色飞行测试标志）。
2. 你会收到一封来自 **TestFlight / App Store Connect** 的邮件，标题类似
   “Invitation to Test NPUAgent” 或 “你受邀测试 NPUAgent”。
3. 用手机打开邮件，**点击邮件里的 “View in TestFlight” / “在 TestFlight 中查看”** 按钮
   （邮件必须在手机上打开，电脑浏览器里的链接无法直接唤起）。
4. 在 TestFlight 里点 **“接受（Accept）” → “安装（Install）”**，等待安装完成。
5. 桌面上出现 **NPUAgent** 图标即可打开。

> ⚠️ 收不到邮件？检查垃圾邮件箱；确认邮件里的 Apple ID 和你手机登录的 Apple ID 一致。
> 也可以让分发者在 App Store Connect 里重新发送邀请。

## 二、导入模型（**必做，否则 App 无法对话**）

NPUAgent 是一个**纯本地运行**的 AI 助手，**App 本身不包含模型文件**。不导入模型的话，
打开后只会显示“服务在运行，但没有找到模型”。

### 需要两个文件（约 2–3 GB）
| 文件 | 作用 | 是否必需 |
|---|---|---|
| `ggml_Qwen3.5-4B-Q4_0-imatembd.gguf`（Qwen3.5-4B 主模型） | 对话主体 | ✅ 必需 |
| `qwen35-4b-mmproj-f16.gguf`（视觉投影） | 识图/多模态 | 可选，但建议一起导入 |

### 导入步骤
1. 先把两个 `.gguf` 文件下载到手机。方式任选：
   - 用 Safari 下载（会存到「文件」App 的“下载”目录）；
   - 用电脑通过 AirDrop / iCloud 云盘 / 数据线传到手机「文件」App。
2. 打开 NPUAgent，点击界面上的 **“导入 GGUF”** 按钮。
3. 在弹出的文件选择器里，找到并选中主模型 `.gguf` 文件，点“打开”。
4. （可选）同样方式导入 `mmproj` 文件——文件名里带 `mmproj` 的会被自动识别为视觉投影。
5. App 顶部会显示 “GGUF：xxx · mmproj：xxx”，说明导入成功。

### 开始使用
- 导入后 App 会自动加载模型，首次加载约需 10–30 秒（取决于机型）。
- 模型完全在手机本地运行，**不需要联网、不需要注册账号、不上传任何数据**。
- 切到后台后 App 会继续保活（用了零音量音频 + 后台任务），不会一退到后台就被杀掉。

## 三、常见问题

**Q：导入模型后点对话没反应 / 崩溃？**
A：确认机型内存足够（建议 6GB+），Qwen3.5-4B Q4 约需 3–4GB 内存。
   关闭其他大型 App 后重试。App 已限制上下文为 8192，长对话仍可能吃紧。

**Q：能识别图片吗？**
A：只有导入了 `mmproj` 视觉投影文件才行，且必须用配套的 Qwen3.5-4B 主模型。

**Q：TestFlight 提示“此版本已过期”？**
A：TestFlight 构建版有效期 90 天（到 2027-03-04）。过期后让分发者上传新构建即可。

**Q：beta 版不能更新到正式版？**
A：这是测试版，正式上架后需要重新安装 App Store 版本。

## 四、反馈问题
遇到崩溃或异常，请把以下信息发给分发者（tuishoudao@gmail.com）：
- 手机型号 + iOS 版本
- 问题复现步骤
- 崩溃时的截图或 TestFlight 里“反馈”功能发送的日志
