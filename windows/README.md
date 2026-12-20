# NPUAgent Windows（原生应用 · llama.cpp 推理）

参考 myAgent 的界面风格（深色空蓝黑 + 紫色主色、顶栏 + 左侧导航 + 滑出面板 + 聊天气泡）做的
全屏 WebView2 版本。默认启动这个 myAgent 风格界面；需要旧的「左设置 / 右对话」布局时，
运行 `NPUAgent.exe --classic` 或 `Start-NPUAgent.ps1 -Classic`。

## 默认界面（myAgent 风格）

```
┌──────────────────────────────────────────────────────────────┐
│ 顶栏  🤖 NPUAgent  llama.cpp · 模型徽章 · 时钟 · 状态灯 · 主题 │
├────────────┬─────────────────────────────────────────────────┤
│ 侧栏       │ 聊天气泡区（SSE 流式 / Thinking / 工具调用面板）  │
│ Chat +     │                                                 │
│ Skills     │                                                 │
│ Memory     │                                                 │
│ Settings   ├─────────────────────────────────────────────────┤
│ Logs       │ 输入框 · 图片附件 · 发送/停止                    │
│ 最近会话   │                                                 │
└────────────┴─────────────────────────────────────────────────┘
```

- **设置收进 Settings 滑出面板**：模型下拉、mmproj、推理后端（OpenCL/CPU/Vulkan）、
  GPU 卸载层数、上下文、加载/停止按钮、GPU 信息、温度/max_tokens/流式/工具开关。
- **桥接**：页面 `window.chrome.webview.postMessage(JSON)` → C# `AgentBridge` → `LlamaEngine` /
  `WebServer`；回复经 `window.__agentReply`，引擎状态经 `window.__agentPush`。
- **核心聊天逻辑不重写**：`windows/ui/index.html` 通过 `/agent.js` 直接加载根目录 `index.html`
  的 `<script>` 正文（工具循环 / SSE / 长期记忆注入 / 上下文裁剪 / SQLite 保存），避免两份实现漂移。
- 启动时按 `app-config.json` 自动加载模型；`autoLoad=0` 可关闭自动加载。
- 深色/浅色主题、最近会话、Skills/Memory/Logs 面板均由页面直接读 serve.ps1 的本地端点。

## 一键启动

```powershell
.\windows\Start-NPUAgent.ps1              # myAgent 风格（默认）
.\windows\Start-NPUAgent.ps1 -Classic     # 旧版左设置/右对话
```

## 旧版架构（--classic）

参考 macOS 版的「原生壳 + WebView + 本地服务 + 内嵌 llama.cpp」架构，左边设置、右边对话。

## 架构（旧版）

```
┌─────────────────────────┬──────────────────────────────────┐
│ 设置面板 (WinForms)      │ 对话主窗口 (WebView2)             │
│  - 模型 / mmproj 选择    │  http://127.0.0.1:18690/          │
│  - 推理后端 / GPU 层数   │  (复用根目录 index.html)          │
│  - 上下文 / 加载 / 停止  │                                  │
│  - 引擎状态 / 日志       │                                  │
└─────────────────────────┴──────────────────────────────────┘
         │                            │
         │ 启动/管理                   │ /v1/chat/completions
         ▼                            ▼
   llama-server.exe  ──OpenAI API──> :18181
   (ARM64 + OpenCL/Vulkan/CPU)     serve.ps1 :18690
                                   (/skills /memory /api/tool /api/chat/*)
```

## 一键启动

```powershell
.\windows\Start-NPUAgent.ps1
```

首次使用需先编译 llama.cpp（见下）。

## 推荐后端：OpenCL（实测全卸载正常、~15 t/s）

**默认且推荐 OpenCL**。2026-12-05 实测：Adreno X1-85 的 OpenCL 后端 + Qualcomm 官方
预编译 kernel，34/34 层全卸载输出完全正常，速度比 CPU 快约 7 倍（15.2 t/s vs 2.15 t/s）。
Vulkan 在 ≥4 层会乱码（见下文），所以 GPU 推理一律走 OpenCL。

三后端实测对比（同模型 `Qwen3.5-4B-Q4_0-imatembd`，同一 prompt）：

| 后端 | 卸载 | token 速度 | 输出 |
|---|---|---|---|
| **OpenCL** | **全卸载 34/34** | **15.2~15.6 t/s** | ✅ 完全正常 |
| CPU | 0 | 2.15 t/s | ✅ 正常 |
| Vulkan | 全卸载 | 12.44 t/s | ❌ 乱码 |

