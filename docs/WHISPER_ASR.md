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

## 短录音丢弃 + ASR 进度百分比（v0.1.60，本地改动）

- **<5 秒丢弃**：`AudioRecorder.stop()` 在 join 采集线程后以 `sampledFrames < 5*16000` 判断时长；
  不足则先 `Recordings.deleteEverywhere()` 清掉同 stamp 的 `.wav/.m4a/.txt`（SAF/公共/私有三种后端
  都删），不写文件，返回 `{ok:true, too_short:true, error:"录音时间不足 5 秒，已丢弃（未保存、未识别）"}`。
  `stopRecordingAndTranscribe()` 见 `too_short` 直接返回、**不启动 ASR 线程**；前端 mic 停止分支刷新列表、
  显示该提示、不设 busy 橙点。`Recordings.kt` 新增 `deleteEverywhere()`（不去重地删三种 store 的同名文件）。
- **ASR 进度百分比**：`whisper_jni.cpp` 设 `p.progress_callback = asr_progress_cb`，把每次
  `whisper_full` 的 0..100 进度折算为整段进度 `(chunkIndex*100 + chunkProgress)/chunkCount`，
  写入原子量 `g_asr_progress`（-1 空闲 / 0..100 进行中，完成置 100）。新增 JNI
  `WhisperAsr_asrProgress()`；Kotlin `WhisperAsr.progress()` 与 JS bridge `LocalLLMNative.asrProgress()`
  暴露该值。前端 `recStartAsrProgress(base)` 在"可能需要几分钟"提示每 400 ms 轮询一次，显示
  `（可能需要几分钟，进度 NN%）…`；`onAsrResult` 与 `closeRecModal` 统一 `recStopAsrProgress()`。
  录音后后台 ASR 与"总结"里先识别的路径都接了进度；已有 txt 直接总结的路径不跑 ASR、无进度条。

## 三项新需求（2026-12-17，本地改动未发布）

### 需求1：短录音列表残留修复
- 现象：录音 <5s 已被丢弃，但弹出的文件列表里仍出现短文件。
- 根因：磁盘上堆积了历史 <5s 的 WAV；`stop()` 只删"本次 stamp"，而那个文件本就没写盘，等于没删。
- 修复：`Recordings.listRecentJson()` 内统一过滤/清理 <5s 的短文件（§录音列表入口），
  所以无论谁触发 `recordingsList()` 都先清理再返回；前端 `openRecModal()`→`recLoadList()` 链路不变。
- 真机验证：调用 `recordingsList()` 后磁盘 WAV 从 11 个降到 7 个，列表内全部 ≥5s。

### 需求2：系统音 + 麦克风同时录制（MediaProjection 双源混录）
- 新类 `SystemAudioCapture.kt`：用 `MediaProjectionManager.createScreenCaptureIntent()` 授权后拿到
  `MediaProjection`，`AudioPlaybackCaptureConfiguration`(API29+) 建第二路 `AudioRecord` 捕获 App 播放声，
  16 kHz mono，与麦克风逐样本相加（饱和限幅）后一起写 WAV + 喂 AAC 编码器。
- `AudioRecorder`：持有可选 `SystemAudioCapture`，采集循环里混音，finally 释放；`statusJson()` 增 `system_audio` 字段。
- `MainActivity`：新增 `REQ_MEDIA_PROJECTION` 授权码、`systemAudioStatus()` / `requestSystemAudio()` /
  `disableSystemAudio()` JS bridge；`onActivityResult` 在 uri 检查前处理 MediaProjection 回调。
- 前端：录音弹窗加"系统音"开关 + 授权按钮 + 提示（`rec-syschk` / `rec-sysgrant` / `rec-syshint`），
  `recSyncSysAudio()` 同步状态。不授权时退回纯麦克风，现有功能不变。
- 约束：传统蜂窝电话通话的对方声音普通 App 无法捕获（系统限制）；仅能捕获 App 播放声（会议/视频/音乐）。
- 真机验证：`systemAudioStatus()` 返回 `supported:true,enabled:false`；开关存在可点、提示文案正确、列表正常。
  授权弹窗流程代码已接好（需在真机上手动点允许）。默认关闭，不影响原录音。

