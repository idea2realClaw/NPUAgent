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


## 长录音复读修复（2026-12-17，v0.1.52）

问题：446 秒录音（大量静音）识别成整篇重复的“夾住了夾住了…”。根因不在模型/QNN，而在
`whisper_full()` 的一次长调用：它在 30 秒窗口间用 `state->prompt_past1` 携带上一窗口的输出作为
下文提示（`no_context=true` 只在调用开始时清一次，不会逐窗口清）。某一静音窗口幻觉出一个短语后，
后续所有窗口都被这个提示带偏，整篇复读同一句；同时长录音 `prompt_past1` 里还会混入
`(字幕製作:貝爾)`、`謝謝收看!` 这类静音幻觉。

修复（`cpp/whisper_jni.cpp`）：
- `build_chunks()`：20ms 帧能量 VAD，阈值取噪声底（20 分位）×2.8，夹在 0.0025~0.012；丢弃 <0.25 s 毛刺，
  区域加 0.3 s padding，间隔 ≤8 s 合并、每块 ≤28 s（超过则在 15~27 s 内能量最低帧切分）。纯静音直接返回空文本不跑模型。
- 每块单独调用一次 `whisper_full()`（`no_context=true`），每次调用开头清空 prompt → 块与块之间不传播幻觉；
  块 ≤28 s 不跨 30 s 窗口，模型内部也不会出现滚动上下文复读。
- `is_degenerate_text()`：若某块输出被同一 ≤64 字节短语连续重复 ≥6 次且覆盖 ≥50% 文本则丢弃该块，避免整段垃圾。
- `collapse_repeats()`：单块内含真实语音 + 尾部重复短语（同一 ≥8 字节短语连续 ≥5 次，如 `(我還沒把雞蛋放進去)` ×7）时折叠为 1 次，清理句内/句尾解码循环而不丢整块；短重复（“放鬆放鬆放鬆”等）不受影响。
- 默认 6 线程（原 4）；`.so` 需用 NDK clang++ 按本文命令重编译并同步到 `jniLibs/arm64-v8a/`。

验证：真机 28d6fc03 上同一 446 s WAV 重转录（v0.1.52 最终包）：301.7 s，17 chunks / 92 段，
末尾纯循环块 chunk[16]（13.6 s，全部是 `(我還沒把雞蛋放進去)` 复读）被 `is_degenerate_text()` 丢弃
（degenerate=1），输出 509 字连贯对话（“那中间我出差的时候…这个东西和手机之间是蓝牙的…”），
`夾住了` 出现 0 次，`雞蛋` 0 次。短录音 Rec_5 仍正确输出“今朝有酒今朝醉”。
注意：静音/音乐处偶发的 `字幕製作:貝爾` / `(笑)` 属于 Whisper 训练语料幻觉，不属于复读 bug。

## 录音双格式：WAV + M4A（AAC-LC，v0.1.53）

需求：录音时同时保存 `.wav`（ASR 必需）和 `.m4a`（省空间/便于分享播放），格式不必是 MP3。
实现（不改 ASR 流程）：
- `AudioRecorder.kt`：采集线程把每个 PCM16 chunk 写入临时 `.pcm`（原逻辑）的同时，
  `enqueue()` 复制一份给独立的 `audio-aac-encoder` 线程；该线程用系统内置
  `MediaCodec`（`audio/mp4a-latm`，LC，16 kHz 单声道，32 kbps）编码，并经 `MediaMuxer`
  流式写入 app 私有临时 `.m4a`；停止时 `BUFFER_FLAG_END_OF_STREAM` 收尾，再与 WAV 一起复制到
  `/sdcard/NPUAgent/recording/Rec_YYYY_MM_DD_N.m4a`（`audio/mp4`）。编码失败只记录
  `m4a_error`，不影响 WAV/ASR；队列满时丢最旧块，绝不阻塞采集。
- `Recordings.kt` / `LocalWebServer.kt`：`/rec-audio?name=...` 同时支持 `.wav`（audio/wav）与
  `.m4a`（audio/mp4），仍为白名单名 + Range 流式；录音列表接口增加 `has_m4a` 字段（列表行仍按 WAV）。
- 真机实测（7.1 s 录音）：WAV 222,764 B ↔ M4A 29,720 B（约 1/7.5），MP4 盒 `ftyp/mdat/moov`
  完整，`mvhd` 时长 7.104 s；WebView `<audio>` 可加载并播放（`paused:false`，currentTime 前进）；
  HTTP 200 / 206（Range）均正常；WAV 帧数 111,360 与 ASR 流程不受影响。

## 中英双语识别 + 中文简体化（v0.1.56）

需求：ASR 支持中文和英文两种语言，中文输出必须是简体中文。

