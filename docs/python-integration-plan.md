# NPUAgent Android 端 Python 运行时改造清单

> 目标：在 NPUAgent 的 Android App 内**稳定、可回归地运行 Python 程序**。
> **具体用例**：跑 `D:\DiskD\GitHub\Systools\mail\{gmail,mail-163}\scripts\*_tool.py`（SMTP/IMAP 收发邮件）。
> 前提认知：Android 没有官方 CPython、不能运行时任意 `pip install`、桌面 `qai_appbuilder`(QNN HTP) 无 Android wheel。
> 所以"完美"= 版本锁死 + 依赖锁死 + 执行隔离 + 真机逐包回归，而不是运行时随意装包。

## 0. 邮件脚本可行性判定（2026-12-02 20:46 实测）

**结论：这两个脚本是 Chaquopy 的理想用例，不需要 Java，也不需要 JS。**

| 检查项 | 实测结果 | 来源 |
|---|---|---|
| 脚本语言 | Python，`gmail_tool.py` 385 行 / `mail163_tool.py` 446 行 | 文件读取 2026-12-02 20:46 |
| 第三方依赖 | **零**：全部是 stdlib（`imaplib`/`smtplib`/`email`/`ssl`/`argparse`/`json`/`base64`/`pathlib`） | grep imports 2026-12-02 20:46 |
| 网络需求 | IMAP4_SSL(993) + SMTP_SSL(465) / SMTP(587) | 脚本源码 2026-12-02 20:46 |
| Android INTERNET 权限 | ✅ 已在 `AndroidManifest.xml` 第 3 行 | 文件读取 2026-12-02 20:46 |
| 已有联网能力 | ✅ OkHttp + java.net 已在用（web_search 工具） | LocalTools.kt 2026-12-02 20:46 |
| 凭据管理 | Gmail `~/.workbuddy/gmail.conf`；163 参数或 `~/.workbuddy/mail163.conf` | SKILL.md 2026-12-02 20:46 |

**风险与对策：**

1. **stdlib 模块可用性**：Chaquopy FAQ 未明确列出 `imaplib`/`smtplib`/`ssl`（访问 2026-12-02 20:46）。这些是 CPython 标准 stdlib，Chaquopy 打包完整 stdlib，但**必须真机 smoke 验证** `import imaplib, smtplib, ssl, email` 全部成功才算过。
2. **SSL/TLS 证书**：Chaquopy FAQ 未说明 `ssl` 在 Android 的证书存储行为；真机需实测 `imaplib.IMAP4_SSL("imap.gmail.com", 993)` 握手是否成功。
3. **路径适配**：脚本写死 `~/.workbuddy/gmail.conf`、`/tmp/*.json` 等桌面路径，Android 无这些路径 → 需包一层适配层，把 `HOME` 指向 `appContext.filesDir`，`/tmp` 指向 `cacheDir`，或改脚本用环境变量覆盖（SKILL.md 说 163 支持参数传凭据，gmail 不支持，需改脚本加环境变量支持）。
4. **凭据安全**：授权码/应用专用密码绝不能写进 APK 或 Skill 文件；用 App 私有 SharedPreferences 或 `files/.secret/`（权限 700）存储，参考现有 `preferences` 机制。
5. **网络线程**：IMAP/SMTP 是阻塞 I/O，必须在后台线程跑，设 15–30s 超时（复用 `executeShell` 的 `Future` 范式）。

**对 §5 依赖策略的影响**：本用例**不需要安装任何 pip 包**，pip 块可留空。体积主要来自 CPython 解释器 + stdlib，预估取 §6 区间下限（+8–12MB）。

---

## 10. 真机实测结果（2026-12-02 21:0x，设备 28d6fc03，v0.1.8 / versionCode 22）

**结论：全部通过，端到端跑通。**