### 需求3：NPU ASR 优先 + CPU 兜底（进行中，真机验证未完成）
- 设备：骁龙 8 Elite Gen 5（SM8850），有 Hexagon NPU；项目 LLM 已用 HTP0 跑 llama.cpp。
- 关键发现：APK 已打包 llama 的 `libggml-htp-v*.so` skel；两个 ggml 的 HTP 接口 `htp_iface.idl` MD5 一致
  （RPC 协议兼容），但 ggml 版本不同（whisper 1.2.0 / llama 1.1.0），skel 不直接通用。
- 方案：用 whisper 的 ggml 1.2.0 源码 + Hexagon SDK 单独编 CPU 侧 `libggml-hexagon.so`，
  NEEDED 从 `libggml-base.so` 改成 `libwgml-base.so`（与 APK 的 whisper ggml 隔离/对齐），保留 HTP skel 前缀。
  编译命令：`cmake -G Ninja -DCMAKE_TOOLCHAIN_FILE=android-htp-toolchain.cmake -DANDROID_NDK=<ndk29>
  -DGGML_HEXAGON=ON -DGGML_BACKEND_DL=ON -DPREBUILT_LIB_DIR=android_aarch64 -DHEXAGON_SDK_ROOT=<sdk>
  -DHEXAGON_TOOLS_ROOT=<tools>`，只 build target `bin/libggml-hexagon.so`（skel 复用 APK 里现成的）。
- 后端模式：新增 `g_backend_mode`（0=CPU/1=Vulkan/2=NPU 优先，默认 2）+ JNI `setBackendModeNative()`；
  WhisperAsr.kt `setBackendMode()` / `backend()`；JS bridge `setAsrBackend(mode)` / `asrBackend()`。
  NPU 模式下 `configure_npu_env()` 设 `GGML_HEXAGON_DEVICES=HTP0` / `ADSP_LIBRARY_PATH` /
  `GGML_BACKEND_PATH`=native lib dir；whisper 内部 scheduler 对 ACCEL(HTP) 优先、不支持的算子自动回退 CPU。
- **加载时机修复（关键）**：ggml registry 在 `System.loadLibrary` 时就初始化，那时还没设 `GGML_BACKEND_PATH`，
  自动扫描找不到 hexagon。故 `setNativeLibDir()` 在 Kotlin 加载库后立即设置路径；并在每轮 transcribe 开头
  显式调用 `ggml_backend_load(<nativedir>/libggml-hexagon.so)` 主动注册。保留 ggml 日志回调 + 设备枚举日志
  用于确认 HTP 是否真的注册（device type=3 ACCEL）。
- 编译验证：`libggml-hexagon.so` 11M（APK strip 后 1.18M），`libwhisper_asr.so` 137,848 B；APK 77MB+。
  静态确认：API_VERSION=3 一致、符号链正常（ggml_backend_init→ggml_backend_hexagon_reg）、NEEDED 指向 libwgml-base.so。
- **未完成**：真机验证 HTP 是否真的注册并加速。之前未加显式 load 时 NPU/CPU 耗时都是 ~11.3s、设备列表只有
  Vulkan0/CPU（无 Hexagon）——即 HTP 未参与。最后一版 APK 已含显式 `ggml_backend_load` 修复并装机，
  但抓日志时设备 28d6fc03 物理断开（adb devices 空），无法确认修复后 HTP 是否生效。**需设备恢复后：
  触发一次 ASR，抓 `NPUAgent-Whisper: ggml devices` / `  device[i]` / `ASR done backend=` 日志，
  对比 NPU vs CPU 耗时**；若 HTP 仍注册不上或耗时无差，则此路不通，应回退默认 CPU（mode 0）并考虑
  Zipformer+NPU 或维持现状。当前默认 mode=2 在 HTP 不可用时会自动走 CPU，功能不受影响。

### 需求3 最终验证结论（2026-12-18，HTP 路确认不可用，已回退 CPU）
真机（SM8850 / 骁龙 8 Elite Gen 5）完整验证了 ggml-hexagon 跑 whisper 的可行性，结论：**不可行，已回退**。

