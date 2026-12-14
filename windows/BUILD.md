# Windows ARM64 host

This directory contains the native Win32 GUI launcher and its build/package script. It does not modify or replace the Android app or root `Start.bat`.

## Build and package

Run from a native Windows ARM64 PowerShell session. The build requires Visual Studio 2022 with ARM64 Clang, CMake, and Ninja, plus the Microsoft.Web.WebView2 native SDK (the SDK `build/native` directory containing `include\WebView2.h` and `arm64\WebView2Loader.dll.lib`). The script uses `C:\Temp\LocalLLMTest\WebView2Sdk\expanded\build\native` by default; pass `-WebView2SdkDirectory` or set `WEBVIEW2_SDK_DIR` to override it.

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\windows\Build-WindowsArm64.ps1 `
  -WebView2SdkDirectory 'C:\path\to\Microsoft.Web.WebView2\build\native' `
  -BuildDirectory 'C:\Temp\LocalLLMTest\build-arm64' `
  -DistributionDirectory 'C:\Temp\LocalLLMTest\package-new'
```

The script builds only the Win32 GUI host; the matching prebuilt llama.cpp runtime and HTP skels come from `windows\Signed_llama_cpp`. Runtime binaries are intentionally excluded from Git under the enterprise no-binaries policy; provision this directory from an approved internal artifact before building. That directory must include `llama-server.exe`, `llama-server-impl.dll`, the runtime DLLs, five HTP skels (v73/v75/v79/v81/v85), and `libggml-htp.cat`. The script checks ARM64 PE architecture and validates the catalog signature, then smoke-tests the packaged server's `--version` and HTP-related options. It does not compile or re-sign HTP skels and does not require the Hexagon SDK, WDK, or a PFX. `-SignedLlamaCppDirectory`, `-BuildDirectory`, `-DistributionDirectory`, `-VsDevCmd`, and `-WebView2SdkDirectory` can be overridden. Android sources and build outputs are not used or changed.

The package includes `LocalLLMTest-Windows.exe` (with the multi-size `windows\LocalLLMTest.ico` embedded) and the ARM64 `WebView2Loader.dll`, the matched signed llama.cpp runtime, root `serve.ps1`, the Windows-adjusted `index.html`, `websearch.ps1`, RAG Python source, and `Memory`/`skills` assets. It copies the default Qwen 3.5 model and matching vision projector into `models\ggml_Qwen3.5-4B-Q4_0-imatembd.gguf` and `models\qwen35-4b-mmproj-f16.gguf`; the app loads them from paths relative to the package directory. It also stages the existing history index at `data\ershisi` (SQLite DB, document embeddings, query encoder ONNX/NPU binaries, and tokenizer) and the biography index at `data\Biographies` (SQLite DB, embeddings, and metadata). Other GGUF/mmproj files, raw corpus source text, chat databases, and logs are not included. The script refuses to overwrite a non-empty distribution directory; always use a fresh path to avoid deleting or accidentally bundling user data. The packaged WebUI overlay changes the unsupported `/v1/` liveness probe to llama.cpp's `/health` endpoint and adjusts Windows launcher messaging. The generated HTML is written as UTF-8 with BOM for Windows PowerShell 5 compatibility.

## Project-local RAG NPU runtime

Windows RAG uses a separate QNNContext encoder. Provision its native ARM64 runtime into the project-local `windows\RagRuntime` folder once by running `windows\Stage-RagRuntime.py` with a compatible ARM64 Python environment that contains `qai_appbuilder`, NumPy and tokenizers. The staging script copies a slim Python base, the QNN-only AppBuilder binding and its HTP libraries, NumPy and tokenizers; it intentionally excludes Genie/GenieX files. Runtime binaries are excluded from Git under the enterprise no-binaries policy and must be provisioned from an approved internal artifact.

`Build-WindowsArm64.ps1` copies this runtime into the package as `runtime\rag-python`. Both the standalone RAG CLI and `serve.ps1` use this package-local interpreter; they do not search `LOCALAPPDATA`, QAIModelBuilder, or PATH for a QNN Python environment. The project package includes the QNN host libraries and model contexts, but still requires the OEM Qualcomm HTP driver and firmware installed on the device. `-RagRuntimeDirectory` can override the staging directory during packaging.

## Runtime and layout

