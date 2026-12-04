# LocalLLMTest

本地运行的**端侧多模态大模型（LLM + VLM）测试与 WebUI**，把推理完全放在本机/本机的 NPU 上，数据不出设备。项目提供两种形态：

- **Windows 端**：GenieX CLI + PowerShell WebUI（`Start.bat` 一键启动）
- **Android 端**：原生 llama.cpp + Hexagon HTP（NPU）的独立 App（`com.idea2realSoft.NPUAgent`）
- **iOS 端**：Swift App + WKWebView + llama.cpp Metal GPU 后端（`com.idea2realSoft.NPUAgent`）
- **macOS 端**：Swift App + WKWebView + llama.cpp Metal GPU 后端（`com.idea2realSoft.NPUAgentMac`，Apple Silicon 原生 arm64）

四端共用同源聊天 WebUI（`index.html`），界面与交互一致。默认模型为 `unsloth/Qwen3.5-4B-GGUF:Q4_0`（VLM，支持图片）。

---

## ✨ 已实现功能

### 对话与推理
- **OpenAI 兼容接口**：`/v1/chat/completions`、`/v1/models`、`/health`，可直接对接任何 OpenAI SDK
- **真·流式输出（SSE）**：逐字到达即渲染，支持中途「停止」；服务端关闭自动 gzip，避免整段缓冲
- **思考链 / reasoning**：区分 `think` 与正文，独立折叠展示
- **工具调用（tool_calls）**：原生 `tools` 参数优先，不兼容时自动降级为提示词式 `<tool_call>` 并重试
- **上下文预算管理**：长对话按 token 估算自动裁剪历史，限制预填充长度，防止长提示阻塞首字
- **可调参数**：模型、temperature、max_tokens、上下文窗口、流式开关、工具开关；设置本地持久化

### 多模态
- **图片输入**：上传 / 粘贴 / 按文件名或路径自动读取本地图片，缩放后送 VLM
- **VLM 专用配置**：Windows 端 `VIT_COMPUTE=HTP0`，视觉编码器与文本模型共用 NPU 会话，规避 HTP1 崩溃
- **mmproj 配对**：Android 端可导入 `mmproj` 投影文件启用视觉（如 Qwen3.5-4B）

### 工具（Windows WebUI / Android App 均可用，能力略有差异）
| 工具 | Windows | Android | 说明 |
|---|:---:|:---:|---|
| `web_search` | ✅ | ✅ | 多引擎并行（Bing / DuckDuckGo / 百度）合并排序 |
| `webfetch` | ✅ | — | 读取指定 URL 网页 |
| `history_search` | ✅ | ✅ | 《二十四史》全文检索（约 7.6 万段文言文） |
| `biography_search` | ✅ | ✅ | 本地人物传记检索（近现代人物） |
| `exec` | ✅ | — | 执行本机 cmd 命令 |
| `read` / `write` / `edit` / `glob` / `grep` | ✅ | — | 本地文件读写与检索 |
| `calculator` / `get_current_time` | ✅ | ✅ | 计算器与时间 |
| `create_skill` | — | ✅ | 创建/更新 Android 端用户自定义 Skill（保存在 App 私有 `files/skills/`，按触发词注入） |
| `mail` | — | ✅ | Android 端内嵌 Python 邮件工具（Gmail / 163，SMTP/IMAP 收发、搜索、附件） |
| `run_python` / `python_probe` | — | ✅ | Android 端内嵌 CPython 3.13（仅标准库）执行短脚本 / 环境诊断 |

> Android 端 `history_search` / `biography_search` 走 FTS5（不支持时回退 LIKE），无桌面端 NPU 向量语义重排。
> Android 端 `mail` / `run_python` 默认关闭，需工具栏勾选「允许 Python / 邮件工具」；`mail` 集成 `Systools/mail` 的 `gmail_tool.py` / `mail163_tool.py`（字节级未改动），适配层见 `mail_bridge.py`。详见 `docs/python-integration-plan.md`。