验证链路（每一步都有 logcat 证据）：
1. 用 whisper 的 ggml 1.2.0 + Hexagon SDK 单独编出 `libggml-hexagon.so`（NEEDED 改 `libwgml-base.so`，
   HTP skel 复用 APK 里的 `libggml-htp-v81.so`，因 `htp_iface.idl` MD5 一致）。
2. 关键加载修复生效：`setNativeLibDir()` 启动即设 `GGML_BACKEND_PATH` + 显式 `ggml_backend_load(hexso)`，
   日志确认 `load_backend: loaded HTP backend from .../libggml-hexagon.so`、
   `device[2]: HTP0 type=3`（ACCEL，把 ggml-hexagon 的 `device_get_type` 从 GPU 改成 ACCEL 后）。
3. whisper scheduler 确实选中：`whisper_backend_init: using HTP0 backend`、
   `HTP0 new session domain-id 3`、`HTP0 hwinfo: threads 10, hvx 8, hmx 1, vtcm 8 MB`、
   `HTP0 op batching n-tensors 8206 n-ops 2048` —— HTP 被真正纳入推理图。
4. **崩溃**：`whisper_init_state` → `ggml_backend_sched_alloc_graph` → `ggml_backend_sched_split_graph`
   → `ggml_abort`（SIGABRT，tombstone_23）。tombstone 内存里的错误串为
   `failed to allocate a buffer (HTP0 ...)`。根因：whisper medium 的 KV cache（self 50 MB +
   cross 151 MB + compute buffer）远超 HTP 的 8 MB VTCM，scheduler 无法把计算图切分到 DSP。
   llama.cpp 的 HTP 能跑是因为 LLM 用 layer-by-layer 流式计算 + `--n-gpu-layers all` 显式指定，
   与 whisper 一次性建全图的调度模型不同。

**决策**：需求3 的"NPU 优先"目标在当前 whisper.cpp + ggml-hexagon 架构下无法达成。
- 默认后端回退为 **CPU（mode 0）**，保证识别正确且不崩溃。
- JNI 里 `ggml_backend_load` 加了 `mode==2` 门控，CPU/Vulkan 模式绝不加载 hexagon（否则即使不主动用，
  注册成 ACCEL 也会被 whisper scheduler 纳入而崩溃）。
- 从 `jniLibs` 移除 `libggml-hexagon.so`（11 MB），APK 瘦身；mode 2 若被手动选中会因找不到 so
  而安全降级到 CPU（不会崩）。保留 `setAsrBackend(2)` 接口仅供实验。
- 若要真正实现 whisper NPU 加速，需换方案：Zipformer/paraformer + QNN（参考 MeetingRecording 的
  Snapdragon X Elite QNN 方案，但需 Android 版 QAI AppBuilder + 重做模型），工作量大，另行评估。

CPU 后端在本机处理 19.6s 录音（VAD 后约 8.4s 语音）稳定 ~11.3s，识别正确、简繁转换正常。

---

## 2026-12-18：NPU ASR 终于跑通 —— 改走 sherpa-onnx QNN context binary（替代 ggml-hexagon）

### 为什么 Windows MeetingRecording 的 QNN 方案不能照搬
`D:/DiskD/GitHub/MeetingRecording/npu_worker.py` 用的是 `qai_appbuilder`（QNN HTP），
但它是 **Windows ARM64** 的 `.pyd` + `.dll`（`appbuilder.cp313-win_arm64.pyd`、`QnnHtp.dll` 等），
Android 上根本无法加载；其 Zipformer 上下文二进制也是给 Snapdragon X Elite（PC）编译的，
与手机 SoC 不通用。所以以上"ggml-hexagon 崩溃 → 需要换方案"的结论是对的，但换法不是移植
`qai_appbuilder`，而是用官方为手机 SoC 预编译好的 QNN context binary。