Run `LocalLLMTest-Windows.exe`. On startup, the app automatically starts the packaged default Qwen model and mmproj at context 32000; after both local services report ready, it opens the main WebUI directly. If either packaged model is missing or a required port is occupied, it opens the bootstrap WebUI so the files can be selected manually. The app initializes COM as STA, checks that the Evergreen Microsoft Edge WebView2 Runtime is available, then creates an embedded WebView2 that fills the resizable window's full client area. The original WebUI remains intact: its existing settings/history sidebar stays on the left and the chat pane remains on the right. A Windows HTP model launcher card is injected at the top of the existing sidebar and uses a WebView2 postMessage bridge for native GGUF/mmproj file dialogs and Load/Stop actions; no second native sidebar is created, and the original settings and conversation history are not hidden or replaced. WebView2 profile data is kept under the package's `data\WebView2` folder.

While the default model is loading and after Stop, the embedded view shows a local placeholder. Once both the llama.cpp `/health` and WebUI `/config.json` checks succeed, the complete WebUI is navigated inside WebView2. Stop and window close terminate both launched services through a Windows Job Object; the app never opens an external browser. Engine and web service output is appended to timestamped files under the package-local `logs` folder. The engine binds to `127.0.0.1:18182` with `--device HTP0 --n-gpu-layers all --fit off`; the PowerShell WebUI binds to `127.0.0.1:18690` and points at the local API. Existing services are not reused: port conflicts fail closed. There is no auth-token setting or token in generated configuration.

Runtime needs Windows 11 ARM64, the Evergreen WebView2 Runtime, a compatible Qualcomm HTP/FastRPC driver and runtime (`libcdsprpc.dll` plus matching HTP firmware), Windows PowerShell 5.1, and the ARM64 Visual C++ runtime required by the llama.cpp DLLs if it is not already installed. The HTP skels in `Signed_llama_cpp` are covered by a catalog whose signature verifies as Microsoft Windows Hardware Compatibility Publisher. The packaging script does not enable `TESTSIGNING`, alter BCD/Secure Boot, or install certificates. A valid catalog signature alone does not prove that a particular device's driver/firmware will load the skels or that inference works; verify HTP enumeration and real inference separately. Do not weaken system security settings without the device owner's explicit consent.

### FastRPC host library (dspqueue) requirement

`ggml-hexagon.dll` resolves the symbol `dspqueue_create` from `libcdsprpc.dll` at startup. This symbol belongs to the newer DSPQueue API and is **not** present in older FastRPC 10.x libraries (e.g. `qcadsprpc8380.inf` 1.0.4188.8400, 2024-12, ~367 KB, only 39 `remote_handle_*`/`rpcmem_*` exports). If the host-side `libcdsprpc.dll` lacks it, `--list-devices` fails with `failed to dlsym dspqueue_create` / `invalid device: HTP0`, and even `--device OpenCL0` fails because hexagon backend registration aborts.

Verified working source (2026-12-14, Snapdragon X Elite X1E80100 / HONOR MagicBook Art 14): install the **Qualcomm Hexagon NPU Driver v1.3.1.0** package (X-Elite driver 30.0.225.10000) and use the `libcdsprpc.dll` it stages under:

```
C:\Windows\System32\DriverStore\FileRepository\qcnspmcdm8380.inf_arm64_*\libcdsprpc.dll
```

That DLL is ~611 KB and exports 48 symbols including all 11 `dspqueue_*` functions (`dspqueue_create`, `dspqueue_export`, `dspqueue_write`, `dspqueue_read`, `dspqueue_peek`, `dspqueue_close`, ...). It depends only on system DLLs, so it can be staged next to the runtime:

```
copy <DriverStore>\qcnspmcdm8380.inf_arm64_*\libcdsprpc.dll windows\Signed_llama_cpp_0707\libcdsprpc.dll
```

To confirm a library is suitable: it must export `dspqueue_create` (check with `dumpbin /exports` or a PE export-table read); the old `qcadsprpc8380` DLL does not. With the new DLL in place, the runtime loads the model onto `HTP0` and prints `backend=HTP0` in the warmup log. On this host the CLIP vision graph reports one unsupported `UPSCALE f32` op and falls back to CPU for that projector step (accuracy fine, slower vision encode); the LLM decoder itself runs fully on NPU (~15.9 tok/s, prompt ~78 tok/s).

## Optional user data

The build stages the checked-in history and biography indexes in the paths used by the Windows WebUI skills (`data\ershisi\ershisi.db` and `data\Biographies\Biographies.db`). `serve.ps1` creates the separate conversation-history database `data\chats.db` at runtime. The default Qwen GGUF and matching mmproj are copied to `models`; other models and raw corpus source text are not copied. `Memory\Soul.md` and `skills\*\SKILL.md` are included baseline assets and can be edited in the package.