### 检索增强（RAG）
- **二十四史混合检索**：NPU（QNN HTP）bge 向量语义 + SQLite FTS5 关键词，常驻 Python 服务，首次加载 QNN 上下文后查询约 40 ms
- **人物传记检索**：单 PDF 构建 contentless FTS5 索引
- 索引与语料放在 `data/`，均为 git-ignored（需自行导入）

### 长期记忆与会话
- **长期记忆**：每次发送前同时读取 `Memory/Soul.md`（身份/准则）与 `Memory/memory.md`（任务上下文/进度），改文件即时生效；两份都注入系统提示
- **工作日志**：每次用户指令与助手回复自动追加到 `Memory/worklog/YYYY-MM-DD.md`，可用 `read` 工具按 `Memory/worklog/...` 路径查看
- **自定义 Skill（Android）**：内建 `create-skill` 技能会指导模型调用 `create_skill` 工具，把技能写入 App 私有 `files/skills/`；`/skills` 会合并内嵌技能与用户技能，后续对话按 `match`/`tags` 触发词自动注入
- **会话持久化（Windows）**：SQLite 保存对话与消息（含 thinking、image、tool_calls、stats），支持会话列表与历史恢复

### 性能观测
- 每条回复末尾展示实测指标：**模型 TTFT、首字到达时间、Prefill tok/s、Decode tok/s、端到端 tok/s、总耗时、token 数**
- llama.cpp 在 SSE 末帧返回 `timings` 对象，前端直接读取，无估算（仅缺失时回退到自算）

---

## 📱 支持平台与设备

### Android App
| 项目 | 要求 |
|---|---|
| 架构 | **仅 ARM64（`arm64-v8a`）**，无 32 位 / x86 包 |
| 系统版本 | `minSdk 28`（Android 9）起，`targetSdk 35` |
| NPU | **必须有 Hexagon HTP（CDSP）**：模型只加载到 NPU `HTP0`，**无 CPU 回退**；加载失败直接报错 |
| CPU 基线 | 编译面向 Snapdragon 8 Elite 级（ARM v8.6-A + FP16 + dotprod + i8mm），启用 KleidiAI 加速核 |
| 实测设备 | 小米 15 系列（`2509FPN0BC`，代号 popsicle，HyperOS V816），v0.0.13 安装与启动验证通过 |

**支持品牌**：三星、小米、OPPO、vivo、荣耀、一加、iQOO、realme 等主流安卓厂商的旗舰机型。

**明确支持的骁龙芯片**：

| 芯片型号 | 市场名称 | 中文名 |
|---|---|---|
| SM8750 | Snapdragon 8 Elite | 骁龙 8 至尊版（第四代） |
| SM8845 | Snapdragon 8 Gen 5 | 第五代骁龙 8 |
| SM8850 | Snapdragon 8 Elite Gen 5 | 第五代骁龙 8 至尊版 |
| SM8950 | Snapdragon 8 Elite Gen 6 | 第六代骁龙 8 至尊版（2nm） |
| SM8975 | Snapdragon 8 Elite Extreme Gen 6 | 第六代骁龙 8 超级至尊版（2nm） |

> **未来的所有旗舰手机**：本 App 走高通 Hexagon HTP 通用后端（llama.cpp ggml-htp），不绑定特定芯片。只要新旗舰搭载带 HTP 的骁龙平台（含后续 8 Elite / 8 Gen 系列及 2nm 及更新工艺迭代），即可运行；新芯片只需更新对应 HTP 后端库，无需改动上层逻辑。非骁龙或无 HTP 的设备**无法运行**（无 CPU fallback）。安装需开启「开发者选项 → USB 安装」。

### iOS App
| 项目 | 要求 |
|---|---|
| 系统版本 | iOS 16.4 起 |
| 架构 | `arm64`（iPhone / iPad） |
| 推理后端 | llama.cpp Metal GPU（GGML_METAL + 内嵌 shader），**非 Apple Neural Engine**；GGUF 与 mmproj 可直接复用 Android 端文件 |
| 运行形态 | 单进程：WKWebView + 本机 :18690 WebUI + :18181 OpenAI 兼容代理 + :18182 llama-server 线程 |
| 编译验证 | Xcode 27.2 / Swift 6.4.2，模拟器 Release 构建通过 |

