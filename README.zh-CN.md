# Freehand

[English](README.md) · 中文

Freehand 是 [Freefall](https://github.com/walidboulanouar/freefall) 的 Android 版应用（上游 Mac 版仍叫 Freefall）。一个 APK 同时打包**两端**：

- **客户端（Kotlin）**：屏幕采集、按住说话 / 连续对话 / 离线语音唤醒、中文 TTS 播报、通过 AccessibilityService 或 Shizuku 执行 `computer.commands`、四 Tab 界面与可选悬浮层；
- **服务端 brain（Python 3.13 / Chaquopy）**：上游 `freefall serve` 包（v0.3.0 + upstream main 至 `6557f21` 的修复，MIT）加 Android 补丁，在应用内运行并监听 `127.0.0.1:8765`，不需要电脑。

```
┌──────────────────────────────── one APK ────────────────────────────────┐
│ FreefallService (Kotlin)                EmbeddedBrain (Python 3.13)      │
│ MediaProjection / Shizuku 截图 → JPEG ─┐  freefall.server (upstream)      │
│ 24 kHz PCM16 mic / Vosk 离线唤醒 ───────┼─ WebSocket ─▶ planner/gate/TTS   │
│ AccessibilityService + Shizuku UserSvc ─┘ ws://127.0.0.1:8765/v1/session │
│ Overlay(可选胶囊/气泡/确认/绘图) ◀──── say / label / confirm / commands   │
└──────────────────────────────────────────────────────────────────────────┘
```

## 构建

环境：JDK 17+、Android SDK 34 + NDK（`local.properties` 指向 `/usr/local/share/android-commandlinetools`）、Python 3.13（`/usr/local/bin/python3.13`）；首次构建需要联网（Chaquopy 下载 Python 运行时与 pip 包，Gradle 解析 Shizuku / Vosk 依赖）。

```bash
cd freefall-android
JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home \
  ./gradlew testDebugUnitTest assembleDebug
```

- 输出：`app/build/outputs/apk/debug/app-debug.apk`（包名 `run.freefall.android`，minSdk 29，targetSdk 34，ABI arm64-v8a + x86_64，约 67 MB，其中 Vosk 原生库约 20 MB）。
- Kotlin 依赖：OkHttp 4.12、`dev.rikka.shizuku:api/provider:13.1.5`、`com.alphacephei:vosk-android:0.3.75`；启用 `buildFeatures.aidl = true`，`gradle.properties` 设 `android.useAndroidX=true`（仅因 Shizuku 传递依赖 `androidx.annotation`）。
- Python 依赖：`websockets==15.0.1`、`httpx==0.29.0`、`pillow==11.0.0`（不打包 `mcp`/`pydantic`/`cryptography`/`onnxruntime`）。
- Release 签名：在仓库根目录放被 git 忽略的 `keystore.properties`（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`）后运行 `./gradlew assembleRelease`，输出 `app/build/outputs/apk/release/app-release.apk`；无该文件时 release 包不签名。

## 内置 brain 与 Android 补丁

源码位于 `app/src/main/python/freefall/`（含 LICENSE），已同步上游 main `6557f21`（含“连续被拒 3 轮停止”的 #1226 保护），保留以下 Android 补丁：

- 接受 `platform: "android"`；Android 提示词与 `GLOBAL_COMBOS` 增加 Android 支持；
- Android 原生命令（planner 直接输出，由 Kotlin 执行 Intent / 系统 API，不点界面）：
  - `alarm HH:MM ["label"] [tomorrow|daily|weekdays|weekends|mon,tue,...]`
  - `timer SECONDS ["label"]`
  - `sms NUMBER "text"` · `call NUMBER`（打开拨号盘）· `url URL` · `navigate "place"` · `share "text"`
  - `volume 0-100|up|down|mute` · `brightness 0-100|up|down` · `flashlight on|off`
  - `open "应用名"`（launcher / `CATEGORY_APP_MESSAGING` 等别名，如 `open "短信"` → 信息）
- 中文语音与小爱同学式对话：提示词要求 `say`/`done`/`label` 与用户可见摘要用简体中文；聊天/提问时直接 `say` 回答不操作屏幕；内置错误串在播报前本地化为中文；
- 对话记忆：Android 保留最近 12 轮、1 小时内的历史（并把助手的 `say` 回复记入历史）；
- 防重复：相同动作连续重复保护 + Android 连续 5 轮屏幕无变化则 `stuck` 停止（第 3 轮给出提示）。

## 使用

四个底部 Tab：

- **运行**：顶部权限/保活检查卡（缺项提示 + 打开权限页）、状态卡、随状态变化的主按钮（开始/暂停/继续）+ 停止服务、按住说话、连续对话开关、语音唤醒开关（默认开）、文字输入；
- **设置**：Brain 地址、内置 brain、provider / decider / stt、API Key 与额外环境变量；
- **权限**：安全模式、Drive 同意、确认开关、语音播报、显示桌面悬浮胶囊、权限与保活清单（麦克风、悬浮窗、无障碍、短信、修改系统设置、通知、后台保活、自启动/后台活动、快捷设置磁贴、敏感应用黑名单、Root / Shizuku）；
- **日志**：实时客户端/brain 日志（也写入 `files/freefall.log`）。

1. 安装 APK。在 **权限** Tab 授权：麦克风、Freehand 无障碍（与 GKD 等其它无障碍服务可同时开启；Android 13+ 侧载安装需先在 系统设置 → 应用 → Freehand → ⋮ 允许受限设置）、通知（可选）、悬浮窗（仅在使用气泡/确认条/绘图时需要）；要用 `sms` / `brightness` 时再授权短信 / 修改系统设置。
2. 在 **设置** 填入模型：默认是小米 MiMo：`provider=mimo:mimo-v2.6-flash`（全模态视觉，也支持 `mimo:mimo-v2.6-pro`）、`MIMO_API_KEY=…`（内置 OpenAI 兼容地址 `https://api.xiaomimimo.com/v1`）、`decider=local`、`stt=deepseek:asr`（语音转写仍用 DeepSeek）。想换 DeepSeek 可填 `provider=deepseek:deepseek-flash`、`DEEPSEEK_API_KEY=…`。保持 Brain 地址 `ws://127.0.0.1:8765/v1/session`。
3. 回到 **运行** 点 **开始**：
   - 无障碍服务已连接时直接用 AccessibilityService 的 `takeScreenshot`（Android 11+）截图，跳过录屏授权弹窗（借鉴 MuseDive）；
   - 否则已授权 Shizuku 时用 Shizuku UiAutomation 截图；
   - 都没有时才弹出系统录屏授权。
   - 语音唤醒默认开启（第一次会下载约 42 MB 的离线中文模型 Vosk `vosk-model-small-cn-0.22` 到应用私有目录并解压）；就绪后直接说 **「小爱同学」**（也叫「小爱小爱」「嗨小爱」）。唤醒后 TTS 说「在」，自动监听一句指令，交给 brain 处理并语音播报回复，然后回到唤醒待机。
   - 之后无需点击或按住说话；也可以关闭唤醒，使用 **按住说话**、**连续对话** 或直接打字。
4. 语音回复与操作结果默认由系统 TTS 以中文朗读（「权限」Tab 的 **语音播报** 可关闭）；连续对话在 TTS 播放时会暂停拾音，读完自动继续；同一会话支持多轮上下文追问。
5. 通知栏操作分开：**暂停** 停止连续对话/语音唤醒/按住说话/TTS 并丢弃待执行命令，但保留前台服务和 brain 会话；通知变为 **继续 / 停止**；**继续** 恢复暂停前的语音模式；**停止** 退出前台服务并关闭唤醒记忆。一秒内连按两次音量下键 = 暂停（急停，需要 Freehand 无障碍开启）。GKD 等其它应用若启用了无障碍，请确认 Freehand 的无障碍仍处于开启状态。
6. **桌面悬浮胶囊默认隐藏**（桌面上没有状态/按住说/停止按钮）；需要时在「权限」Tab 勾选 **显示桌面悬浮胶囊** 即时显示。说话气泡、确认条与绘图仍使用悬浮窗权限；完全不需要可关闭悬浮窗权限（此时需确认的高风险操作按拒绝处理、绘图失效）。
6.5. 借鉴 MuseDive 的高价值交互：运行页改用单一主按钮状态机（开始 → 暂停 → 继续，另有停止服务）；任务完成/停止且 App 不在前台时发结果通知，未开语音播报时播放提示音；「权限」Tab 可注册 **快捷设置磁贴**（通知栏一键暂停/继续语音唤醒）以及 **敏感应用黑名单**（选中的 App 在前台时停止发送屏幕帧并拒绝执行任何命令，日志会提示“隐私黑名单”）。
7. 屏幕识别：每帧 JPEG（长边 1280，质量 70；MediaProjection 变化时最快约 0.1s 一帧，静止 1s 心跳；或 Shizuku UiAutomation 约 450ms 一帧）发给多模态 planner，模型可用 `inspect X Y W H` 放大局部、用 `answer` 显示详细结果、`say` 朗读。支持“屏幕上是什么/读一下这段文字”等问题（需视觉模型与网络；`FLAG_SECURE` 页面无法截屏）。
7.5. 模型与日志优化（借鉴 xiafanb/freefall-android）：**API Key 改为 Android Keystore AES-GCM 加密**并自动迁移旧明文 Key；「设置」新增 **单任务最大轮数**（0 = 上游默认 Drive 10 轮，可填更大值用于拍照发图等复杂任务，写入 `FREEFALL_MAX_TURNS`）；「日志」Tab 新增 **导出日志**（系统文件选择器保存 txt）。
7.75. 本地 OCR + Set-of-Marks：当应用不暴露无障碍节点（微信为空或只有布局容器）时，用 ML Kit 中文 OCR（离线）识别截图文字生成 `#N` 元素表，并在发给模型的截图上绘制带编号的红框/标签；模型按 `press #N`/`type #N` 精确点击搜索、联系人和发送按钮。
7.8. 元素编号命令（借鉴上游/同类项目）：内置 brain 在 Android 全屏会话中接受 `ax.elements`，客户端每帧附带当前应用的无障碍元素表（按钮/输入框等控件优先，最多 150 个，跳过密码框），模型可用 `press #N` / `click #N` / `type #N "text"` / `focus #N` 直接操作编号元素，失败返回 `stale_target` / `element_disabled`；提示词要求有列表时优先用 `#N`。
7.9. 语音打断（barge-in）：连续对话/唤醒后 TTS 播报期间麦克风保持监听，检测到用户较大声说话（独立高阈值 VAD）会立即停止 TTS、打断当前任务（必要时发送 escape nack）并开始录制新指令；语音唤醒的「在」和回复播报均支持。
8. 输入与发送：`type` 跨所有窗口查找可编辑节点并 `ACTION_FOCUS`/`ACTION_SET_TEXT`（支持中文），失败时先尝试无障碍输入法通道 `inputMethod.currentInputConnection.commitText`（Android 13+，可输入中文/emoji，借鉴 MuseDive），再尝试粘贴、屏幕键盘按键、Shizuku UserService（UiAutomation `ACTION_SET_TEXT` / `KeyEvent`，支持 Unicode）或 Root 的 `input text`（仅 ASCII/数字）。`imeEnter` 也支持通过输入连接发送回车。点击落在输入法窗口区域时，会优先点击底层 App 的控件（例如微信“发送”按钮）或先收起输入法再点，避免误触百度输入法语音键。
9. 后台保活（类似 GKD）：
   - 前台服务常驻通知，`stopWithTask=false` + `onTaskRemoved`，划掉最近任务仍继续；连续对话/语音唤醒开启时持有 `PARTIAL_WAKE_LOCK`；
   - 「权限」Tab 提供 **后台保活（忽略电池优化）** 与 **自启动 / 后台活动**（跳荣耀/华为应用启动管理）；在荣耀/华为上把 Freehand 设为手动管理，允许自启动、关联启动、后台活动；
   - 唤醒开关会记住，重启代理后自动恢复；`WakeBootReceiver` 在开机/解锁/升级后尝试用 Shizuku 截图 + 唤醒模式自动恢复（Android 14+ 可能因后台麦克风前台服务限制拦截，日志会记录“自动恢复失败/无法在后台启动前台服务”）。
10. 可选远程 brain：取消勾选 **在手机内运行 brain**，地址改为 `ws://<电脑IP>:8765/v1/session`（或 `adb reverse tcp:8765 tcp:8765` 配合本机地址），在电脑端运行 `freefall serve --host 0.0.0.0 --port 8765 …`。远程上游 brain 会收到 `platform: "linux"`，没有 Android 原生命令。

## Root / Shizuku

- **Root**：自动检测 `su -c id`，用 `input tap/swipe`、`input text`（仅 ASCII/数字）、`uiautomator dump` 查找 EditText 并点击输入。
- **Shizuku**：安装并启动 Shizuku 后在「权限」Tab 点 **Root / Shizuku（可选）→ 检测/授权**。集成参照 [colonelpanic8/freefall](https://github.com/colonelpanic8/freefall)：`bindUserService` + AIDL `IDeviceControl` 用户服务（shell UID 2000），反射创建 `UiAutomation`，仅暴露固定原语（`tap`/`swipe`/`key`/`inputText`/`hasFocusedText`/`clickAt`/`clickText`/`screenshot`），不执行任意 shell 命令。Shizuku 可用时还负责截图兜底、无障碍找不到节点时的输入与点击、手势兜底。
- 无障碍服务仍负责屏幕树、AX 查询与大部分操作。

## 安全模式

| 模式 | Android 上的行为 |
| --- | --- |
| `dry-run` | 只规划；ack 带 `observed.via="dry-run"` 与 `planned` 列表，不执行。 |
| `background` | 只用 AccessibilityService：节点点击、`ACTION_SET_TEXT`、滚动、全局操作、`open`；指针输入被拒绝（`background_focus`）。 |
| `drive` | 无障碍手势（点击/长按/滑动）+ AX 操作，并由 Shizuku/root 兜底；需勾选 Drive 同意。 |
| `guide` | 绝不操作，只解释/说话/标注。 |

确认请求（`confirm.request`）以带倒计时悬浮条显示；超时或无悬浮窗权限视为拒绝。`say` 显示为气泡（如启用悬浮窗）并可选系统 TTS 朗读。

## 协议映射

- `session.create`：内置 brain 发送 `platform: "android"`（远程 brain 发 `"linux"`）；`capabilities` 含 `ax.query`，授权悬浮窗时加 `draw`/`draw.visible`，悬浮层就绪时带 `confirmations`。
- 屏幕：MediaProjection 或 Shizuku `UiAutomation.takeScreenshot` → JPEG（长边 1280，质量 70）；二进制媒体类型 1 + 13 字节 `>BdI` 头，随后 `media.frame.meta`。
- 语音：24 kHz 单声道 PCM16，40 ms 分片（类型 2）；松开或连续对话一句结束时发 `input.audio.end`。连续对话本地 RMS VAD：5 片预录、连续 3 片超阈值开始、20 片（约 0.8s）静音结束、单句上限 30s。
- 唤醒：Vosk 小号中文模型离线识别 16 kHz PCM，匹配 `小爱同学`/`小爱小爱`/`嗨小爱`；唤醒音频不上传。
- `computer.commands`：`core/Commands.kt` 解析（移植自 `clients/core/src/lines.rs`），`observed.via` 使用协议枚举；`ax.query → ax.result` 返回前台应用无障碍树（密码框与子节点不列出）；绘图行按规划帧坐标绘制，不支持元素绘图（未声明 `ax.elements`）。
- 帧映射环形缓冲保留最近 512 帧；代理手势期间悬浮胶囊切换为触摸穿透。

## 验证状态

- `./gradlew testDebugUnitTest`：20 个 JVM 单测通过 —— 命令语法（含全部 Android 原生命令）、绘图语法、坐标映射/安全门控、内置 brain URL 解析、`SpeechGate`（预录/短噪声不触发/静音结束/30 秒上限）、`BrainClient` 对测试内 RFC 6455 WebSocket 的完整协议往返。
- 真机（荣耀 BSN-AN00，Android 17，arm64）：
  - 原生命令实测：`alarm`、`timer`、`volume`、`brightness`、`flashlight`、`call`、`url`、`navigate`、`share`、`sms`（权限前失败/授权后提交，未真正发短信）；
  - 连续对话：电脑扬声器播放中文 → 自动切 3.8s 语音发送、转写、回复，任务结束自动回 Listening；第二轮无需点击再次自动拾音；
  - 离线语音唤醒：真机说「小爱同学」→ `语音唤醒：听到「小爱同学」` → TTS「在」→ 自动监听一句 → brain 回复 → 播报后回到 `语音唤醒已就绪`；
  - 中文 TTS：`com.hihonor.voiceengine` 语言 `zho`；错误/结果中文播报（如“尝试了10轮仍未完成，已停止”“操作失败或被拒绝，任务已停止”）；
  - Shizuku UserService：实测 `Shizuku 已授权（UserService 已连接）`，微信无无障碍节点时通过 `SHIZUKU UserService(UiAutomation)` 输入文本成功；
  - 20 个 JVM 单测之外未覆盖：Shizuku 截图模式（无 MediaProjection）与开机/解锁自动恢复在 Android 17 上未完成真机验证（后台启动麦克风 FGS 可能被系统拒绝，见日志）。
- 已发布 signed release APK `v0.3.0`（含离线唤醒、Shizuku UserService、中文播报与后台保活等功能）。

## 已知限制

- API Key 使用 Android Keystore（AES-GCM）加密保存在应用私有存储，旧的明文 Key 会自动迁移；若设备 Keystore 不可用则退回私有明文存储以保持可用。
- 屏幕识别依赖云端多模态模型（需视觉模型与网络）；`FLAG_SECURE` 页面截屏为空；不内置离线 OCR。
- 语音转写需要托管 STT Key（`openai:…`、`deepseek:asr` 等）；本地 `parakeet`/`whisper-local` 需要 `onnxruntime`，未打包。
- 语音唤醒使用 Vosk 小号中文模型（首次下载 ~42 MB），准确率受噪音影响，无低功耗 DSP，常开会增加耗电；服务停止后需重新开始代理（自动恢复受系统后台限制影响）；唤醒后的指令走 brain STT。
- 系统 TTS 依赖手机中文语音包；不是云端神经网络音色。
- 后台保活：荣耀/华为需手动允许自启动、关联启动、后台活动并忽略电池优化；重启手机/进程被杀后 MediaProjection 令牌失效，需重新启动代理；Android 14+ 限制后台启动麦克风 FGS，开机自动恢复可能失败。
- 连续对话没有回声消除，嘈杂环境可能触发空句；约 0.8s 停顿会把一句拆成两轮。
- 无障碍被其它应用（如 GKD）顶掉时，音量键急停/点击会失效，请同时保持 Freehand 无障碍开启；音量键暂停/急停依赖无障碍，通知栏的暂停/停止不依赖。
- Root 输入 `input text` 仅支持 ASCII/数字；中文需 Shizuku UiAutomation 或无障碍/粘贴。
- 应用内不提供 `freefall mcp` 命令和自动更新器；远程 brain 没有 Android 原生命令。
- 内置 brain 从 `freefall-src/src/freefall` 更新时需重新应用 `brain/loop.py`、`brain/prompt.py`、`commands.py`、`platforms.py`、`safety/gate.py`、`server/session.py` 的 Android 补丁。
- `sms` 无送达回执（`ok` 仅代表提交给短信栈，上限 1000 字符）；`brightness` 先写值再切手动模式；`timer`/`alarm` 行为取决于时钟应用；`open` 别名覆盖常见系统应用，个别应用名可能不匹配。
- 已知问题修复：帧映射 512 帧避免 `no_frame_mapping`；`open "应用"` 提示避免主屏循环点击；连续无变化 5 轮以 `stuck` 停止；输入法遮挡点击改写底层控件；桌面悬浮胶囊默认隐藏，可在权限页开启。

## 目录结构

```
app/src/main/aidl/run/freefall/android/IDeviceControl.aidl  Shizuku 用户服务固定原语
app/src/main/java/run/freefall/android/
  core/BrainClient.kt      WebSocket 协议客户端（OkHttp）
  core/Commands.kt         命令语法（移植自 lines.rs）
  core/Draw.kt             绘图行语法
  core/Mapping.kt          画面像素 ↔ 屏幕像素 + 512 帧环形缓冲
  core/Media.kt            二进制媒体头
  core/Safety.kt           模式门控
  core/Endpoint.kt         brain URL 解析
  core/SpeechGate.kt       连续对话本地 VAD
  Executor.kt              按模式执行命令
  EmbeddedBrain.kt         启动/停止打包的 Python brain（Chaquopy）
  FreefallService.kt       前台服务：会话、队列、录屏/Shizuku 截图、语音、TTS、暂停/继续/停止
  FreefallAccessibilityService.kt  无障碍树、手势、输入、IME 遮挡处理、`open`
  DeviceControlService.kt  Shizuku 用户服务（shell UID 2000，UiAutomation 注入/截图）
  ShizukuUserService.kt    Shizuku AIDL 绑定与调用
  PrivilegedShell.kt       Root/Shizuku 统一入口与状态
  WakeWordEngine.kt        Vosk 离线唤醒词（下载/解压/识别）
  WakeBootReceiver.kt      开机/解锁/升级后尝试恢复唤醒
  OverlayController.kt     可选胶囊 / 气泡 / 确认条 / 绘图层
  ScreenCapture.kt         MediaProjection → JPEG 帧
  VoiceRecorder.kt         24 kHz PCM16 录音
  MainActivity.kt          四个 Tab + 权限/保活/悬浮胶囊开关
app/src/main/python/freefall/  上游包源码 + Android 补丁
app/src/main/python/freefall_android.py  Kotlin↔Python 桥接
```