| 验证项 | 结果 | 数据来源 |
|---|---|---|
| 编译 | BUILD SUCCESSFUL；APK 36,869,364 B（36MB，原 24MB，+12MB 落在预估区间） | `logs/build_python_v018.log` + `stat` |
| APK 内嵌 | `libpython3.13.so`、`libssl_chaquopy.so`、`libcrypto_chaquopy.so`、stdlib .imy、`app.imy` 含 mail_bridge/gmail_tool/mail163_tool | `unzip -l` + Python 二进制搜名 |
| 工具/Skill 下发 | `/index.html` 含 `mail`/`run_python`/`python_probe`；`/skills` 含 `gmail`/`mail-163` | curl 真机端点 |
| `python_probe` | ssl/socket/imaplib/smtplib/email/argparse/json/base64 全 ok；OpenSSL **3.5.9 29 Sep 2026** | 真机 `/api/tool` |
| `run_python` | `import ssl,imaplib,smtplib` + print → `exit=0` | 真机 `/api/tool` |
| IMAP SSL 握手 | `imap.gmail.com:993` → **TLSv1.3**，收到 `* OK Gimap ready` banner | 真机 `run_python` socket 测试 |
| `mail` 端到端 | provider=gmail, argv=["inbox","1"] → `exit=0`，读到收件箱 **5499 封**，返回最新一封标题 | 真机 `/api/tool`，凭据脱敏 |
| 崩溃检查 | logcat 无 FATAL / AndroidRuntime / Python 异常 | `adb logcat -d` |

### 集成中修掉的 4 个真机 bug（都已验证）

1. **Chaquopy 未初始化**：非 `PyApplication` 的普通 Activity 必须 `Python.start(AndroidPlatform(context))` → 在 `MainActivity.onCreate` 加显式启动。
2. **`probe()` 多传参数**：Kotlin `callPython("probe", pythonHome)` 改为 `callPython("probe")`。
3. **`run_code` 参数顺序反了**：Python 签名 `run_code(code, home)`，Kotlin 原传 `(home, code)` → 调换。
4. **`argv` 传成 Java ArrayList 不可迭代**：Kotlin `List<String>` → Chaquopy 变成 `ArrayList` proxy；改为 `Array<String>` 并显式 `arrayOf<Any>` 包一层，Python 侧再 `list(argv)` 归一化。

### 关键实现说明

- 原脚本 `gmail_tool.py` / `mail163_tool.py` **字节级未改动**（SHA-256 与源文件一致）；所有 Android 适配都在 `mail_bridge.py`。
- `mail_bridge.py` 用 `os.environ["HOME"]` + `USERPROFILE` 把 `Path.home()` 指到 App `filesDir`，让两个脚本的 `CONF_PATH` 落在 App 私有 `.workbuddy/`。
- 凭据由 Kotlin 从工具参数传入 → bridge 写入私有 conf（0600）；真机测试通过 DevTools 注入 token 调用 `/api/tool`，密码未写入任何日志。
- `python_enabled` 开关默认关闭，工具栏「允许 Python / 邮件工具」勾选后 `mail`/`run_python` 才可用；`python_probe` 只读诊断，无需开关。

### 当前状态

- **未 commit / 未 tag / 未发 Release**（按师父"先真机测通再发版"的约定，等师父点头）。
- 真机已装 v0.1.8 调试 APK，可直接试用。


**数据来源与时间**：AGP/Gradle/ABI/minSdk 来自 `android/*.gradle.kts`（读取 2026-12-02 20:35）；Chaquopy 兼容范围与体积说明来自 https://chaquo.com/chaquopy/doc/current/android.html （访问 2026-12-02 20:35）；demo APK 体积来自 APKPure 搜索结果（访问 2026-12-02 20:35）；jm-comic-android 案例体积来自其 GitHub AGENTS.md（访问 2026-12-02 20:35）。所有体积为**估算，未经实机构建验证**，以真机编译为准。

---

## 1. 兼容矩阵（已核对）

| 约束 | NPUAgent 现状 | Chaquopy 17.2.0 要求 | 判定 |
|---|---|---|---|
| AGP | 8.13.2 | 7.3.x–9.5.x | ✅ |
| Gradle | 8.14.3 | 兼容 Gradle 8.x | ✅ |
| Kotlin 插件 | 2.3.0 | 无冲突 | ✅ |
| minSdk | 28 | ≥ 24 | ✅ |
| ABI | arm64-v8a only | 支持；Python 3.12+ 仅 64 位 | ✅ 正好匹配 |
| Python 版本 | 待定 | 3.10–3.15 | 选 **3.13** |
| buildPython | 本机 D:\.venv = 3.13.x | 需与 App 版本 major.minor 一致 | ✅ 可用，待实构建验证 |
| module 数量 | 仅 `:app` 启用插件 | 全 App 只能一个 module 启用 | ✅ 符合 |
| R8 | release `isMinifyEnabled=true` | 需按实测补 keep rules | ⚠️ 风险点 |

---

## 2. 逐文件改造清单