### 可行方案（已验证）
- **设备**：小米 17 Pro，`ro.soc.model=SM8850`（Snapdragon 8 Elite Gen 5，HTP arch v81）。
- **运行时**：sherpa-onnx 2.0.1 的 QNN 版 AAR（`hencohen83/sherpa-onnx-qnn-android`，
  `libsherpa-onnx-jni.so` 用 QAIRT 2.40 头编译），只取 arm64-v8a 的
  `libsherpa-onnx-jni.so` / `libonnxruntime.so` + 两个 c-api so。Kotlin 类打进
  `app/libs/sherpa-onnx-qnn-classes.jar`。
- **QNN 运行时 so**：`qnn-libs-2.40.0.251030.tar.bz2` 中
  `libQnnHtp.so` / `libQnnHtpPrepare.so` / `libQnnSystem.so` /
  `libQnnHtpV81Stub.so` / `libQnnHtpV81Skel.so`，放 `jniLibs/arm64-v8a`。
  初始化时 `OfflineRecognizer.prependAdspLibraryPath(nativeLibraryDir)` 把 skel 目录
  加入 ADSP_LIBRARY_PATH（分号分隔）。
- **模型**：`sherpa-onnx-qnn-SM8850-binary-30-seconds-sense-voice-zh-en-ja-ko-yue-2024-07-17-int8`
  （`model.bin` 244 MB + `tokens.txt`），放 `/sdcard/NPUAgent/models/qnn_sensevoice/`。
  context binary 与 **芯片(SM8850)+QAIRT 版本(2.40)** 绑定，换芯片/版本需重编译。
  备选更小的 zh-only：`models/qnn/`（zipformer-ctc 5s，72 MB）。
- **固定窗口**：QNN context binary 不支持动态 shape，SenseVoice 一次最多 30s。
  `QnnAsr.transcribeLong()` 把长录音按 30s 窗口 + 0.4s 重叠切块，逐块解码拼接，
  覆盖任意长度会议录音。

### 代码结构
- `QnnAsr.kt`：QNN 初始化（sensevoice / zipformer 两种变体）、`transcribe()`（短音频）、
  `transcribeLong()`（分块长音频 + 进度 0..100）、WAV 读取（处理 LIST chunk）。
- `AsrEngine.kt`：统一入口，**mode 2（默认）优先 QNN，任何失败自动回落 CPU whisper.cpp**；
  mode 0=CPU、mode 1=Vulkan。`asrBackend()` 返回 `qnn`/`cpu`/`vulkan`。
- `MainActivity.kt`：`setAsrBackend(mode)` / `asrProgress()` / `asrBackend()` 走 `AsrEngine`；
  录音与 `transcribeRecFile` 都改走 `AsrEngine.transcribeToTxt()`。
  保留 `qnnAsrSelfTest(wav, variant)` 诊断桥（CDP 验证用）。
- `QnnSelfTestReceiver.kt`：adb 广播自检（MIUI 下广播常被拦，实际用 CDP 桥验证）。

### 真机验证（SM8850，2026-12-18）
- `asrBackend()` => `{"backend":"qnn","npu_supported":true,"cpu_supported":true}`。
- SenseVoice QNN 中文测试 wav：`开饭时间早上9点至下午5点。`，82 ms。
- SenseVoice QNN 英文测试 wav：`The tribal chieftain called for the boy and presented him with 50 pieces of gold.`，83 ms。
- 真实录音 `Rec_2026_12_15_4.wav`（19.6s）：NPU 96 ms 正确转写；切 mode 0 后 CPU whisper 11.8 s，
  **NPU 约快 123 倍**。
- 67s 录音分 3 块，290 ms，应用存活、无 tombstone/FATAL/ggml_abort。
- 28s 拼接语音（5 遍）整段识别正确，输出 5 遍全文。
- 关键坑：Kotlin `OfflineStream.acceptWaveform(samples, sampleRate)` 第二参是**采样率(16000)**，
  不是采样点数；误传 `samples.size` 会被 sherpa 当成 72000 Hz 重采样，输出空文本。
- 关键坑：MIUI 阻止 adb 安装全新包（INSTALL_FAILED_USER_RESTRICTED），但覆盖安装已存在应用 OK；
  所以 POC 直接集成进主应用，用 CDP + JS 桥验证（端口 9223）。