## NPU 后端：HTP（签名运行时）

界面「推理后端」第 4 项 **HTP · 骁龙 NPU** 使用设备上验证过的签名 llama.cpp 运行时，
把模型层全部加载到 Hexagon HTP0，不需要本地编译：

- 运行时：`windows/Signed_llama_cpp_0707/`（`llama-server.exe` + `llama-server-impl.dll`
  + `ggml-hexagon.dll` + 5 个 `libggml-htp-v*.so` skel + `libggml-htp.cat`）
- 启动参数：`GGML_HEXAGON_DEVICES=HTP0`，`--device HTP0 --n-gpu-layers all --fit off`
- 视觉编码器与文本模型共用 HTP0 会话（WebUI 配置写入 `vit_compute=HTP0`），规避 HTP1 崩溃
- `windows/Signed_llama_cpp/` 是另一套签名 DLL 集合（不含 server exe），供打包脚本选用
- 需要 Windows 11 ARM64 + OEM Qualcomm HTP/FastRPC 驱动与固件；加载失败直接报错，不回退 CPU

**实测通过（2026-12-14，X1E80100 / MagicBook Art 14）**：安装 **Qualcomm Hexagon NPU Driver v1.3.1.0**
后，把驱动目录 `C:\Windows\System32\DriverStore\FileRepository\qcnspmcdm8380.inf_arm64_*\libcdsprpc.dll`
（~611KB，导出 11 个 `dspqueue_*` 函数）复制到运行时目录，裸 `llama-server.exe` 即可把
Qwen3.5-4B GGUF 全层加载到 HTP0：文本生成 **~15.9 t/s**、prompt **~78 t/s**，多模态
（mmproj）视觉问答也正常。旧驱动 `qcadsprpc8380.inf` 的 `libcdsprpc.dll` 不含
`dspqueue_create`，会报 `failed to dlsym dspqueue_create`，换成上面的新版库即可解决。
详见 `BUILD.md`「FastRPC host library (dspqueue) requirement」。视觉编码器有一个
`UPSCALE f32` 算子在 HTP 上不支持会回退 CPU（结果正确、编码稍慢），文本解码全程在 NPU。

RAG 的 NPU 语义检索运行时在 `windows/RagRuntime/`（QNN HTP）。按 `BUILD.md` 从批准的内部
制品投放，二进制不入库；`Stage-RagRuntime.py` 可在 ARM64 Python 环境重建轻量运行时。
完整打包流程见 `BUILD.md` / `Build-WindowsArm64.ps1`。

## 从源码构建 llama.cpp（ARM64）

本机是 Snapdragon X Elite（ARM64）+ Adreno X1-85 GPU。有两套后端构建，产物各自独立：

### OpenCL（推荐）

```powershell
# 1) 一次性准备：从 Qualcomm OpenCL.dll 生成 ARM64 import lib + 下载 Khronos headers
#    OpenCL.lib 在 windows/build/opencl-arm64/OpenCL.lib（192 个 cl* 符号，llvm-dlltool 生成）
#    headers 在 windows/build/opencl-headers/OpenCL-Headers-main/CL/
# 2) 配置 + 编译
.\windows\configure_llama_opencl.ps1   # GGML_OPENCL=ON + Adreno kernels + bin kernels
.\windows\build_llama_opencl.ps1
```

configure 会自动从 Qualcomm 下载 `adreno-opencl-kernels-v0.0.15`（SHA256 校验），
编译产物在 `windows/build/llama-opencl/bin/`：`llama-server.exe`、`ggml-opencl.dll`、
`adreno-opencl-kernels.dll`。verbose 日志确认：

```
GPUOpenCL: Qualcomm(R) Adreno(TM) X1-85 GPU (16163 MiB)
offloaded 34/34 layers to GPU
ggml_opencl: loaded bin kernel library adreno-opencl-kernels.dll
ggml_opencl: device FP16 support: true / khr dot product support: true
```

### Vulkan（实验，仅 0~3 层可用）

Vulkan SDK 在 `D:\VulkanSDK\1.4.309.0`。

```powershell
.\windows\configure_llama.ps1   # CMake 配置：VS2022 ARM64 + Ninja + Vulkan
.\windows\build_llama.ps1       # 编译 llama-server.exe
```

注意：SDK 只带 x64 的 `vulkan-1.lib`，与 ARM64 目标冲突。`make_vulkan_arm64_lib.ps1`
从系统 `C:\Windows\System32\vulkan-1.dll`（ARM64）导出 246 个 `vk*` 符号，用
`llvm-dlltool` 生成 ARM64 import lib 到 `windows/build/vulkan-arm64/vulkan-1.lib`，
configure 脚本通过 `-DVulkan_LIBRARY=...` 指过去。