| # | 文件 | 改动 | 风险 / 注意 | 验证方式 |
|---|---|---|---|---|
| 1 | `android/settings.gradle.kts` | `pluginManagement.repositories` 已含 `mavenCentral()`，**无需改** | — | — |
| 2 | `android/build.gradle.kts` | 顶层 `plugins` 增加 `id("com.chaquo.python") version "17.2.0" apply false` | 版本号必须写死；AGP 8.13.2 在兼容区间 | Gradle sync 通过 |
| 3 | `android/app/build.gradle.kts` | ① `plugins` 增加 `id("com.chaquo.python")`<br>② 增加 `chaquopy { defaultConfig { version="3.13"; buildPython("D:/.venv/Scripts/python.exe"); pip { install("...==x.y.z") } } }`<br>③ `abiFilters` 保持 `arm64-v8a` | buildPython 版本必须 3.13；pip 只放有 Android wheel 的包 | 编译通过 + 产物含 `assets/chaquopy` |
| 4 | `android/app/proguard-rules.pro` | 按实测补 Chaquopy / Python 桥接类 keep rules | 过度 keep 会削弱混淆；先最小化，报错再加 | release 构建 + 真机跑通 |
| 5 | `android/app/src/main/python/*.py`（**新增**） | 放 Python 脚本，如 `agent_py/bridge.py`，暴露 `run(code, timeout)` | 只用标准库 + 预装包；禁用 `os.system`/`socket` 等 | Python 单测 + 真机 smoke |
| 6 | `LocalTools.kt` | `execute()` 的 `when` 增加 `"run_python" -> runPython(args)`；新增私有方法，复用 `executeShell` 的超时/输出截断范式（见 §4） | 必须在后台线程调用；GIL 与超时限制见 §7 | 工具单测 + 真机调用 |
| 7 | `LocalWebServer.kt` | 通常**无需改**：`/api/tool` 已统一转发到 `LocalTools.execute()` | 确认 `run_python` 走同一入口 | curl `/api/tool`（带 token） |
| 8 | `android/app/src/main/assets/index.html` | `TOOL_DEFS` 增加 `run_python` 工具定义（code/timeout 参数）；`toolInstructions()` 增加使用说明 | 工具描述要写明"Android 沙盒、非 Windows" | `node --check` + 真机 WebUI |
| 9 | `android/app/src/main/assets/memory/Soul.md` | 补一句"Python 用 `run_python`，不要写桌面路径" | 与现有 Skill 说明风格一致 | `/memory/soul` 真机读取 |
| 10 | `README.md` | 工具表加 `run_python`；记录 Python 版本与依赖列表 | 版本号与 build.gradle.kts 一致 | 人工校对 |
| 11 | `android/app/build.gradle.kts` | 版本 bump `0.1.7` → `0.1.8`，versionCode `21` → `22` | 与 tag `v0.1.8` 一致 | `dumpsys package` 真机确认 |

---

## 3. 新增文件清单

- `android/app/src/main/python/agent_py/__init__.py`
- `android/app/src/main/python/agent_py/bridge.py` — 对外暴露 `run(code)`，捕获异常，返回结构化字符串
- `docs/python-integration-plan.md` — 本清单（不入库或入库均可，师父定）

---

## 4. `run_python` 工具执行设计（复用现有 exec 范式）

现状：`LocalTools.executeShell()`（第 130 行）用 `ProcessBuilder("/system/bin/sh","-c",...)` + `waitFor(timeout)` + 双路 stdout/stderr 读取 + 输出截断（stdout 20KB / stderr 8KB），并由 `shell_enabled` 开关控制。

`run_python` 建议照抄这套隔离：

1. **开关**：`python_enabled` 偏好项，默认关闭，工具栏手动开启（与 shell 一致）。
2. **入口**：`Python.getInstance(appContext, "agent_py").getModule("bridge").callAttr("run", code)`。
3. **线程**：Chaquopy 调用必须在非 UI 线程；`LocalTools.execute()` 本身同步，用 `Executors.newSingleThreadExecutor()` + `Future.get(timeout)` 实现超时。
4. **超时**：1–30 秒，`Future.cancel(true)`。⚠️ Python 跑在 JNI 层，cancel 只能让调用方返回，Python 线程可能仍在跑；超时后应**废弃并重建 executor**，避免线程泄漏（见 §7）。
5. **输出**：截断 stdout 20KB / stderr 8KB，返回 `exit`/`stderr` 结构，与 `exec` 输出格式一致，便于 LLM 理解。
6. **工作目录**：`appContext.filesDir`，Python 脚本只能读写 App 私有目录 + `Memory/`。

