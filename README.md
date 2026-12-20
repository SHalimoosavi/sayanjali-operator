> [!WARNING]
> **Pre-release research software.** This repository is not a production-ready or security-audited Android automation product. Do not use it with sensitive accounts or for financial, messaging, purchasing, deletion, or other consequential actions. Review the source, permissions, data flows, and safety limitations before building or installing it. The Kotlin source's licensing status has not been established; do not assume the Python MIT notice licenses the Android application.

# Freehand
> Pre-release fork under active redesign. It can read the screen and perform actions on a phone: use it only on a test device. Provenance and licence status: docs/PROVENANCE.md. Security reporting: SECURITY.md.

English · [中文](README.zh-CN.md)

Android app (Freehand) for [Freefall](https://github.com/walidboulanouar/freefall) — the upstream voice + screen agent that is macOS-first. One APK bundles **both sides**:

- **client (Kotlin)**: screen capture, push-to-talk / continuous conversation / offline wake word, Chinese TTS, `computer.commands` execution through AccessibilityService or Shizuku, a four-tab UI and an optional overlay;
- **brain (Python 3.13 / Chaquopy)**: upstream `freefall serve` (v0.3.0 plus upstream main fixes through `6557f21`, MIT) with Android patches, running in-app on `127.0.0.1:8765`. No computer is required.

```
┌──────────────────────────────── one APK ────────────────────────────────┐
│ FreefallService (Kotlin)                EmbeddedBrain (Python 3.13)      │
│ MediaProjection / Shizuku capture → JPEG┐  freefall.server (upstream)     │
│ 24 kHz PCM16 mic / Vosk wake word ──────┼─ WebSocket ─▶ planner/gate/TTS  │
│ AccessibilityService + Shizuku UserSvc ─┘ ws://127.0.0.1:8765/v1/session │
│ Overlay (optional chip/bubble/confirm/draw) ◀── say/label/commands       │
└──────────────────────────────────────────────────────────────────────────┘
```

## Build

Requirements: JDK 17, Android SDK platform 34 (set sdk.dir in local.properties or ANDROID_HOME), Python 3.13 on the build machine, and network access on the first build. Chaquopy finds the build Python via the Gradle property chaquopy.buildPython, then the environment variable CHAQUOPY_BUILD_PYTHON, then python3.13 on PATH.

```bash
./gradlew testDebugUnitTest assembleDebug
```

- Output: `app/build/outputs/apk/debug/app-debug.apk` (package `run.freefall.android`, minSdk 29, targetSdk 34, ABIs arm64-v8a + x86_64, about 67 MB including ~20 MB Vosk native libs).
- Kotlin deps: OkHttp 4.12, `dev.rikka.shizuku:api/provider:13.1.5`, `com.alphacephei:vosk-android:0.3.75`; `buildFeatures.aidl = true`; `gradle.properties` sets `android.useAndroidX=true` solely for Shizuku's `androidx.annotation` transitive.
- Python deps: `websockets==15.0.1`, `httpx==0.29.0`, `pillow==11.0.0` (no `mcp`/`pydantic`/`cryptography`/`onnxruntime`).
- Signed release: create a git-ignored `keystore.properties` in the repo root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) and run `./gradlew assembleRelease`; output `app/build/outputs/apk/release/app-release.apk`. Without it the release APK is unsigned.

## Bundled brain and Android patches