### macOS App
| 项目 | 要求 |
|---|---|
| 系统版本 | macOS 12.0 起 |
| 架构 | Apple Silicon 原生 `arm64`（Metal GPU） |
| 推理后端 | llama.cpp Metal GPU（GGML_METAL + 内嵌 shader），**非 Apple Neural Engine**；GGUF / mmproj 与 Android / iOS 通用 |
| 运行形态 | 单进程：WKWebView + 本机 `:28690` WebUI + `:28181` OpenAI 兼容代理 + `:28182` llama-server 线程；端口可用 UserDefaults `ui_port` / `api_port` / `engine_port` 覆盖 |
| 数据目录 | `~/Library/Application Support/NPUAgent/`（不污染 `~/Documents`） |
| 签名 | 默认 ad-hoc 签名（`CODE_SIGN_IDENTITY=-`），本机直接运行即可 |

### Windows 端
- **ARM64 Windows（Windows on Snapdragon）**：依赖 GenieX CLI 的 QNN HTP NPU 运行时
- 需安装 GenieX CLI（`geniex`）、PowerShell 5+、curl
- RAG 的 NPU 编码需要 ARM64 Python venv（含 `qai_appbuilder`）；无索引时自动降级为 `rag=disabled`，不影响启动

---

## ⚡ 性能

> **口径**：tok/s 为运行时实测值，取决于设备、模型与量化精度，App 在每条回复后直接显示，此处不写死任何吞吐数字。以下为源码/构建中可核对的工程数据，均标注出处。

| 指标 | 数值 | 出处 / 时间 |
|---|---|---|
| 默认上下文窗口 | 32K（`nctx=32000`） | `Start.bat:12`（仓库文件） |
| Android 预填充上限 | 6144 tokens（防长对话无首字） | `index.html:495`（Android assets） |
| 模型首次加载 | 10–60 s | `Start.bat:68` 注释 |
| RAG 查询延迟 | QNN 上下文首次加载约 3 s，之后约 **40 ms/次** | `serve.ps1:238` 注释 |
| RAG 索引体积 | 877 MB → **163 MB** | git commit `3d36a85`（2026-11-17） |
| RAG 常驻内存 | 659 MB → **200 MB**（tokenizer 替代 transformers、懒加载 QNN、fp16 mmap 向量） | git commit `3d36a85`（2026-11-17） |
| 24 史语料规模 | 约 7.6 万段文言文 | `index.html` 工具描述（仓库文件） |
| 完整编译（含 native/HTP） | **BUILD SUCCESSFUL，4 分 38 秒**（仅 SDK 头文件 warning） | `logs/build_20261130_sdk.log`（2026-11-30） |
| Kotlin 增量编译（SSE 修复） | 14 s（native up-to-date） | `logs/build_sse_fix.log`（2026-11-30） |

性能优化手段：`GGML_HEXAGON=ON`（HTP0 NPU）、`GGML_CPU_KLEIDIAI=ON`、`GGML_OPENMP=OFF`、单进程常驻推理服务、推理服务独立进程（`:llm`）避免阻塞 UI。

---

## 🚀 快速开始

### Windows（一键）
1. 安装 GenieX CLI 并确保 `geniex` 在 PATH（或 `%LOCALAPPDATA%\GenieX CLI\geniex.exe`）
2. 双击 `Start.bat`，脚本依次完成：检查/拉取模型 → 启动 GenieX 服务（`:18181`）→ 预热模型 → 启动 WebUI（`:18690`）→ 预热 NPU 检索
3. 浏览器打开 `http://127.0.0.1:18690/`

首启会自动 `geniex pull unsloth/Qwen3.5-4B-GGUF:Q4_0 --model-type vlm`。