---

## 5. 依赖包策略（决定"能不能跑"的核心）

- **第一轮（PoC）**：只装纯 Python 包，如 `requests==2.32.3`（有 Android wheel / 纯 Python）。目标：验证解释器 + 桥接 + 工具链路。
- **第二轮**：按师父实际任务加包。**每个包必须单独查是否有 Android aarch64 wheel**；无 wheel 的 C 扩展包（如 `pyclipper`、`opencv-python`）要么找替代纯 Python 实现，要么放弃。
- **禁止**：运行时 `pip install`；`qai_appbuilder` / QNN HTP Python 栈；需要 Linux syscall / 桌面 GUI 的包。
- **16KB page 设备**：2024-10 前的 Android wheel 会加载失败 → 用 Python 3.13 + 新 wheel 规避。

---

## 6. 体积预估（估算，未实测）

| 项 | 来源 | 估算 |
|---|---|---|
| 当前基线 | 实测 `stat` 2026-12-02 20:35 | 24,690,570 B（24 MB） |
| Chaquopy 官方说明 | 官网文档 2026-12-02 20:35 | 每个 ABI "several MB" + native 依赖 |
| Chaquopy 17.2.0 demo APK | APKPure 2026-12-02 20:35 | 57 MB（全 4 ABI + 大量示例包，非本场景） |
| jm-comic-android 案例 | GitHub AGENTS.md 2026-12-02 20:35 | debug 34.45 MB / release 28.38 MB（17.0.0 + Py3.13 + 8 个 native 包） |
| **本方案预估** | 由上述案例推算 | **+8–15 MB**（arm64 单 ABI + 解释器 + stdlib + 1–2 个纯 Python 包），最终以真机编译为准 |

---

## 7. 风险点与规避

| 风险 | 说明 | 规避 |
|---|---|---|
| GIL / 线程泄漏 | Python 跑 JNI 层，`Future.cancel` 无法强制中断 | 超时后废弃 executor 并重建；Python 侧限制单次执行时长 |
| R8 破坏桥接 | release 混淆可能改掉桥接类 | 按实测补最小 keep rules，release 真机回归 |
| buildPython 路径 | Windows 260 字符路径限制；本机是 ARM64 Python | 用短路径 `D:/.venv/Scripts/python.exe`；版本必须 3.13.x |
| 16KB page 崩溃 | 旧 wheel 不兼容 | Python 3.13 + 新 wheel；真机跑 `import` smoke |
| 包不可得 | 多数 C 扩展无 Android wheel | 逐包查 wheel；优先纯 Python 替代 |
| 冷启动延迟 | CPython 初始化非瞬时 | 首次调用时初始化，后续复用 |
| 内存占用 | 解释器常驻 | 估算 20–40 MB RSS（未实测），低内存设备注意 |
| **发版顺序** | 师父 2026-12-02 明确 | **先真机测试成功，再 commit/tag/push/发 Release** |

---

## 8. 分阶段落地与验证顺序

**阶段 A — 最小 PoC（建议先做）**
1. 改 #2 #3 #5 #6 #8，只装 1 个纯 Python 包。
2. `./gradlew --no-daemon assembleDebug -PhexagonSdkRoot=... -PhexagonToolsRoot=...`（见项目 MEMORY.md）。
3. `adb install -r` → 启动 App → `adb forward tcp:18691 tcp:18690`。
4. curl 验证 `/index.html` 含 `run_python`、`/api/tool` 无 token 返回 401。
5. 真机 WebUI 发一句"用 Python 算 1+1"，确认工具调用与返回。
6. logcat 无 FATAL → **通过后**才进入下一阶段。

**阶段 B — 扩包与加固**
- 按实际任务逐包加 wheel + 逐包真机 `import` smoke。
- 补 R8 keep rules，release 构建回归。
- 加 `python_enabled` 开关与线程重建逻辑。

**阶段 C — 发版**
- 版本 bump → commit → tag `v0.1.8` → push → 发 Release 上传 APK（沿用 v0.1.1 模型资产）。

---

## 9. 回滚方案

- 任一阶段失败：git revert 对应 commit，或 `git checkout -- <file>` 还原 4 个 gradle/html 文件。
- 真机回退：`adb install -r` 上一个 Release 的 `LMTest.apk`（v0.1.7）。
- `python_enabled` 默认关闭，即使代码合入也不会自动执行 Python。