- 关键坑：`/sdcard/NPUAgent/...` 无 all-files 权限时 app 不能直接 `File.readBytes()`（EACCES）；
  QNN 模型通过 SAF DocumentFile 复制到 app-private `filesDir`，WAV 同样由 `AsrEngine` 复制到
  `filesDir/asr_tmp/qnn_input.wav` 再交给 native。

---

## 2026-12-18：老平台（SM8750 及更早）支持 —— APK 自动识别芯片选版本

### 问题
QNN `model.bin` 与 **SoC 强绑定**（官方文档原话："A model.bin built for SM8850 cannot be used
on SA8259, and vice versa"），且与 QNN SDK 版本绑定（需配套 2.40.0.251030 运行时）。
初版 APK 只内置 SM8850 的 V81 skel/stub + 单一 `qnn_sensevoice/` 模型目录，在
SM8750/SM8650 等老旗舰上 `asrBackend()` 会误报 `qnn`，实际却回落到 CPU。

### 方案（已实现）
- **芯片检测**：`QnnPlatform.kt` 读 `ro.soc.model`（API≥31 用 `Build.SOC_MODEL`，否则反射
  SystemProperties；回退 `ro.hardware.chipname`/`ro.board.platform`），正则取 `SM\d{4}`。
- **SoC → HTP 架构映射**（经高通支持论坛 + sherpa-onnx 文档核实）：
  SM8850→V81、SM8750→V79、SM8650→V75、SM8550→V73、SM8475/SM8450→V69、SM8350→V68。
- **运行时**：`qnn-libs-2.40.0.251030` 里 V68/V69/V73/V75/V79/V81 的 Skel+Stub **全部**
  打进 `jniLibs/arm64-v8a`（APK 增大约 50MB）。`libQnnHtp.so` 通过 ADSP_LIBRARY_PATH
  （`OfflineRecognizer.prependAdspLibraryPath(nativeLibraryDir)`）自动加载匹配版本。
- **模型按芯片分目录**：优先 `qnn_sensevoice_<SOC>/`（如 `qnn_sensevoice_SM8750/`），
  找不到再回退旧目录 `qnn_sensevoice/`（保证已有 SM8850 装机用户不用迁移）。
  `QnnAsr.resolveModel()` 依次尝试两个目录；`hasModel()` 只查存在性、不复制。
- **状态准确**：`QnnAsr.isReady()` = 类齐全 + SoC 受支持 + skel/stub 齐全 + 模型存在。
  `AsrEngine.backend(ctx)` 在 NPU 模式下只有 `isReady` 才报 `qnn`，否则诚实报 `cpu`。
  `asrBackend()` / `qnnAsrStatus()` 返回 `platform`（soc/soc_name/htp_arch/soc_supported/
  skel_ready/各芯片模型目录/下载包名）+ `model_ready`。新增 `qnnPlatformProbe(soc)` JS 桥，
  可对任意芯片号验证映射（无需真机）。
- **顺带修复**：`setAsrBackend(2)` 曾把 mode 2 透传给 whisper，触发其已废弃的 hexagon NPU
  路径（即之前 ggml_abort 崩溃的根源）；现 CPU 兜底强制 whisper CPU(0)，只有 mode 1 才 Vulkan。

### 用户使用方式
在 `asrBackend().platform` 里看 `soc` 和 `download_sensevoice`，下载对应芯片的 context binary：
```
https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary/<download_sensevoice>
```
解压后把 `model.bin` + `tokens.txt` 放到 `/sdcard/NPUAgent/models/qnn_sensevoice_<SOC>/`。
放错芯片/未放模型都不会崩溃，自动回落 CPU whisper（约 10s），状态里 `model_ready=false`。

### 真机验证（SM8850）
- `qnnPlatformProbe()` 对 7 种 SoC 全部返回正确 HTP 版本与目录/下载名。
- `asrBackend().platform.soc=SM8850 / htp_arch=V81 / soc_supported=true / skel_ready=true`，`model_ready=true`。
- 真实录音 NPU 转写正确、app 存活、无 FATAL/ggml_abort。