### Android（源码编译）
1. 准备 JDK 17、Android SDK（Platform 36 / NDK 29.0.13113456 / CMake 3.31.6）、Hexagon SDK 6.7.0.0
2. 设置环境变量：
   ```bash
   export HEXAGON_SDK_ROOT=/path/to/Hexagon_SDK/6.7.0.0
   export HEXAGON_TOOLS_ROOT=$HEXAGON_SDK_ROOT/tools/HEXAGON_Tools/21.0.04
   ```
3. 初始化 submodule：`git submodule update --init --recursive`
4. 编译：
   ```bash
   cd android && ./gradlew assembleDebug
   ```
5. 产物：`android/app/build/outputs/apk/debug/LMTest.apk`（文件名固定，无版本后缀；`arm64-v8a` 单架构）
6. 安装：`adb install -r LMTest.apk`（旧签名版需先卸载；小米需开启「USB 安装」）

   > Android 以 `applicationId`（`com.idea2realSoft.NPUAgent`）+ 签名证书判定应用身份，**与 APK 文件名无关**。只要这两者不变，改名的 APK 仍是同应用升级，导入的模型、设置、会话等 App 私有数据全部保留，不需要重建环境。

### iOS（Xcode 源码编译）
1. 准备 Xcode 15+（含 Command Line Tools）、CMake ≥ 3.28、XcodeGen
2. 初始化 submodule：`git submodule update --init --recursive`
3. 一键构建模拟器版：
   ```bash
   ./ios/Scripts/build.sh simulator     # 自动构建 llama.cpp Metal 静态库 + 生成 Xcode 工程 + 编译 App
   ```
   产物：`ios/build/DerivedData/Build/Products/Release-iphonesimulator/NPUAgent.app`
4. 真机版（需配置签名团队）：
   ```bash
   DEVELOPMENT_TEAM=XXXXXXXX ./ios/Scripts/build.sh device
   ```
5. 手动路径：先 `./ios/Scripts/build_llama_ios.sh all` 生成 `ios/build/llama-libs/`，再用 Xcode 打开 `ios/NPUAgent.xcodeproj` 直接 Run/Archive。
6. 若需重新生成工程：`xcodegen generate --spec ios/project.yml`。

模型、mmproj、RAG 库通过 App 顶部工具栏导入到沙盒 `Documents/`；Demo 不依赖 Desktop 端服务。

### macOS（Apple Silicon，源码编译）
1. 准备 Xcode 15+（含 Command Line Tools）、CMake ≥ 3.28、XcodeGen；初始化 submodule：`git submodule update --init --recursive`
2. 一键构建并启动：
   ```bash
   ./macos/Scripts/build.sh run     # 自动构建 llama.cpp Metal 静态库 + 生成工程 + 编译 + open
   ```
   只构建不启动：`./macos/Scripts/build.sh`
3. 产物：`macos/build/DerivedData/Build/Products/Release/NPUAgent.app`
4. 端口：macOS 默认 `:28690` / `:28181` / `:28182`，避免与本机 Python/Windows WebUI 的 `:18690` 冲突；如需改回标准端口：
   ```bash
   defaults write com.idea2realSoft.NPUAgentMac ui_port -int 18690
   defaults write com.idea2realSoft.NPUAgentMac api_port -int 18181
   defaults write com.idea2realSoft.NPUAgentMac engine_port -int 18182
   ```
   然后重启 App。
5. 模型 / mmproj 通过顶部工具栏导入；也可直接放到 `~/Library/Application Support/NPUAgent/models/`。
6. 诊断接口：`http://127.0.0.1:28690/api/engine/status`、`POST /api/engine/load`、`POST /api/engine/smoke`。

### 模型导入（Android）
App 内点「导入 GGUF」选主模型、`导入 mmproj` 选视觉投影文件。文件经系统文件选择器复制到 App 私有目录 `files/models/`（非 root 无法直接 adb 推送）。主模型 + mmproj 配对示例：`ggml_Qwen3.5-4B-Q4_0-imatembd.gguf` + `qwen35-4b-mmproj-f16.gguf`。

---

## 📁 目录结构

