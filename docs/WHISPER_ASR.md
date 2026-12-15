# NPUAgent 端侧语音识别（whisper.cpp + Vulkan/Adreno）

录音按钮位于顶栏轨迹分析图标左侧。按下开始录音，再按停止 → 后台 whisper.cpp 转写 → 文字存入
`/sdcard/NPUAgent/recording/Rec_YYYY_MM_DD_N.txt`，同时把文字回填到输入框。

## 为什么是 Vulkan，不是 OpenCL / HTP

- **OpenCL**：真机实测（小米 canoe / Android 17，普通 App 主进程 clns namespace）无法 dlopen 厂商
  `libOpenCL.so`（裸名 not found；`/vendor/lib64/libOpenCL.so` 被 namespace 拒绝），无 root、SELinux
  Enforcing，无法绕过。见 `android/app/src/main/cpp/opencl_probe.cpp` 探针与 2026-12-15 工作日志。
- **HTP**：项目 llama.cpp 走 Hexagon HTP，但 whisper.cpp 的 ggml 暂无 HTP 后端。
- **Vulkan**：`libvulkan.so` 是 NDK 公开库，App 可 dlopen；真机探针确认能拿到 Adreno GPU。故采用
  ggml 的原生 Vulkan 后端（`libggml-vulkan.so`），实测 `backend:"vulkan"` 生效。

## 模型

`ggml-medium-q5_0.bin`（539,212,467 字节），放在 `/sdcard/NPUAgent/models/`，由用户通过 SAF 授权的工作目录提供，
**不打包进 APK**。首次识别时 `WhisperAsr` 把它从 SAF 复制到 app-private `filesDir` 缓存，后续复用。

## 后端：默认 CPU（重要，2026-12-15 修复）