Source in `app/src/main/python/freefall/` (LICENSE included), synced to upstream main `6557f21` (including the 3-refused-turn stuck guard #1226) with these Android patches:

- accepts `platform: "android"`; Android planner prompt and `GLOBAL_COMBOS["android"]`;
- Android native commands emitted by the planner and executed by Kotlin via intents/system APIs (no UI tapping):
  - `alarm HH:MM ["label"] [tomorrow|daily|weekdays|weekends|mon,tue,...]`
  - `timer SECONDS ["label"]`
  - `sms NUMBER "text"` (opens the SMS composer, the user taps Send) · `call NUMBER` (dialer) · `url URL` · `navigate "place"` · `share "text"`
  - `volume 0-100|up|down|mute` · `brightness 0-100|up|down` · `flashlight on|off`
  - `open "App"` (launcher / `CATEGORY_APP_MESSAGING` aliases, e.g. `open "短信"` → 信息);
- Chinese voice and assistant-style chat: `say`/`done`/`label` and user-facing summaries are required in Simplified Chinese; chat/questions are answered with `say` without touching the screen; built-in English errors are localized to Chinese before TTS;
- conversation memory: Android keeps the last 12 turns / 1 hour (including the assistant's `say` replies);
- loop guards: exact-repeat guard plus Android 5-turn no-screen-change → `stuck` (warning after 3 turns).

## Run

Four bottom tabs: **运行** (setup check card, status, one state-machine primary button Start/Pause/Resume + Stop service, PTT, continuous conversation, wake word default on, typed input), **设置** (brain URL, embedded brain, provider/decider/stt, API keys/env), **权限** (safety mode, Drive consent, confirmations, voice playback, desktop chip toggle, permission/keep-alive list, Quick Settings tile, sensitive-app blocklist, Root/Shizuku), **日志** (live log, also `files/freefall.log`).

1. Install the APK. Grant in **权限**: microphone, Freehand accessibility (can stay enabled together with GKD; on Android 13+ sideloaded installs first allow restricted settings in 系统设置 → 应用 → Freehand → ⋮), notifications (optional), overlay (only needed for bubbles/confirmations/drawings); WRITE_SETTINGS only for `brightness`.
2. Fill models in **设置**: the default planner is Xiaomi MiMo `provider=mimo:mimo-v2.6-flash` (omni-modal vision; `mimo:mimo-v2.6-pro` also works), `MIMO_API_KEY=…` (built-in OpenAI-compatible base URL `https://api.xiaomimimo.com/v1`), `decider=local`, `stt=deepseek:asr` (speech still uses DeepSeek). For DeepSeek instead use `provider=deepseek:deepseek-flash`, `DEEPSEEK_API_KEY=…`. Keep the brain URL `ws://127.0.0.1:8765/v1/session`.
3. On **运行** tap **开始**:
   - with the accessibility service connected the app captures screens through `AccessibilityService.takeScreenshot` (Android 11+, borrowed from MuseDive) and skips the MediaProjection prompt;
   - otherwise with Shizuku authorized it uses Shizuku UiAutomation screenshots;
   - otherwise accept the MediaProjection prompt; the foreground service and embedded brain start.
   - Wake word is on by default (first use downloads the ~42 MB Vosk small Chinese model `vosk-model-small-cn-0.22` into app files and unzips it). Once ready, just say **「小爱同学」** (also 「小爱小爱」/「嗨小爱」). It speaks 「在」, listens to one utterance automatically, sends it to the brain, speaks the reply, then returns to wake standby. No clicks or hold-to-talk needed; you can also turn wake word off and use PTT, continuous conversation or typed input.
4. Replies, task outcomes and user-facing errors are spoken in Chinese by system TTS (disable via **语音播报** in 权限). Continuous mode pauses capture while TTS speaks and resumes after; multi-turn context is kept.
5. Notification actions are separate: **暂停** stops continuous voice/wake word/PTT/TTS and drops pending commands while keeping the service and brain session; the notification switches to **继续 / 停止**; **继续** restores the previous voice mode; **停止** exits the service and disables saved wake word. Volume Down twice = pause (requires Freehand accessibility; keep it enabled alongside GKD).
6. The desktop floating capsule is **hidden by default** — no on-screen status/mic/stop button after starting. Enable **显示桌面悬浮胶囊** in 权限 to show it live; bubbles/confirmations/drawings still use overlay permission (revoking overlay disables those, and risky confirmations are denied).
7. Screen understanding: JPEG frames (long edge 1280, quality 70; MediaProjection change-gated up to ~10 fps with 1 s heartbeat, or Shizuku UiAutomation ~450 ms/frame) go to the multimodal planner, which can `inspect X Y W H` a region, show `answer` cards and speak `say`. Ask “what is on screen / read this” (requires a vision model + network; `FLAG_SECURE` windows capture blank).
7.5. Model/log improvements (borrowed from xiafanb/freefall-android): API keys are now **encrypted with Android Keystore AES-GCM** (auto-migrating legacy plaintext keys); **设置** has a **max turns per task** field (0 = upstream default Drive 10, higher for complex tasks like camera → WeChat photo, exported as `FREEFALL_MAX_TURNS`); the 日志 tab has **导出日志** (system file picker, saves txt).
7.75. Local OCR + Set-of-Marks: when an app hides its accessibility nodes (WeChat) or exposes only layout containers, ML Kit Chinese OCR runs on-device on the screenshot, creates a numbered `#N` text table, and draws numbered red boxes/labels onto the frame sent to the model so it can `press #N`/`type #N` the search box, contact and Send button.
7.8. Element #N commands (borrowed pattern): the embedded brain accepts `ax.elements` in Android full-screen sessions; the client attaches the active app's accessibility element table to each frame (controls first, up to 150, password fields skipped) so the planner can issue `press #N` / `click #N` / `type #N "text"` / `focus #N` instead of coordinates; stale targets return `stale_target` / `element_disabled`.
7.9. Voice barge-in: while TTS is speaking in continuous/one-shot listening, a separate high-threshold VAD keeps listening; speaking loudly stops TTS immediately, interrupts the current turn (escape nack when busy) and records the new command. Works during wake acknowledgement「在」and spoken replies.
8. Typing/sending: `type` searches all interactive windows for editable nodes (`ACTION_FOCUS`/`ACTION_SET_TEXT`, Unicode); falls back to the accessibility IME connection `inputMethod.currentInputConnection.commitText` (Android 13+, Unicode/emoji, borrowed from MuseDive), then paste, on-screen keyboard key nodes, Shizuku UserService (UiAutomation `ACTION_SET_TEXT`/`KeyEvent`, Unicode-capable) or Root `input text` (ASCII/digits). `imeEnter` can also send Enter through the input connection. Taps landing inside the IME window click the underlying app control (e.g. WeChat's 发送) via accessibility/Shizuku or hide the IME first, avoiding Baidu IME's voice key.
8.5. MuseDive-inspired interaction touches: single state-machine primary button (Start → Pause → Resume, plus Stop service); when a task finishes/stops while the app is in background a result notification is posted and a short tone plays if voice playback is off; a **Quick Settings tile** ("Freehand 语音") pauses/resumes wake or continuous voice from the notification shade; a **sensitive-app blocklist** in 权限 stops sending screen frames and rejects any command while a blocked app is in front (logged as 隐私黑名单).
9. Background keep-alive (GKD-style): sticky foreground notification, `stopWithTask=false`, `onTaskRemoved`, `PARTIAL_WAKE_LOCK` while continuous/wake word is armed; 权限 has **后台保活（忽略电池优化）** and **自启动 / 后台活动** (Honor/Huawei startup manager); wake toggle is remembered and resumes on next start; `WakeBootReceiver` tries to restore wake standby after boot/unlock/update using Shizuku capture (Android 14+ may block background microphone FGS start — check the log).
10. Optional remote brain: uncheck **在手机内运行 brain**, use `ws://<pc-ip>:8765/v1/session` (or `adb reverse tcp:8765 tcp:8765`) and run `freefall serve --host 0.0.0.0 --port 8765 …` on the computer. Remote brains get `platform: "linux"` and no Android native commands.

## Root / Shizuku

- **Root**: detected via `su -c id`; uses `input tap/swipe`, `input text` (ASCII/digits only), and `uiautomator dump` to find and tap EditText.
- **Shizuku**: install/start Shizuku, then tap **Root / Shizuku（可选）→ 检测/授权** in 权限. Based on [colonelpanic8/freefall](https://github.com/colonelpanic8/freefall): `bindUserService` + AIDL `IDeviceControl` user service (shell UID 2000) reflectively creates `UiAutomation` and exposes only fixed primitives (`tap`, `swipe`, `key`, `inputText`, `hasFocusedText`, `clickAt`, `clickText`, `screenshot`) — never arbitrary shell commands. When available it also provides screenshot fallback, input/click fallback when accessibility misses nodes, and gesture fallback.
- AccessibilityService still supplies the screen tree, AX queries and most actions.

## Safety modes

| Mode | Behaviour on Android |
| --- | --- |
| `dry-run` | Plans only; ack carries `observed.via="dry-run"` and `planned`. |
| `background` | Accessibility only: node clicks, `ACTION_SET_TEXT`, scroll, global actions, `open`; pointer input refused (`background_focus`). |
| `drive` | Accessibility gestures (tap/long press/swipe) + AX actions, with Shizuku/root fallback; requires Drive consent. |
| `guide` | Never acts; explains/speaks/draws only. |

Confirmations (`confirm.request`) appear as a countdown overlay pill; timeout or no overlay permission = deny. `say` is shown as a bubble (if overlay is on) and optionally spoken by system TTS.

## Protocol mapping

- `session.create`: embedded brain gets `platform: "android"` (remote brain gets `"linux"`); `capabilities` includes `ax.query`, plus `draw`/`draw.visible` when overlay permission is granted; `confirmations` only when overlay is attached.
- Screen: MediaProjection or Shizuku `UiAutomation.takeScreenshot` → JPEG (long edge 1280, quality 70); binary media kind 1 with 13-byte `>BdI` header, then `media.frame.meta`.
- Voice: 24 kHz mono PCM16, 40 ms chunks (kind 2); `input.audio.end` on release or at the end of a continuous utterance. Local RMS VAD: 5 pre-roll chunks, 3 loud chunks to start, 20 quiet chunks (~0.8 s) to end, 30 s cap.
- Wake word: Vosk small Chinese model on 16 kHz PCM, matches 小爱同学 / 小爱小爱 / 嗨小爱; wake audio stays on-device.
- `computer.commands`: parsed by `core/Commands.kt` (ported from `clients/core/src/lines.rs`); `observed.via` uses protocol values; `ax.query → ax.result` returns the foreground app's accessibility tree (password fields and children omitted); draw lines render on the planned frame mapping; element drawings are refused (no `ax.elements`).
- Frame mapping ring keeps the last 512 frames; overlay chip becomes touch-through during agent gestures.

## Verification status

- `./gradlew testDebugUnitTest`: JVM unit tests run in CI (see the Actions tab) — command grammar (all Android native commands), draw grammar, mapping/safety, embedded brain URL parsing, `SpeechGate` (pre-roll, click rejection, silence end, 30 s cap), and full `BrainClient` protocol round-trip against an in-test RFC 6455 WebSocket server.
- Honor BSN-AN00 (Android 17, arm64) device tests:
  - native commands verified: `alarm`, `timer`, `volume`, `brightness`, `flashlight`, `call`, `url`, `navigate`, `share`, `sms` (verified only with the earlier silent-send implementation; the composer implementation added in Phase 1 has not been verified on a device);
  - continuous conversation: Chinese audio from speakers → 3.8 s utterance auto-sent, transcribed, answered, back to Listening; second turn auto-captured without clicks;
  - offline wake word: saying 「小爱同学」 → `语音唤醒：听到「小爱同学」` → TTS 「在」 → auto-listen one utterance → brain reply spoken → back to `语音唤醒已就绪`;
  - Chinese TTS: `com.hihonor.voiceengine`, language `zho`; Chinese localized errors/results (e.g. 「尝试了10轮仍未完成，已停止」);
  - Shizuku UserService: `Shizuku 已授权（UserService 已连接）`; in WeChat with no accessibility editable node, text input succeeded via `SHIZUKU UserService(UiAutomation)`;
  - Not yet verified on device: Shizuku screenshot mode (no MediaProjection) and boot/unlock auto-restore on Android 17 (background microphone FGS start may be rejected — see log).
- Signed release APK `v0.3.0` is published on GitHub Releases (wake word, Shizuku UserService, Chinese TTS and background keep-alive included).

## Known limitations

- API keys are encrypted with Android Keystore (AES-GCM) in private storage; existing plaintext keys migrate automatically (falls back to private plaintext only if Keystore is unavailable).
- Screen understanding relies on a cloud multimodal model (vision + network); `FLAG_SECURE` screens capture blank; no offline OCR.
- STT needs a hosted key (`openai:…`, `deepseek:asr`, …); local `parakeet`/`whisper-local` would need unbundled `onnxruntime`.
- Wake word uses the small Vosk Chinese model (~42 MB first download), accuracy depends on noise, no low-power DSP, continuous arming costs battery; re-arm after a service restart (auto-restore depends on Android background rules); commands after waking still use brain STT.
- System TTS depends on an installed Chinese voice; not a cloud neural voice.
- Keep-alive: Honor/Huawei need manual auto-start/background permissions and ignored battery optimizations; after reboot/process kill MediaProjection consent is lost and the agent must be started again; Android 14+ background microphone FGS restrictions may block boot auto-restore.
- Continuous mode has no echo cancellation; noisy rooms can trigger empty utterances; a ~0.8 s pause splits a sentence in two.
- If another app such as GKD takes over accessibility and disables Freehand's service, Volume Down shortcuts and AX actions stop working; keep both enabled. Notification pause/stop works without accessibility.
- Root `input text` is ASCII/digits only; Unicode needs Shizuku UiAutomation or accessibility/paste.
- No `freefall mcp` command or self-updater; remote brain lacks Android native commands.
- Updating `app/src/main/python/freefall` from `freefall-src/src/freefall` requires re-applying Android patches to `brain/loop.py`, `brain/prompt.py`, `commands.py`, `platforms.py`, `safety/gate.py`, `server/session.py`.
- `sms` only opens the composer, so there is no delivery receipt (1000-char limit); `brightness` writes value before manual mode; `timer`/`alarm` UI depends on the clock app; `open` aliases cover common system apps only.
- Fixed issues worth knowing: 512-frame mapping ring avoids `no_frame_mapping`; planner told to use `open "App"` instead of launcher clicks; 5 no-change turns stop as `stuck`; IME-covered taps click the underlying control; desktop chip hidden by default with a 权限 toggle.

## Layout

```
app/src/main/aidl/run/freefall/android/IDeviceControl.aidl  Shizuku user-service primitives
app/src/main/java/run/freefall/android/
  core/BrainClient.kt      WebSocket protocol client (OkHttp)
  core/Commands.kt         command grammar (port of lines.rs)
  core/Draw.kt             draw-line grammar
  core/Mapping.kt          frame px ↔ screen px + 512-frame ring
  core/Media.kt            binary media header
  core/Safety.kt           mode gate
  core/Endpoint.kt         brain URL parsing
  core/SpeechGate.kt       on-device VAD for continuous conversation
  Executor.kt              command execution per mode
  EmbeddedBrain.kt         starts/stops bundled Python brain (Chaquopy)
  FreefallService.kt       foreground service: session, queue, capture, voice, TTS, pause/resume/stop
  FreefallAccessibilityService.kt  AX tree, gestures, input, IME overlay guard, `open`
  DeviceControlService.kt  Shizuku user service (shell UID 2000, UiAutomation input/screenshot)
  ShizukuUserService.kt    Shizuku AIDL binding/helpers
  PrivilegedShell.kt       Root/Shizuku facade and status
  WakeWordEngine.kt        offline Vosk wake word (download/unzip/listen)
  WakeBootReceiver.kt      boot/unlock/update wake restore attempt
  OverlayController.kt     optional chip / bubble / confirm pill / drawing layer
  ScreenCapture.kt         MediaProjection → JPEG frames
  VoiceRecorder.kt         24 kHz PCM16 recorder
  MainActivity.kt          four tabs + permissions/keep-alive/chip toggle
app/src/main/python/freefall/  upstream package + Android patches
app/src/main/python/freefall_android.py  Kotlin↔Python bridge
```