- **语言**：`whisper_jni.cpp` 保持强制 `p.language = "zh"`（`translate=false`）。Whisper 多语言
  medium 模型在 `zh` 语言 token 下对中文与英文（含中英混说）都能原样转写，不会把英文翻译成中文：
  真机用 `samples/jfk.wav`（11 s 纯英文）实测输出完整英文原句
  `And so, my fellow Americans, ask not what your country can do for you...`（107 字符，15.7 s），
  长中文录音里的 `OK` 也保留原样。曾尝试逐块 `language=nullptr` 自动语言检测，但中文块被误判为
  `nn`/`ja` 且重跑耗时翻倍（>560 s 超时），已弃用。
- **简体化**：Whisper 训练语料含大量繁体字幕，输出经常中繁混杂。新增 `t2s.h`（header-only 转换器）
  + `t2s_table.h`（由 `logs/gen_t2s.py` 从 OpenCC `TSCharacters`/`TSPhrases`（Apache-2.0）生成，
  3223 个单字 + 432 个词组，另补 72 个 `著→着` 助词短语如 `看著→看着`、`說著→说着`）。
  每块识别文本在去重/拼接前统一 `to_simplified_zh()`，英文/数字/ASCII 原样通过；只改输出文本，不改
  WAV、txt 文件路径或前端协议。
- **真机验证（v0.1.56，APK sha256 `28fd8fa1…`）**：
  - 英文 `jfk.wav`：15.7 s，`simplified_chunks=0`，英文原句 107 字符无改动；
  - 中文短录音 `Rec_2026_12_15_5.wav`：17.9 s，`今朝有酒今朝醉`，`simplified_chunks=0`；
  - 长录音 `Rec_2026_12_15_6.wav`（446 s）：339.7 s，17 chunks / 92 段，`simplified_chunks=8`，
    1441 字节 / 509 字；对照 `TRADONLY` 字表残留繁体字 **0**、`著` 0；`夾住了` 0、`雞蛋` 0；
    英文 `OK` 保留 2 处；复读块 chunk[16] 仍被丢弃（degenerate=1）。
  - 注：设备上旧 `Rec_2026_12_15_6.wav/.txt` 测试前已在系统回收站（`.trashed-…`，08:00 左右被清理），
    SAF 的 `DocumentFile` 仍解析到回收站条目，测试结果写回该 txt（1441 B，简体）。

## 录音按钮停止瞬态（v0.1.57）

录音中按下录音键：在 click 同步阶段立即移除 `recording`/`busy` 类并 `disabled=true`、取消过渡，
下一帧即以灰色 mic 图标（`--text-muted`、无红点/橙点）显示；之后才调用原生
`stopRecordingAndTranscribe()`（join 采集线程、写 WAV+M4A）。停止完成且 `recording:false` 后恢复可用
（后台 ASR 仍用橙色 busy 点提示）。真机实测：停止点击后 1.3 ms 内按钮为 `disabled`、颜色
`rgb(136,144,176)`（灰）、`::after` 隐藏、`opacity .6`；约 150 ms 后 WAV/M4A 写完恢复 enabled。

## 长录音不中断 + CPUASR 工具（v0.1.58）

- **长录音 10 秒后静音的根因**：采集线程是普通后台 Thread，没有麦克风前台服务。屏幕熄灭或应用退到后台后，
  Android（尤其 OEM 省电策略）会把麦克风当作 while-in-use 资源暂停，即使系统里允许了"后台运行"也没用。
- **修复**：新增 `RecordingService.kt`，在 `AudioRecorder.start()` 里由用户点击录音时启动
  `foregroundServiceType="microphone"` 的前台服务（Android 14+ 需要 `FOREGROUND_SERVICE_MICROPHONE` 权限），
  同时持有 `PARTIAL_WAKE_LOCK`；停止录音或服务销毁时释放。采集缓冲从 `min*2` 提到 `min*4`（约 80 ms），
  减少唤醒次数而不丢采样。这样锁屏/后台仍能持续写入 PCM，停止录音后本机立刻恢复正常休眠功耗。
- **诊断**：`recordingStatus()` 返回新增 `zero_reads`（连续 `AudioRecord.read()==0` 次数）；
  连续 50 次（约 4 秒）无数据会在 `error` 里提示可能被系统挂起。
- **CPUASR 工具**：`WhisperAsr.transcribeToTxt()` 已封装为大模型可调用工具 `CPUASR`：
  `action=status`（可用性/后端/是否录音中）、`action=list`（最近 20 个 WAV）、
  `action=transcribe`（传 `file` 转写指定录音，省略则转写最近一次），结果含识别文本、txt 路径、耗时。
  入口在 `LocalTools.execute()`，前端 `TOOL_DEFS` 与工具说明同步注册；WhisperAsr 转写方法加 `@Synchronized`
  防止并行调用覆盖 `asr_tmp/asr_input.wav`。