**默认用 CPU 后端，不要用 Vulkan。** 真机（小米 popsicle / 骁龙 Adreno）实测 Vulkan 识别 medium-q5_0
输出**多语言乱码**（`其實 th - benefit chick`、`단tt ... 휠-`、`Oми - - on`），而 WAV（16kHz/16bit/单声道、
清晰人声）与模型（三处 MD5 均为 `3bb99a2f...`）都完好。根因是 whisper.cpp 内置 ggml 的 Vulkan 后端
**已知 bug**（[llama.cpp#25734](https://github.com/ggml-org/llama.cpp/issues/25734)）：Adreno 等
`subgroupSize=128` 设备上 warptile 的 `WM > BM` 违反隐式不变量，medium/large matmul tile（m>32 且 n>32）
结果错误 → logits 变噪声；CPU 后端对同一模型正确。

- `whisper_jni.cpp` 的 `transcribe()` 增加 `jboolean use_gpu` 参数；`WhisperAsr` 里 `@Volatile useGpu=false`
  默认 CPU，`setUseGpu(true)` 可显式切回 Vulkan（等上游修复后用）。返回 JSON 的 `backend` 字段反映真实后端。
- 诊断证据与样本见 `logs/asr_samples/Rec_2026_12_15_{2,3,4}.{wav,txt}`（Vulkan 乱码）与工作日志。
- medium-q5 在 CPU 上更慢（约 1–3 分钟），首次含模型 I/O；换取识别正确。

## so 产物与符号隔离（关键）

whisper 独立交叉编译（见下）产出 5 个 so，放在 `android/app/src/main/jniLibs/arm64-v8a/`：

| so | 来源 | 说明 |
|---|---|---|
| `libwhisper.so` | whisper.cpp | whisper 核心 C API |
| `libwgml.so` / `libwgml-base.so` / `libwgml-cpu.so` / `libwgml-vulkan.so` | ggml 1.2.0 | **改名自 libggml\*** |
| `libwhisper_asr.so` | `cpp/whisper_jni.cpp` | JNI 桥，NEEDED 指向上面 5 个 |

**为什么 ggml 要改名**：主工程的 llama.cpp 也产出 `libggml.so` / `libggml-cpu.so`（不同版本、ABI 不兼容，
且已在 APK 里）。若 whisper 的同名 so 直接进 jniLibs 会覆盖它们，导致 NPU 文本推理崩溃。
处理方式：把 whisper 系 so 里的 `libggml` 字节串**等长替换**为 `libwgml`（7→7 字节，原地改 ELF 的
SONAME/NEEDED），文件同步改名。`libwhisper` 无冲突，保持原名。
JNI so 链接时也要 `-lwgml -lwgml-vulkan -lwgml-cpu -lwgml-base`。

## 重建 whisper so（Windows + NDK r29 + Vulkan SDK）

whisper.cpp 源码：`third_party/whisper.cpp`（v1.9.6）。toolchain：`android-vulkan-toolchain.cmake`。
Vulkan SDK：`D:/VulkanSDK/1.4.309.0`。host shader-gen 用 MSVC（见 `host-toolchain-msvc.cmake`）。

两个 Windows 交叉编译坑（都已在 toolchain/host-toolchain 中固化）：
1. `ExternalProject` 子构建用 `${CMAKE_BINARY_DIR}` 拼 `-DCMAKE_INSTALL_PREFIX`，相对 `-B` 会解析成带反斜杠的
   路径 → Windows 下反斜杠被当转义符导致 `/P` 解析错误。**必须用全正斜杠绝对路径 `-B`**。
2. 子构建 Ninja 的 `CMAKE_MAKE_PROGRAM` 为空 → 在 host-toolchain 里用 `set(... CACHE FILEPATH "" FORCE)` 强制写入。
3. ggml-vulkan 需要 C++ 头 `vulkan/vulkan.hpp`（NDK 只有 C 头），toolchain 里加
   `-isystem ${VULKAN_SDK}/Include`。

配置命令（PowerShell，先设 MSVC 的 INCLUDE/LIB/PATH）：

```powershell
cmake -G Ninja -DCMAKE_MAKE_PROGRAM=<ninja> -S third_party/whisper.cpp -B <abs>/build-vk4 `
  -DCMAKE_TOOLCHAIN_FILE=<abs>/android-vulkan-toolchain.cmake `
  -DGGML_VULKAN_SHADERS_GEN_TOOLCHAIN=<abs>/host-toolchain-msvc.cmake `
  -DVULKAN_SDK=D:/VulkanSDK/1.4.309.0 `
  -DSPIRV-Headers_DIR=D:/VulkanSDK/1.4.309.0/Lib/cmake/SPIRV-Headers `
  -DSPIRV-Headers_ROOT=D:/VulkanSDK/1.4.309.0 `
  -DGGML_VULKAN=ON -DGGML_OPENMP=OFF `
  -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_SERVER=OFF `
  -DBUILD_SHARED_LIBS=ON
cmake --build <abs>/build-vk4 --target whisper -j 6
```

`-DGGML_OPENMP=OFF` 必须加，否则 ggml 依赖 `libomp.so`（多一个要打包的库）。

JNI so 编译（NDK clang 直接编）：

```bash
clang++ --target=aarch64-linux-android28 -std=c++17 -O2 -fPIC -shared \
  -o jniLibs/arm64-v8a/libwhisper_asr.so cpp/whisper_jni.cpp \
  -I third_party/whisper.cpp/include -I third_party/whisper.cpp/ggml/include \
  -L jniLibs/arm64-v8a -lwhisper -lwgml -lwgml-vulkan -lwgml-cpu -lwgml-base -landroid -llog
```

改 so 的 `libggml`→`libwgml` 用 Python `bytes.replace(b'libggml', b'libwgml')` 对 4 个 ggml so +
libwhisper.so 原地替换（等长，安全）。

## JNI 中文陷阱（必须记住）

`env->NewStringUTF()` 要求 **Modified UTF-8**，直接传 whisper 输出的标准 UTF-8 中文会触发
`JNI DETECTED ERROR: input is not valid Modified UTF-8: illegal continuation byte` 并 abort 进程。
`whisper_jni.cpp` 里的 `utf8_to_jstring()` 用 UTF-8→UTF-16 解码 + `NewString()` 构造 Java String，
所有返回路径都走它。**不要改回 NewStringUTF。**

## 端到端验证（真机）

用 WebView devtools（见 `logs/devtools_asr_e2e.js`）：
`startRecording()` → 录 6 秒 → `stopRecordingAndTranscribe()` → 后台线程转写并回调 `window.onAsrResult(json)`。
2026-12-15 实测：录音→WAV→Vulkan 转写→txt 落盘全通，`backend:"vulkan"`，elapsed≈52.7s，无 FATAL。
验证前需给 App 授权 RECORD_AUDIO（`pm grant`，仅测试用）。