编译产物（`windows/build/llama-vulkan/bin/`）：`llama-server.exe`、`ggml-vulkan.dll`
（41 MB，含 Adreno Vulkan 内核）、`llama.dll`、`mtmd.dll` 等。

验证 GPU 识别：

```powershell
.\windows\build\llama-vulkan\bin\llama-server.exe --list-devices
# Vulkan0: Qualcomm(R) Adreno(TM) X1-85 GPU (20259 MiB, 20259 MiB free)
```

## ⚠ Adreno Vulkan 层数临界点（实测 2026-12-04）

Vulkan 后端能编译、能加载模型、GPU 设备识别正确。用同一模型 + 同一英文 prompt
（`ggml_Qwen3.5-4B-Q4_0-imatembd.gguf`，`1+1=?`）逐层扫描 `ngl`，得到精确临界点：

| GPU 卸载层数 `-ngl` | 输出 | 96 token 耗时 |
|---|---|---|
| 0（纯 CPU） | ✅ 正常 | ~46 s |
| 1 / 2 / 3 | ✅ 正常（英文推理链，无乱码） | 30~40 s |
| 4 | ❌ 乱码（字符错位、重复 `7 7 7`） | ~34 s |
| 8 / 12 / 16 | ❌ 乱码 | 20~24 s |
| -1（全卸载） | ❌ 乱码（`ود` `幣` `ascus` 等） | 12~14 s |

**结论**：不是「Vulkan 完全不可用」，而是 **`-ngl >= 4` 时 Adreno Vulkan 算子计算错乱**
（非精度损失，是权重/缓存错读）。`-ctk/-ctv f32`、`--no-op-offload`、`--flash-attn off`
均无法解决高层数乱码。

Vulkan 后端仅在界面上作为「实验」保留，供复现对比；**GPU 推理请选 OpenCL**。
若后续 Adreno Vulkan 驱动修复，可再放开层数。

> 复现脚本（gitignored）：`logs/gpu_probe.py`、`logs/gpu_scan_layers.py`、`logs/gpu_precise.py`，
> 结果在 `logs/gpu_precise_result.json`。判据：纯英文问答中出现 CJK/阿拉伯文/重复子串即判乱码。
> OpenCL 实测脚本：`logs/opencl_probe.py`，结果 `logs/opencl_probe_result.json`。

## 文件

| 文件 | 作用 |
|---|---|
| `ui/index.html` | **myAgent 风格界面**（深色主题 + 侧栏 + 滑出面板 + 桥接脚本） |
| `src/AgentForm.cs` | 全屏 WebView2 宿主，加载 `/agent`，WebMessage 桥接 |
| `src/AgentBridge.cs` | JS ↔ 引擎控制的 JSON 桥（加载/停止模型、模型列表、日志、设置） |
| `src/MainForm.cs` | 旧版左设置 + 右 WebView2 界面（`--classic`） |
| `src/LlamaEngine.cs` | llama-server 子进程管理（OpenCL/Vulkan/CPU 三后端切换、健康检查） |
| `src/WebServer.cs` | serve.ps1 子进程 + config.json 写入 |
| `src/Program.cs` | WinForms 入口 |
| `Start-NPUAgent.ps1` | 一键启动 |
| `configure_llama_opencl.ps1` | CMake 配置（OpenCL + Adreno kernels）← 推荐 |
| `build_llama_opencl.ps1` | 编译 OpenCL 版 llama-server |
| `configure_llama.ps1` | CMake 配置（Vulkan SDK，实验） |
| `build_llama.ps1` | 编译 Vulkan 版 llama-server |
| `make_vulkan_arm64_lib.ps1` | 从系统 ARM64 DLL 生成 Vulkan import lib |
| `BUILD.md` | HTP 版完整打包说明（签名运行时 / RAG NPU / WebUI overlay） |
| `Build-WindowsArm64.ps1` | 打包 HTP 版 Win32 GUI（含签名校验与冒烟测试） |
| `Stage-RagRuntime.py` | 在 ARM64 Python 环境重建 RAG NPU 运行时 |
| `Signed_llama_cpp_0707/` | 签名 HTP 运行时（gitignore，需单独投放） |
| `RagRuntime/` | QNN HTP 检索运行时（gitignore，需单独投放） |
| `app-config.json` | 用户设置（gitignore，不入库）；`backend=opencl\|cpu\|vulkan\|htp` |