```
LocalLLMTest/
├── index.html          # Windows WebUI（聊天前端）
├── serve.ps1           # WebUI 服务 + SQLite 会话 + 本地工具（:18690）
├── Start.bat           # 一键启动（GenieX + WebUI + RAG 预热）
├── websearch.ps1       # 多引擎联网搜索
├── watch-geniex.ps1    # GenieX 日志看门狗
├── android/            # Android App（Kotlin + llama.cpp JNI）
├── ios/                # iOS App（Swift + WKWebView + llama.cpp Metal）
│   ├── NPUAgent.xcodeproj / project.yml
│   ├── NPUAgent/        # App / Server / Engine / Tools / Storage / Resources
│   ├── Config/iOS.xcconfig
│   └── Scripts/         # build.sh / build_llama_ios.sh
├── macos/              # macOS App（Swift + WKWebView + llama.cpp Metal，复用 ios/ 的共享层）
│   ├── NPUAgentMac.xcodeproj / project.yml
│   ├── NPUAgent/        # App（AppKit 适配）/ Supporting / Resources
│   ├── Config/macOS.xcconfig
│   └── Scripts/         # build.sh / build_llama_macos.sh
│   └── app/src/main/
│       ├── assets/index.html   # 端内 WebUI（与 Windows 版同源）
│       ├── assets/skills/       # history24-search / Biographies-search / create-skill
│       ├── cpp/                # llama_android.cpp + CMakeLists（HTP0）
│       └── java/.../           # MainActivity / InferenceService / EngineController
├── third_party/llama.cpp       # llama.cpp submodule（v1.0.0-411-ge0f884d40）
├── rag/                # RAG 索引构建 / 查询 / NPU 编码 / 常驻服务
├── skills/             # biography-search / history24-search 技能
├── Memory/             # Soul.md / memory.md / worklog/YYYY-MM-DD.md（长期记忆与工作日志）
├── data/               # 模型与索引（git-ignored）
└── logs/               # 构建与运行日志（git-ignored）
```

---

## 🔧 技术栈与版本

- 版本：**v0.1.8**（versionCode 22，git tag `v0.1.8`，未发布）
- 推理后端：Windows = GenieX CLI（QNN HTP）；Android = llama.cpp `e0f884d40` + ggml Hexagon HTP（`HTP0`）
- Android：Kotlin / JVM 17 / NanoHTTPD 2.3.1（loopback 代理）/ OkHttp 4.12
- iOS：Swift 5 / UIKit + SwiftUI / WKWebView / llama.cpp `e0f884d40` + Metal（GGML_METAL + 内嵌 shader）/ XcodeGen 2.49
- macOS：Swift 5 / AppKit + SwiftUI / WKWebView / llama.cpp `e0f884d40` + Metal（GGML_METAL + 内嵌 shader）/ XcodeGen 2.49，arm64 原生
- 默认模型：`unsloth/Qwen3.5-4B-GGUF:Q4_0`（GGUF，VLM）

## ⚠️ 已知限制

- Android 端为 NPU-only，无 CPU 回退；非骁龙 HTP 设备不可用
- 仅提供 ARM64 APK
- iOS 端走 Metal GPU（非 ANE），不支持 Android 的 Hexagon HTP 设备参数；无 Python/邮件/沙盒 Shell 工具，RAG 仅关键词检索
- iOS 真机构建需要 Apple 开发者签名；`build.sh device` 通过 `DEVELOPMENT_TEAM` 传入团队 ID
- macOS 版当前只产出 Apple Silicon（arm64）原生包；Intel Mac 未适配。默认使用 `:28690/:28181/:28182` 独立端口，避免与桌面 Python WebUI 冲突；WebUI 从 `/config.json` 动态读取 API 地址。
- 模型、RAG 索引、个人记忆与工作日志（`Memory/Soul.md`、`Memory/memory.md`、`Memory/worklog/`）不纳入版本控制；Android 端从内嵌模板首次生成到 App 私有 `files/Memory/`
- Windows 端工具 `exec` 可执行本机命令，仅建议在可信本地环境启用
