package run.freefall.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.PowerManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import run.freefall.android.core.BadCommand
import run.freefall.android.core.BrainClient
import run.freefall.android.core.BrainListener
import run.freefall.android.core.CommandResult
import run.freefall.android.core.Commands
import run.freefall.android.core.ConfirmationPolicy
import run.freefall.android.core.DisplayInfo
import run.freefall.android.core.ElementEntry
import run.freefall.android.core.ElementTable
import run.freefall.android.core.ElementTables
import run.freefall.android.core.Draw
import run.freefall.android.core.FrameMappings
import run.freefall.android.core.Line
import run.freefall.android.core.Mapping
import run.freefall.android.core.Mode
import run.freefall.android.core.Owner
import run.freefall.android.core.SpeechGate
import run.freefall.android.core.WireCommand
import run.freefall.android.core.parseEndpoint
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Foreground service (mediaProjection + microphone) that owns the whole
 * client session: the WebSocket to the Freefall brain, the screen stream, the
 * push-to-talk microphone, the overlay and the command queue.
 */
class FreefallService : Service(), BrainListener, ScreenCapture.Listener, FreefallAccessibilityService.Listener {

    companion object {
        const val ACTION_START = "run.freefall.android.action.START"
        const val ACTION_PAUSE = "run.freefall.android.action.PAUSE"
        const val ACTION_RESUME = "run.freefall.android.action.RESUME"
        const val ACTION_STOP = "run.freefall.android.action.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_URL = "url"
        const val EXTRA_MODE = "mode"
        const val EXTRA_CONSENT = "consent"
        const val EXTRA_SPEAK = "speak"
        private const val CHANNEL = "freefall_agent"
        private const val CHANNEL_RESULT = "freefall_result"
        private const val NOTIF_ID = 41
        private const val RESULT_NOTIF_ID = 42

        @Volatile
        var instance: FreefallService? = null
            private set
    }

    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freefall-exec").apply { isDaemon = true }
    }

    private val frames = FrameMappings(512)
    private val queueLock = Any()
    private val queue = ArrayDeque<WireCommand>()
    private var draining = false
    private var generation = 0

    private var client: BrainClient? = null
    private var capture: ScreenCapture? = null
    private var overlay: OverlayController? = null
    private var recorder: VoiceRecorder? = null
    private var executor: Executor? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    // Hands-free continuous conversation: the mic stays open, SpeechGate cuts
    // utterances, and the next one starts only after the brain's turn ends.
    private val gate = SpeechGate()
    private val bargeGate = SpeechGate(speechRms = 2200.0, quietChunks = 20, startChunks = 5, preRollChunks = 8)
    private val utterance = ArrayList<ByteArray>()
    @Volatile private var continuous = false
    @Volatile private var continuousBusy = false
    @Volatile private var talkActive = false
    @Volatile private var ttsSpeaking = false
    private var saySeq = 0
    @Volatile private var currentUtteranceId: String? = null
    @Volatile private var activeTaskId = ""
    @Volatile private var lastResultTaskId = ""
    @Volatile private var saidInTask = false
    @Volatile private var spokeErrorInTask = false
    @Volatile private var lastSpokenText = ""
    @Volatile private var lastSpokenAt = 0L
    // Voice wake word (Vosk offline model) with one-shot listening after wake.
    private var wakeEngine: WakeWordEngine? = null
    @Volatile private var wakeEnabled = false
    @Volatile private var continuousOneShot = false
    @Volatile private var oneShotWaitTts = false
    @Volatile private var pendingWakeListen = false
    @Volatile private var restartWakeAfterTts = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var useShizukuCapture = false
    private var useAccessibilityCapture = false
    private val elementTables = ElementTables(128)
    private var elementsEnabled = false
    private var elementSerial = 0
    private var lastElementSig = ""
    private var lastElementTableId: String? = null
    private var lastElementFrameW = 0
    private var lastElementFrameH = 0
    private var lastElementLogAt = 0L
    private val ocrLock = Any()
    private var ocrRecognizer: TextRecognizer? = null
    private var latinRecognizer: TextRecognizer? = null
    private val ocrWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freefall-ocr").apply { isDaemon = true }
    }
    @Volatile private var ocrBusy = false
    @Volatile private var lastOcrAttemptAt = 0L
    private data class OcrCache(
        val pkg: String,
        val list: List<ElementEntry>,
        val marked: ByteArray?,
        val width: Int,
        val height: Int,
        val at: Long,
    )
    @Volatile private var ocrCache: OcrCache? = null
    @Volatile private var shizukuCaptureRunning = false
    private var shizukuCaptureThread: Thread? = null
    private var lastFrameW = 1
    private var lastFrameH = 1
    @Volatile private var paused = false
    private var resumeContinuous = false
    private var resumeWake = false
    @Volatile private var blockedNoticePkg: String? = null
    private val wakeStartTimeout = Runnable {
        if (pendingWakeListen) {
            pendingWakeListen = false
            beginWakeListen()
        }
    }
    private val continuousWatchdog = Runnable {
        if (continuous && continuousBusy) {
            AgentBus.log("连续对话：等待回复超时，继续监听")
            continuousTurnDone()
        }
    }

    private val ttsListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) = ttsEnded(utteranceId)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = ttsEnded(utteranceId)
        override fun onError(utteranceId: String?, errorCode: Int) = ttsEnded(utteranceId)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = ttsEnded(utteranceId)
    }

    private fun ttsEnded(id: String?) {
        if (id == null || id != currentUtteranceId) return
        ttsSpeaking = false
        synchronized(gate) { gate.reset() }
        synchronized(bargeGate) { bargeGate.reset() }
        main.post {
            if (oneShotWaitTts) {
                oneShotWaitTts = false
                finishOneShot()
            } else if (pendingWakeListen) {
                pendingWakeListen = false
                beginWakeListen()
            } else if (restartWakeAfterTts) {
                restartWakeAfterTts = false
                armWakeEngine()
            } else {
                refreshLabel()
            }
        }
    }

    private fun onTtsInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (!ttsReady) {
            AgentBus.log("TTS 初始化失败（$status）")
            return
        }
        val t = tts ?: return
        runCatching {
            t.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            t.setSpeechRate(1.0f)
            val zh = listOf(Locale.SIMPLIFIED_CHINESE, Locale.CHINA, Locale.CHINESE)
                .firstOrNull { t.isLanguageAvailable(it) >= TextToSpeech.LANG_AVAILABLE }
            if (zh != null) t.language = zh
            AgentBus.log("TTS 就绪：${t.defaultEngine ?: "默认引擎"}，语言 ${t.language.toLanguageTag()}")
        }
    }

    /** Brain runtime strings are English; speak the known ones in Chinese (小爱同学式). */
    private fun localizeSpeech(raw: String): String {
        val s = raw.trim()
        Regex("^Stopped after (\\d+) turns? without finishing$").find(s)?.let {
            return "尝试了${it.groupValues[1]}轮仍未完成，已停止"
        }
        return when {
            s == "Task stopped: command failed or denied" -> "操作失败或被拒绝，任务已停止"
            s == "Task stopped: stopped" || s == "Task stopped" -> "任务已停止"
            s == "command failed or denied" -> "操作失败或被拒绝"
            s.startsWith("Task stopped: ") -> "任务已停止：" + localizeSpeech(s.removePrefix("Task stopped: "))
            s.startsWith("Task exceeded its time limit") -> "任务超时，已停止"
            s.startsWith("Stopped: the same actions kept repeating") -> "相同操作反复执行没有进展，已停止"
            s.startsWith("Stopped: every planned line was refused") -> "连续多轮操作都被拒绝，没有执行任何操作，已停止"
            s.contains("同一位置连续点击") -> "同一位置连续点击多轮仍未完成，已停止"
            s.startsWith("Task ended without verification") -> "任务结束，但未能确认结果"
            s.startsWith("Task failed") -> "任务失败" + if (s.contains(":")) "，请查看日志" else ""
            s.startsWith("Model call failed") -> "模型调用失败，请检查网络或设置"
            s.contains("No key for") && s.contains("speech") -> "缺少语音识别密钥，请在设置里填写"
            s.contains("permission is not granted") -> "缺少权限，请到权限页授权"
            s.matches(Regex("^“.*” did not run: .*")) -> {
                val reason = s.substringAfter("did not run:").trim()
                "操作未能执行：" + when {
                    reason.contains("no app or folder") -> "没有找到对应的应用"
                    reason.contains("only HTTP") -> "只支持网页链接或邮箱地址"
                    reason.contains("check the link") -> "请检查链接或邮箱地址"
                    reason.contains("screen changed") -> "屏幕内容已变化，请重试"
                    reason.contains("safety gate") -> "被安全策略拦截"
                    reason.contains("mode") || reason.contains("guide") -> "当前模式不允许执行"
                    else -> "操作失败或被拒绝"
                }
            }
            s.startsWith("instant:") -> when {
                s.contains("(ok)") -> "操作已完成"
                else -> "操作未能执行"
            }
            else -> s
        }
    }

    /** Speaks a reply, operation result or error through the system TTS (assistant-style voice). */
    private fun speakOut(text: String, kind: String) {
        val t = localizeSpeech(text)
        if (t.isEmpty() || !speakReplies || !ttsReady) return
        // A failed task emits both an error and a task outcome with the same text.
        val now = SystemClock.elapsedRealtime()
        if (t == lastSpokenText && now - lastSpokenAt < 1500) return
        lastSpokenText = t
        lastSpokenAt = now
        AgentBus.log("朗读（$kind）：${t.take(120)}")
        // Keep the continuous mic gate closed while TTS plays, or the mic
        // would hear the reply and send it back as a new request.
        synchronized(bargeGate) { bargeGate.reset() }
        ttsSpeaking = true
        main.post {
            val id = "freehand-say-${++saySeq}"
            currentUtteranceId = id
            val ok = runCatching { tts?.speak(t.take(600), TextToSpeech.QUEUE_FLUSH, null, id) }.getOrNull()
            if (ok != TextToSpeech.SUCCESS) {
                ttsSpeaking = false
                AgentBus.log("TTS 播放失败（$ok）")
            }
            refreshLabel()
        }
    }

    private var sessionMode: Mode = Mode.DRY_RUN
    private var driveConsent = false
    private var speakReplies = false
    private var screenW = 0
    private var screenH = 0
    private var running = false
    private var shuttingDown = false

    @Volatile
    private var stopped = false
    private var frameSeq = 0
    private val audioSeq = AtomicInteger(0)

    private var brainLabel = "Idle"
    private var brainDetail: String? = null

    private var lastPointerX = 0.0
    private var lastPointerY = 0.0
    private var lastStateSentAt = -10.0
    private var lastFrontmostApp: String? = null
    private var lastFrontmostBundle: String? = null
    private var lastFocusRole: String? = null
    private var lastFocusTitle: String? = null

    private val stateFlush = Runnable { sendStateNow() }

    override fun onCreate() {
        super.onCreate()
        instance = this
        AgentBus.init(this)
        PrivilegedShell.init(applicationContext)
        prefs = Prefs(this)
        tts = TextToSpeech(this) { status -> main.post { onTtsInit(status) } }
        runCatching { tts?.setOnUtteranceProgressListener(ttsListener) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs.wakeWord = false
                pauseAgentStateReset()
                shutdown("已停止")
                stopSelf()
            }
            ACTION_PAUSE -> pauseAgent()
            ACTION_RESUME -> resumeAgent()
            ACTION_START -> startAgent(intent)
            else -> if (!running) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown(null)
        instance = null
        tts?.shutdown()
        tts = null
        worker.shutdownNow()
        ocrWorker.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ lifecycle

    private fun startAgent(intent: Intent) {
        if (running) shutdown(null)
        val url = intent.getStringExtra(EXTRA_URL) ?: prefs.brainUrl
        val mode = Mode.parse(intent.getStringExtra(EXTRA_MODE) ?: prefs.mode.wire) ?: prefs.mode
        val consent = intent.getBooleanExtra(EXTRA_CONSENT, prefs.driveConsent)
        speakReplies = intent.getBooleanExtra(EXTRA_SPEAK, prefs.speakReplies)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        // Android 14 requires the mediaProjection FGS type to be live before
        // getMediaProjection(); do this first, before anything else can fail.
        createChannel()
        val notif = buildNotification("正在连接…")
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
        try {
            startForeground(NOTIF_ID, notif, types)
        } catch (t: Throwable) {
            AgentBus.log("无法在后台启动前台服务：${t.message ?: t.javaClass.simpleName}")
            stopSelf()
            return
        }

        val hasCapture = data != null && resultCode == Activity.RESULT_OK
        useShizukuCapture = false
        useAccessibilityCapture = false
        if (!hasCapture) {
            PrivilegedShell.init(applicationContext)
            if (FreefallAccessibilityService.isReady()) {
                useAccessibilityCapture = true
                AgentBus.log("未拿到录屏授权，改用无障碍截图（Android 11+）")
            } else if (PrivilegedShell.mode() == PrivilegedShell.Mode.SHIZUKU && PrivilegedShell.waitForShizukuService(2000)) {
                useShizukuCapture = true
                AgentBus.log("未拿到录屏授权，改用 Shizuku UiAutomation 截图")
            } else {
                failAndStop("没有拿到录屏授权")
                return
            }
        }

        sessionMode = mode
        driveConsent = consent
        stopped = false
        frameSeq = 0
        audioSeq.set(0)
        brainLabel = "Idle"
        brainDetail = null
        lastFrontmostApp = null
        lastFrontmostBundle = null
        lastFocusRole = null
        lastFocusTitle = null
        synchronized(frames) { frames.clear() }
        elementTables.clear()
        lastElementSig = ""
        lastElementTableId = null
        elementSerial = 0
        ocrCache = null
        lastOcrAttemptAt = 0L

        val ov = OverlayController(this, prefs, overlayCallbacks)
        val attached = ov.attach()
        overlay = ov
        if (attached) ov.setLabel("Idle", null)
        if (prefs.confirmations && !attached) {
            AgentBus.log("Overlay permission is missing: actions that need confirmation will be denied until it is granted.")
        }

        val (w, h) = ScreenCapture.screenSize(this)
        screenW = w
        screenH = h
        lastPointerX = w / 2.0
        lastPointerY = h / 2.0

        val ep = parseEndpoint(url)
        val useEmbedded = prefs.embeddedBrain && ep != null && ep.loopback
        val caps = ArrayList<String>()
        caps.add("ax.query")
        if (attached) {
            caps.add("draw")
            caps.add("draw.visible")
        }
        // Announce ax.elements up front: if accessibility connects a moment after
        // the session is created, tables start flowing without a missing capability.
        elementsEnabled = useEmbedded
        if (elementsEnabled) caps.add("ax.elements")
        val c = BrainClient(
            url = url,
            clientName = "freefall-android/0.1.0",
            displays = listOf(DisplayInfo(1, w.toDouble(), h.toDouble(), 1.0)),
            capabilities = caps,
            listener = this,
            platform = if (useEmbedded) "android" else "linux",
        )
        client = c
        executor = Executor(
            frames = frames,
            elements = elementTables,
            ax = { FreefallAccessibilityService.instance },
            now = { c.now() },
            onPointer = { x, y -> onPointerMoved(x, y) },
            native = AndroidNative(applicationContext),
        )
        recorder = VoiceRecorder(
            context = this,
            onChunk = { chunk -> onMicChunk(chunk, c) },
            onError = { msg -> AgentBus.log("麦克风：$msg") },
        )
        FreefallAccessibilityService.listener = this

        if (!useShizukuCapture && !useAccessibilityCapture) {
            val cap = ScreenCapture(this, { c.now() }, this)
            capture = cap
            val captureOk = cap.start(resultCode, data!!, w, h)
            if (!captureOk) {
                if (!shuttingDown) failAndStop("无法开始录屏")
                return
            }
        } else {
            capture = null
        }

        running = true
        Thread { AgentBus.log("高级输入：${PrivilegedShell.statusText(this)}") }.apply { isDaemon = true; start() }
        AgentBus.update {
            AgentBus.State(running = true, label = "Idle", detail = null, session = null, info = null, error = null)
        }
        if (useEmbedded) {
            // The brain only grants Drive mode / confirmations off to the app
            // that started it, proved by HMAC over a fresh nonce with this token.
            val ownerToken = Owner.randomHex()
            AgentBus.log("启动内置 brain（127.0.0.1:${ep.port}，provider=${prefs.provider}，decider=${prefs.decider}）…")
            updateNotification("正在启动内置 brain…")
            try {
                EmbeddedBrain.ensureStarted(this)
            } catch (e: Throwable) {
                failAndStop("内置 brain 初始化失败：${e.message ?: e.javaClass.simpleName}")
                return
            }
            EmbeddedBrain.start(
                EmbeddedBrain.Options(
                    home = filesDir.absolutePath,
                    host = "127.0.0.1",
                    port = ep.port,
                    provider = prefs.provider,
                    decider = prefs.decider,
                    stt = prefs.stt,
                    env = brainEnv() + (Owner.TOKEN_ENV to ownerToken),
                ),
                onLog = { line -> AgentBus.log("[brain] $line") },
                onDone = { ok, err ->
                    main.post {
                        if (!running || shuttingDown || client !== c) return@post
                        if (ok) {
                            AgentBus.log("内置 brain 已就绪，连接 $url（模式 ${mode.wire}，能力 ${caps.joinToString(",")}）")
                            updateNotification("正在连接 $url")
                            c.connect(mode, consent, confirmations = ConfirmationPolicy.sessionFlag(prefs.confirmations), ownerToken = ownerToken)
                        } else {
                            failAndStop("内置 brain 启动失败：${err ?: "未知错误"}")
                        }
                    }
                },
            )
        } else {
            if (prefs.embeddedBrain) {
                AgentBus.log("Brain 地址不是本机回环（127.0.0.1/localhost），跳过内置 brain，直接连接 $url")
            }
            AgentBus.log("连接 $url（模式 ${mode.wire}，能力 ${caps.joinToString(",")}）")
            updateNotification("正在连接 $url")
            c.connect(mode, consent, confirmations = ConfirmationPolicy.sessionFlag(prefs.confirmations))
        }
    }

    /** Keys and extra KEY=VALUE lines from settings, passed to the embedded brain's environment. */
    private fun brainEnv(): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        if (prefs.openrouterKey.isNotBlank()) env["OPENROUTER_API_KEY"] = prefs.openrouterKey
        if (prefs.openaiKey.isNotBlank()) env["OPENAI_API_KEY"] = prefs.openaiKey
        if (prefs.deepseekKey.isNotBlank()) env["DEEPSEEK_API_KEY"] = prefs.deepseekKey
        if (prefs.mimoKey.isNotBlank()) env["MIMO_API_KEY"] = prefs.mimoKey
        if (prefs.maxTurns > 0) env["FREEFALL_MAX_TURNS"] = prefs.maxTurns.toString()
        env["FREEFALL_MAX_SECONDS"] = "300"  // MiMo plans slower; 120 s cut off photo-to-WeChat mid-flow
        for (raw in prefs.extraEnv.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val i = line.indexOf('=')
            if (i <= 0) continue
            val k = line.substring(0, i).trim()
            val v = line.substring(i + 1).trim()
            if (Regex("[A-Za-z_][A-Za-z0-9_]*").matches(k) && v.isNotEmpty()) env[k] = v
        }
        return env
    }

    private fun shutdown(message: String?) {
        if (shuttingDown) return
        shuttingDown = true
        try {
            val wasActive = running || client != null || capture != null || overlay != null
            running = false
            stopped = true
            shizukuCaptureRunning = false
            shizukuCaptureThread = null
            useShizukuCapture = false
            useAccessibilityCapture = false
            paused = false
            resumeContinuous = false
            resumeWake = false
            continuous = false
            continuousBusy = false
            talkActive = false
            ttsSpeaking = false
            wakeEnabled = false
            continuousOneShot = false
            oneShotWaitTts = false
            pendingWakeListen = false
            restartWakeAfterTts = false
            synchronized(bargeGate) { bargeGate.reset() }
            runCatching { wakeEngine?.stop() }
            wakeEngine = null
            runCatching { wakeLock?.release() }
            wakeLock = null
            main.removeCallbacks(wakeStartTimeout)
            runCatching { tts?.stop() }
            main.removeCallbacks(continuousWatchdog)
            synchronized(gate) { gate.reset(); utterance.clear() }
            generation++
            synchronized(queueLock) { queue.clear() }
            FreefallAccessibilityService.listener = null
            if (recorder?.active == true) recorder?.stop()
            recorder = null
            overlay?.cancelConfirm()
            overlay?.detach()
            overlay = null
            EmbeddedBrain.stop()
            val c = client
            client = null
            c?.close()
            val cap = capture
            capture = null
            cap?.stop()
            executor = null
            elementsEnabled = false
            elementTables.clear()
            synchronized(ocrLock) {
                runCatching { ocrRecognizer?.close() }
                runCatching { latinRecognizer?.close() }
                ocrRecognizer = null
                latinRecognizer = null
            }
            synchronized(frames) { frames.clear() }
            brainLabel = "Idle"
            brainDetail = null
            if (message != null) AgentBus.log(message)
            if (wasActive || message != null) {
                AgentBus.update {
                    AgentBus.State(running = false, label = "Idle", detail = null, session = it.session, info = it.info, error = message)
                }
            }
        } finally {
            shuttingDown = false
        }
    }

    private fun failAndStop(message: String) {
        shutdown(message)
        stopSelf()
    }

    private fun fallbackScreenshot(): Bitmap? {
        if (useAccessibilityCapture) {
            val svc = FreefallAccessibilityService.instance ?: return null
            return svc.captureScreenshot()
        }
        if (useShizukuCapture) return ShizukuUserService.screenshot()
        return null
    }

    private fun startShizukuCapture() {
        if ((!useShizukuCapture && !useAccessibilityCapture) || shizukuCaptureRunning || !running) return
        shizukuCaptureRunning = true
        shizukuCaptureThread = Thread({
            while (shizukuCaptureRunning && running && !shuttingDown) {
                val c = client
                if (c != null && c.session != null && !c.closed) {
                    val bmp = fallbackScreenshot()
                    if (bmp != null) {
                        try {
                            val longEdge = maxOf(bmp.width, bmp.height).coerceAtLeast(1)
                            val scale = minOf(1.0, 1280.0 / longEdge)
                            var outW = (bmp.width * scale).roundToInt().coerceAtLeast(2)
                            var outH = (bmp.height * scale).roundToInt().coerceAtLeast(2)
                            if (outW % 2 == 1) outW -= 1
                            if (outH % 2 == 1) outH -= 1
                            val scaled = if (outW == bmp.width && outH == bmp.height) bmp
                                else Bitmap.createScaledBitmap(bmp, outW, outH, true)
                            val out = ByteArrayOutputStream()
                            if (scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)) {
                                onFrame(
                                    out.toByteArray(), outW, outH, c.now(),
                                    outW.toDouble() / screenW.coerceAtLeast(1),
                                )
                            }
                            if (scaled !== bmp) scaled.recycle()
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { bmp.recycle() }
                        }
                    }
                }
                try { Thread.sleep(if (useAccessibilityCapture) 520 else 450) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
        }, "freehand-shizuku-capture").apply { isDaemon = true; start() }
    }

    private fun stopShizukuCapture() {
        shizukuCaptureRunning = false
        shizukuCaptureThread = null
    }

    // ------------------------------------------------------------ activity / overlay API

    fun sendText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        val c = client
        if (!running || c == null || c.session == null || c.closed) {
            AgentBus.log("尚未连接到 brain，无法发送")
            return
        }
        clearPause()
        stopped = false
        c.sendTextRequest(t)
    }

    private fun pauseAgentStateReset() {
        paused = false
        resumeContinuous = false
        resumeWake = false
    }

    private fun clearPause() {
        if (!paused) return
        paused = false
        resumeContinuous = false
        resumeWake = false
        stopped = false
        brainLabel = "Listening"
        brainDetail = null
        updateWakeLock()
        refreshLabel()
    }

    /** Pauses listening/wake/TTS but keeps the brain session and service alive. */
    fun pauseAgent(detail: String = "已暂停，可在通知中继续或停止") {
        if (!running || paused) return
        paused = true
        resumeContinuous = continuous
        resumeWake = wakeEnabled || prefs.wakeWord
        if (continuous) {
            continuous = false
            continuousOneShot = false
            oneShotWaitTts = false
            continuousBusy = false
            main.removeCallbacks(continuousWatchdog)
            synchronized(gate) { gate.reset(); utterance.clear() }
            if (recorder?.active == true) recorder?.stop()
        }
        if (wakeEnabled || wakeEngine != null) {
            wakeEnabled = false
            pendingWakeListen = false
            restartWakeAfterTts = false
            oneShotWaitTts = false
            continuousOneShot = false
            synchronized(bargeGate) { bargeGate.reset() }
            main.removeCallbacks(wakeStartTimeout)
            wakeEngine?.stop()
            wakeEngine = null
        }
        talkActive = false
        if (recorder?.active == true) recorder?.stop()
        overlay?.setMicActive(false)
        runCatching { tts?.stop() }
        ttsSpeaking = false
        stopped = true
        dropPending("user-input", "bad_command: interrupted by the user")
        brainLabel = "Paused"
        brainDetail = detail
        updateWakeLock()
        refreshLabel()
        AgentBus.log(if (detail.contains("音量下键")) "已暂停：音量下键连按两次（可在通知中继续）" else "已暂停（可在通知中继续或停止）")
    }

    /** Resumes the voice mode that was active before pause. */
    fun resumeAgent() {
        if (!running || !paused) return
        val wasContinuous = resumeContinuous
        val wasWake = resumeWake || prefs.wakeWord
        paused = false
        stopped = false
        resumeContinuous = false
        resumeWake = false
        brainLabel = "Listening"
        brainDetail = null
        updateWakeLock()
        refreshLabel()
        AgentBus.log("已继续")
        if (wasContinuous) {
            startContinuousInternal(oneShot = false)
        } else if (wasWake) {
            wakeEnabled = true
            prefs.wakeWord = true
            armWakeEngine()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun updateWakeLock() {
        val need = running && !stopped && (wakeEnabled || continuous)
        if (need) {
            val pm = getSystemService(PowerManager::class.java) ?: return
            if (wakeLock?.isHeld != true) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Freehand:listen").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } else {
            runCatching { wakeLock?.release() }
            wakeLock = null
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the task away must not stop the foreground agent/wake word.
        if (running) AgentBus.log("应用已从最近任务移除，后台继续运行")
        super.onTaskRemoved(rootIntent)
    }

    fun startTalk() {
        if (!running) {
            AgentBus.log("请先在 Freefall 中启动代理")
            return
        }
        clearPause()
        if (wakeEnabled) stopWakeWord()
        if (continuous) {
            AgentBus.log("连续对话中，直接说话即可（先关闭连续对话再用按住说话）")
            return
        }
        val rec = recorder ?: return
        if (rec.active) return
        stopped = false
        dropPending("user-input", "bad_command: interrupted by the user")
        audioSeq.set(0)
        talkActive = true
        if (!rec.start()) {
            talkActive = false
            return
        }
        overlay?.setMicActive(true)
        refreshLabel()
    }

    fun stopTalk() {
        if (continuous) return
        val rec = recorder ?: return
        if (!rec.active) return
        rec.stop()
        talkActive = false
        overlay?.setMicActive(false)
        if (rec.chunksSent == 0) {
            // Don't make the brain answer audio_empty for a tap with no recording.
            AgentBus.log("按住时间太短，没录到声音（请按住约半秒再说）")
            refreshLabel()
            return
        }
        runCatching { client?.sendAudioEnd(lastPointerX, lastPointerY) }
        brainLabel = "Thinking"
        refreshLabel()
    }

    fun startContinuous() {
        clearPause()
        if (wakeEnabled) stopWakeWord()
        continuousOneShot = false
        startContinuousInternal(oneShot = false)
    }

    private fun startContinuousInternal(oneShot: Boolean) {
        if (!running) {
            AgentBus.log("请先在 Freefall 中启动代理")
            return
        }
        val c = client
        if (c == null || c.session == null || c.closed) {
            AgentBus.log("尚未连接到 brain，无法开启连续对话")
            if (oneShot) armWakeEngine()
            return
        }
        val rec = recorder ?: return
        if (continuous) return
        if (rec.active) {
            AgentBus.log("正在按住说话，松开后再开启连续对话")
            if (oneShot) armWakeEngine()
            return
        }
        stopped = false
        dropPending("user-input", "bad_command: interrupted by the user")
        synchronized(gate) { gate.reset(); utterance.clear() }
        continuousBusy = false
        audioSeq.set(0)
        continuousOneShot = oneShot
        continuous = true
        updateWakeLock()
        if (!rec.start()) {
            continuous = false
            continuousOneShot = false
            if (oneShot) armWakeEngine()
            return
        }
        overlay?.setMicActive(true)
        brainLabel = "Listening"
        brainDetail = null
        refreshLabel()
        AgentBus.log(if (oneShot) "语音唤醒：在，请说" else "连续对话已开启：直接说话，停顿后自动发送")
    }

    fun startWakeWord() {
        if (!running) {
            AgentBus.log("请先在 Freefall 中启动代理")
            return
        }
        clearPause()
        if (continuous) stopContinuous()
        val rec = recorder
        if (rec?.active == true) {
            AgentBus.log("正在按住说话，松开后再开启语音唤醒")
            return
        }
        if (wakeEnabled) return
        stopped = false
        continuousOneShot = false
        pendingWakeListen = false
        restartWakeAfterTts = false
        oneShotWaitTts = false
        wakeEnabled = true
        prefs.wakeWord = true
        updateWakeLock()
        refreshLabel()
        AgentBus.log("语音唤醒已开启（唤醒词：小爱同学），正在准备离线中文模型…")
        armWakeEngine()
    }

    fun stopWakeWord() {
        if (!wakeEnabled && wakeEngine == null) return
        wakeEnabled = false
        pendingWakeListen = false
        restartWakeAfterTts = false
        oneShotWaitTts = false
        continuousOneShot = false
        synchronized(bargeGate) { bargeGate.reset() }
        main.removeCallbacks(wakeStartTimeout)
        wakeEngine?.stop()
        wakeEngine = null
        prefs.wakeWord = false
        updateWakeLock()
        if (!continuous) overlay?.setMicActive(false)
        refreshLabel()
        AgentBus.log("语音唤醒已关闭")
    }

    private fun armWakeEngine() {
        if (!wakeEnabled || !running || stopped || continuous || wakeEngine?.active == true) return
        val eng = WakeWordEngine(
            context = applicationContext,
            onReady = {
                main.post {
                    if (wakeEnabled) {
                        AgentBus.log("语音唤醒已就绪：直接说「小爱同学」")
                        refreshLabel()
                    }
                }
            },
            onWake = { phrase -> main.post { onWakeWord(phrase) } },
            onError = { msg ->
                main.post {
                    if (wakeEnabled) {
                        AgentBus.log("语音唤醒失败：$msg")
                        stopWakeWord()
                        AgentBus.update { it.copy(error = "语音唤醒失败：$msg") }
                    }
                }
            },
        )
        wakeEngine = eng
        eng.start()
        updateWakeLock()
        refreshLabel()
    }

    private fun onWakeWord(phrase: String) {
        if (!wakeEnabled || !running) return
        AgentBus.log("语音唤醒：听到「$phrase」")
        wakeEngine?.stop()
        wakeEngine = null
        pendingWakeListen = true
        if (speakReplies && ttsReady) {
            speakOut("在", "唤醒")
            main.removeCallbacks(wakeStartTimeout)
            main.postDelayed(wakeStartTimeout, 1500)
        } else {
            pendingWakeListen = false
            beginWakeListen()
        }
        refreshLabel()
    }

    private fun beginWakeListen() {
        if (!wakeEnabled || !running || stopped || continuous) return
        startContinuousInternal(oneShot = true)
    }

    fun stopContinuous() {
        if (!continuous) return
        continuous = false
        continuousOneShot = false
        oneShotWaitTts = false
        continuousBusy = false
        talkActive = false
        main.removeCallbacks(continuousWatchdog)
        synchronized(gate) { gate.reset(); utterance.clear() }
        val rec = recorder
        if (rec?.active == true) rec.stop()
        overlay?.setMicActive(false)
        updateWakeLock()
        brainLabel = "Idle"
        brainDetail = null
        refreshLabel()
        AgentBus.log("连续对话已关闭")
    }

    private fun bargeIn(c: BrainClient) {
        AgentBus.log("语音打断：检测到用户说话，停止播报并打断当前回复")
        currentUtteranceId = null
        ttsSpeaking = false
        synchronized(bargeGate) { bargeGate.reset() }
        synchronized(gate) { gate.reset(); utterance.clear() }
        pendingWakeListen = false
        restartWakeAfterTts = false
        oneShotWaitTts = false
        if (continuousBusy) {
            continuousBusy = false
            dropPending("escape", "bad_command: interrupted by the user")
        }
        brainLabel = "Listening"
        brainDetail = "语音打断"
        main.post {
            runCatching { tts?.stop() }
            refreshLabel()
        }
    }

    private fun onMicChunk(chunk: ByteArray, c: BrainClient) {
        if (!running || c.session == null || c.closed) return
        if (!continuous) {
            if (talkActive) c.sendAudio(audioSeq.getAndIncrement(), chunk)
            return
        }
        var bargeParts: List<ByteArray>? = null
        if (ttsSpeaking) {
            val b = synchronized(bargeGate) { bargeGate.feed(chunk) }
            if (!b.started) return
            bargeParts = b.chunks
            bargeIn(c)
        }
        var started = false
        var parts: List<ByteArray>? = null
        synchronized(gate) {
            if (stopped) {
                gate.reset()
                utterance.clear()
                return
            }
            if (continuousBusy) {
                if (bargeParts == null) {
                    gate.reset()
                    utterance.clear()
                    return
                }
                continuousBusy = false
            }
            if (bargeParts != null) {
                val out = gate.beginFromBuffered(bargeParts)
                utterance.clear()
                utterance.addAll(out.chunks)
                started = true
            } else {
                val out = gate.feed(chunk)
                if (out.chunks.isNotEmpty()) utterance.addAll(out.chunks)
                started = out.started
                if (out.ended && utterance.isNotEmpty()) {
                    // Whole utterance is buffered locally: stopping mid-sentence sends nothing.
                    parts = utterance.toList()
                    utterance.clear()
                    gate.reset()
                    continuousBusy = true
                    audioSeq.set(0)
                    brainLabel = "Thinking"
                    brainDetail = null
                    for (part in parts!!) c.sendAudio(audioSeq.getAndIncrement(), part)
                    c.sendAudioEnd(lastPointerX, lastPointerY)
                }
            }
        }
        val sent = parts
        if (sent == null) {
            if (bargeParts != null) main.post { refreshLabel() }
            else if (started) main.post { overlay?.setMicActive(true); refreshLabel() }
            return
        }
        AgentBus.log("连续对话：说完了，发送 ${"%.1f".format(Locale.US, sent.sumOf { it.size } / 48000.0)} 秒语音")
        main.post {
            armContinuousWatchdog()
            refreshLabel()
        }
    }

    private fun armContinuousWatchdog() {
        main.removeCallbacks(continuousWatchdog)
        main.postDelayed(continuousWatchdog, 120_000)
    }

    private fun continuousTurnDone() {
        if (!continuous || !continuousBusy) return
        continuousBusy = false
        main.removeCallbacks(continuousWatchdog)
        synchronized(gate) { gate.reset(); utterance.clear() }
        if (continuousOneShot) {
            if (ttsSpeaking) {
                oneShotWaitTts = true
                brainLabel = "Speaking"
                brainDetail = null
                refreshLabel()
                return
            }
            finishOneShot()
            return
        }
        brainLabel = "Listening"
        brainDetail = null
        refreshLabel()
    }

    private fun finishOneShot() {
        continuousOneShot = false
        continuous = false
        continuousBusy = false
        val rec = recorder
        if (rec?.active == true) rec.stop()
        overlay?.setMicActive(false)
        updateWakeLock()
        brainLabel = "Idle"
        brainDetail = null
        refreshLabel()
        if (wakeEnabled) {
            if (ttsSpeaking) restartWakeAfterTts = true
            else armWakeEngine()
        }
    }

    fun stopEverything() {
        if (!running) return
        val rec = recorder
        if (rec?.active == true && !continuous) {
            rec.stop()
            talkActive = false
            overlay?.setMicActive(false)
            runCatching { client?.sendAudioEnd(lastPointerX, lastPointerY) }
        }
        if (paused) return
        dropPending("escape", "bad_command: interrupted by the user")
        pauseAgent("已暂停（音量下键 ×2）")
    }

    fun updateDriveConsent(consent: Boolean) {
        driveConsent = consent
        client?.updateDriveConsent(consent)
    }

    fun updateOverlayChip(show: Boolean) {
        overlay?.setChipVisible(show)
    }

    fun updateSpeakReplies(enabled: Boolean) {
        speakReplies = enabled
        if (!enabled) {
            ttsSpeaking = false
            runCatching { tts?.stop() }
            refreshLabel()
        }
    }

    private val overlayCallbacks = object : OverlayController.Callbacks {
        override fun onMicDown() {
            if (continuous) stopContinuous()
            else {
                if (wakeEnabled) stopWakeWord()
                startTalk()
            }
        }

        override fun onMicUp() {
            if (!continuous) stopTalk()
        }

        override fun onOpenApp() {
            main.post {
                val i = Intent(this@FreefallService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                runCatching { startActivity(i) }
            }
        }

        override fun onStopAll() = stopEverything()

        override fun onConfirmReply(confirmId: String, approved: Boolean) {
            client?.sendConfirmReply(confirmId, approved)
            AgentBus.log(if (approved) "已确认执行" else "已取消")
        }
    }

    // ------------------------------------------------------------ labels / state

    private fun refreshLabel() {
        val shown = when {
            ttsSpeaking -> "Speaking"
            continuous -> if (continuousBusy) brainLabel.ifEmpty { "Thinking" } else "Listening"
            wakeEnabled && !pendingWakeListen -> "Listening"
            recorder?.active == true -> "Listening"
            brainLabel.isNullOrEmpty() || brainLabel == "Listening" -> "Idle"
            else -> brainLabel
        }
        overlay?.setLabel(shown, brainDetail)
        AgentBus.update { it.copy(label = shown, detail = brainDetail, continuous = continuous, wake = wakeEnabled, paused = paused) }
        updateNotification("$shown${brainDetail?.let { d -> " · $d" } ?: ""}")
    }

    private fun onPointerMoved(x: Double, y: Double) {
        lastPointerX = x
        lastPointerY = y
        scheduleState()
    }

    private fun scheduleState() {
        val c = client ?: return
        if (c.session == null || c.closed) return
        val wait = 0.3 - (c.now() - lastStateSentAt)
        if (wait <= 0) {
            sendStateNow()
        } else {
            main.removeCallbacks(stateFlush)
            main.postDelayed(stateFlush, (wait * 1000).toLong() + 10)
        }
    }

    private fun sendStateNow() {
        val c = client ?: return
        if (c.session == null || c.closed) return
        lastStateSentAt = c.now()
        c.sendClientState(
            held = emptyList(),
            frontmostApp = lastFrontmostApp,
            frontmostBundle = lastFrontmostBundle,
            pointerX = lastPointerX,
            pointerY = lastPointerY,
            consent = driveConsent,
            axFocusRole = lastFocusRole,
            axFocusTitle = lastFocusTitle,
        )
    }

    // ------------------------------------------------------------ accessibility listener

    override fun onForegroundChanged(app: String, pkg: String, focusRole: String?, focusTitle: String?) {
        main.post {
            lastFrontmostApp = app
            lastFrontmostBundle = pkg
            lastFocusRole = focusRole
            lastFocusTitle = focusTitle
            if (pkg in prefs.blockedApps) {
                if (blockedNoticePkg != pkg) {
                    blockedNoticePkg = pkg
                    AgentBus.log("隐私黑名单：$app（$pkg）在前台，暂停发送屏幕并拒绝操作")
                }
            } else if (blockedNoticePkg != null) {
                blockedNoticePkg = null
                AgentBus.log("隐私黑名单：已离开受限应用，恢复发送屏幕")
            }
            scheduleState()
        }
    }

    override fun onStopGesture() {
        main.post { stopEverything() }
    }

    override fun onAccessibilityReadyChanged(ready: Boolean) {
        AgentBus.log(if (ready) "无障碍服务已连接" else "无障碍服务已断开")
    }

    override fun onGestureState(active: Boolean) {
        // While the agent taps/swipes, let touches pass through the overlay chip
        // so it cannot steal the tap (or turn continuous mode off by accident).
        overlay?.setChipPassThrough(active)
    }

    // ------------------------------------------------------------ brain listener

    override fun onOpen() {
        AgentBus.log("WebSocket 已连接，发送 session.create…")
    }

    override fun onSessionCreated(
        session: String,
        brain: String,
        provider: String?,
        decider: String?,
        stt: String?,
        voiceLocal: Boolean,
    ) {
        val info = buildString {
            append("brain=").append(brain)
            provider?.let { append(" · provider=").append(it) }
            decider?.let { append(" · decider=").append(it) }
            stt?.let { append(" · stt=").append(it) }
            if (voiceLocal) append(" · 本地语音识别")
        }
        AgentBus.update { it.copy(running = true, session = session, info = info, error = null) }
        AgentBus.log("会话已建立 session=$session（$info）")
        updateNotification("已连接 · $brain")
        sendStateNow()
        if (useShizukuCapture || useAccessibilityCapture) startShizukuCapture()
        if (prefs.wakeWord && !wakeEnabled && !continuous) {
            main.postDelayed({ if (running && !wakeEnabled && !continuous) startWakeWord() }, 800)
        }
    }

    override fun onLabel(label: String, detail: String?) {
        // "Listening" is the brain's resting label; like "Paused" it means the
        // user took over, so pending commands are dropped (LabelUpdated in the schema).
        if (label == "Listening" || label == "Paused") {
            dropPending("user-input", "bad_command: interrupted by the user")
        }
        brainLabel = label
        brainDetail = detail
        main.post {
            refreshLabel()
            if (continuous) {
                when (label) {
                    "Listening" -> continuousTurnDone()
                    "Paused" -> stopContinuous()
                }
            }
        }
    }

    override fun onSay(text: String) {
        if (text.isBlank()) return
        overlay?.say(text)
        AgentBus.log("说：$text")
        saidInTask = true
        speakOut(text, "回复")
    }

    override fun onTask(taskId: String, state: String, title: String, notes: List<String>) {
        val note = notes.lastOrNull()?.takeIf { it.isNotBlank() }
        AgentBus.log("任务 ${taskId.ifEmpty { "-" }} [$state] $title${note?.let { " — ${it.take(160)}" } ?: ""}")
        when (state) {
            "active", "queued" -> {
                if (taskId.isNotEmpty() && taskId != activeTaskId) {
                    activeTaskId = taskId
                    lastResultTaskId = ""
                    saidInTask = false
                    spokeErrorInTask = false
                }
                if (continuous && !continuousBusy) {
                    continuousBusy = true
                    synchronized(gate) { gate.reset(); utterance.clear() }
                    main.post { refreshLabel() }
                }
            }
            "done", "stopped" -> {
                // Speak the outcome unless the brain already gave a say reply for this task.
                if (taskId != lastResultTaskId) {
                    lastResultTaskId = taskId
                    if (!saidInTask && !spokeErrorInTask) note?.let { speakOut(it, "结果") }
                    saidInTask = false
                    notifyTaskFinished(state, note ?: title)
                }
                if (continuous) main.post { continuousTurnDone() }
            }
        }
    }

    override fun onCommands(cmds: List<WireCommand>) {
        if (cmds.isEmpty()) return
        synchronized(queueLock) {
            queue.addAll(cmds)
            if (!draining) {
                draining = true
                worker.execute { drainQueue() }
            }
        }
    }

    override fun onConfirmRequest(confirmId: String, summary: String, countdownS: Double) {
        AgentBus.log("请求确认：$summary")
        val ov = overlay
        if (ov != null && ConfirmationPolicy.route(ov.isAttached) == ConfirmationPolicy.Route.ASK_USER) {
            ov.showConfirm(confirmId, summary, countdownS)
        } else {
            AgentBus.log("Confirmation denied because the overlay permission is missing: $summary")
            client?.sendConfirmReply(confirmId, false)
        }
    }

    override fun onSafety(cmdId: String, target: Pair<Double, Double>?, risk: Double?, outcome: String?, withdrawn: Boolean) {
        val bits = buildList {
            add(cmdId)
            outcome?.let { add(it) }
            risk?.let { add("risk=" + String.format(Locale.US, "%.2f", it)) }
            if (withdrawn) add("withdrawn")
        }
        AgentBus.log("安全检查 ${bits.joinToString(" ")}")
    }

    override fun onAxQuery(queryId: String?, app: String?) {
        if (queryId.isNullOrEmpty()) return
        worker.execute { answerAxQuery(queryId, app) }
    }

    override fun onError(code: String, message: String) {
        AgentBus.log("brain 错误 [$code] $message")
        if (code != "speech_fallback") {
            AgentBus.update { it.copy(error = "$code: $message") }
        }
        // Routine silence / busy notices are not worth speaking aloud.
        val quiet = code == "speech_fallback" || (
            code in setOf("audio", "audio_busy", "audio_empty") && (
                message.contains("No speech", ignoreCase = true) ||
                    message.contains("No audio", ignoreCase = true) ||
                    message.contains("Still transcribing", ignoreCase = true)
                )
            )
        if (!quiet) {
            spokeErrorInTask = true
            speakOut(message, "错误")
        }
        // No speech / transcription failures never start a task, so resume listening here.
        if (code in setOf("audio", "audio_busy", "audio_empty", "speech_fallback")) {
            main.post { continuousTurnDone() }
        }
    }

    override fun onInkDraw(shape: String, params: JSONObject, color: String?, ttlMs: Long?) {
        // ink.draw is the brain's transient "about to act here" pulse; the
        // action itself arrives as a command, so nothing is drawn here.
    }

    override fun onClosed(reason: String?) {
        if (shuttingDown) return
        AgentBus.log("连接已关闭${reason?.let { "：$it" } ?: ""}")
        main.post { failAndStop("连接已关闭${reason?.let { "：$it" } ?: ""}") }
    }

    override fun onFailure(error: String) {
        if (shuttingDown) return
        AgentBus.log("连接失败：$error")
        main.post { failAndStop("连接失败：$error") }
    }

    // ------------------------------------------------------------ command queue

    private fun dropPending(scope: String, errorMessage: String?) {
        val c = client ?: return
        val ids: List<String>
        synchronized(queueLock) {
            ids = queue.map { it.cmdId }
            queue.clear()
            generation++
        }
        if (ids.isEmpty() && scope != "escape") return
        if (errorMessage != null && ids.isNotEmpty()) {
            c.sendResults(ids.map { CommandResult(it, false, c.now(), error = errorMessage) })
        }
        c.sendNack(scope, ids, emptyList())
    }

    private fun drainQueue() {
        while (true) {
            val next: WireCommand
            synchronized(queueLock) {
                next = queue.removeFirstOrNull() ?: run {
                    draining = false
                    return
                }
            }
            val c = client ?: continue
            val parsed = try {
                Commands.parse(next.line)
            } catch (_: BadCommand) {
                null
            }
            if (parsed is Line.Wait) {
                // Wait pauses the queue; a takeover drops the rest.
                try {
                    Thread.sleep(parsed.ms.coerceIn(0, Commands.MAX_WAIT_MS))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            val result = runCommand(next)
            AgentBus.log(
                "命令 ${next.line.take(160)} → " +
                    if (result.ok) "ok ${result.observed?.toString()?.take(120).orEmpty()}" else "FAILED ${result.error.orEmpty()}",
            )
            c.sendResults(listOf(result))
        }
    }

    private fun runCommand(cmd: WireCommand): CommandResult {
        val c = client
        val at = c?.now() ?: 0.0
        if (stopped) return CommandResult(cmd.cmdId, false, at, error = "bad_command: stopped by the user")
        if (lastFrontmostBundle != null && lastFrontmostBundle in prefs.blockedApps) {
            return CommandResult(cmd.cmdId, false, at, error = "blocked_app: this app is on the privacy blocklist")
        }
        val trimmed = cmd.line.trim()
        val word = trimmed.takeWhile { it.isLetterOrDigit() || it == '_' }.lowercase(Locale.US)
        if (word.startsWith("el_")) {
            return CommandResult(cmd.cmdId, false, at, error = "bad_command: element drawings need ax.elements")
        }
        if (word in Draw.VERBS || word in Draw.ALIASES) return runDraw(cmd, at)
        val ex = executor ?: return CommandResult(cmd.cmdId, false, at, error = "bad_command: not connected")
        return ex.run(cmd, sessionMode, driveConsent, stopped)
    }

    private fun runDraw(cmd: WireCommand, at: Double): CommandResult {
        val ov = overlay
        if (ov == null || !ov.isAttached) return CommandResult(cmd.cmdId, false, at, error = "draw_paused")
        val spec = try {
            Draw.parse(cmd.line)
        } catch (e: BadCommand) {
            return CommandResult(cmd.cmdId, false, at, error = "bad_command: ${e.message}")
        } ?: return CommandResult(cmd.cmdId, false, at, error = "bad_command: not a drawing")
        val seq = cmd.frameSeq ?: cmd.seq
        val mapping = (if (seq != null) synchronized(frames) { frames.get(seq) } else null)
            ?: synchronized(frames) { frames.newest() }
            ?: return CommandResult(cmd.cmdId, false, at, error = "no_frame_mapping")
        return when (spec.verb) {
            "clear" -> {
                ov.clearDrawings()
                CommandResult(cmd.cmdId, true, at, observed = JSONObject().put("via", "overlay"))
            }
            "erase" -> {
                if (spec.id != null) {
                    ov.eraseDrawing(spec.id)
                } else if (spec.x != null && spec.y != null && spec.w != null && spec.h != null) {
                    ov.eraseRect(spec.x, spec.y, spec.w, spec.h, mapping)
                }
                CommandResult(cmd.cmdId, true, at, observed = JSONObject().put("via", "overlay"))
            }
            else -> {
                if (ov.addDrawing(spec, mapping)) {
                    CommandResult(cmd.cmdId, true, at, observed = JSONObject().put("via", "overlay"))
                } else {
                    CommandResult(cmd.cmdId, false, at, error = "draw_limit")
                }
            }
        }
    }

    private fun answerAxQuery(queryId: String, app: String?) {
        val c = client ?: return
        val svc = FreefallAccessibilityService.instance
        val fallbackCapture = useShizukuCapture || useAccessibilityCapture
        val fw = capture?.captureW ?: if (fallbackCapture) lastFrameW else 0
        val fh = capture?.captureH ?: if (fallbackCapture) lastFrameH else 0
        val elements = if (svc != null && fw > 0 && fh > 0) {
            try {
                svc.collectElements(screenW, screenH, fw, fh)
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        c.sendAxResult(queryId, app ?: svc?.currentLabel(), elements, if (fw > 0 && fh > 0) fw to fh else null)
    }

    // ------------------------------------------------------------ screen capture listener

    override fun onFrame(jpeg: ByteArray, width: Int, height: Int, captured: Double, scale: Double) {
        if (!running || shuttingDown) return
        if (lastFrontmostBundle != null && lastFrontmostBundle in prefs.blockedApps) return
        val c = client ?: return
        if (c.session == null || c.closed) return
        lastFrameW = width
        lastFrameH = height
        val seq = synchronized(frames) {
            frameSeq += 1
            frames.put(frameSeq, Mapping(doubleArrayOf(0.0, 0.0, screenW.toDouble(), screenH.toDouble()), width, height))
            frameSeq
        }
        if (elementsEnabled) {
            val prep = prepareElementTable(width, height, jpeg)
            val outJpeg = prep?.marked ?: jpeg
            c.sendFrame(seq, outJpeg, width, height, captured, scale)
            if (prep != null) sendPreparedElements(c, seq, width, height, prep)
        } else {
            c.sendFrame(seq, jpeg, width, height, captured, scale)
        }
    }

    /** On-device Chinese + Latin OCR in parallel -> numbered elements when the app hides its AX tree. */
    private fun ocrElements(jpeg: ByteArray, width: Int, height: Int): List<ElementEntry> {
        val bmp = try {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        } catch (_: Throwable) {
            null
        } ?: return emptyList()
        try {
            val zh = AtomicReference<Text?>()
            val latin = AtomicReference<Text?>()
            val latch = CountDownLatch(2)
            val image = InputImage.fromBitmap(bmp, 0)
            synchronized(ocrLock) {
                val zhRec = ocrRecognizer ?: TextRecognition.getClient(
                    ChineseTextRecognizerOptions.Builder().build(),
                ).also { ocrRecognizer = it }
                val latinRec = latinRecognizer ?: TextRecognition.getClient(
                    TextRecognizerOptions.DEFAULT_OPTIONS,
                ).also { latinRecognizer = it }
                zhRec.process(image)
                    .addOnSuccessListener { t -> zh.set(t); latch.countDown() }
                    .addOnFailureListener { latch.countDown() }
                latinRec.process(image)
                    .addOnSuccessListener { t -> latin.set(t); latch.countDown() }
                    .addOnFailureListener { latch.countDown() }
                latch.await(1400, TimeUnit.MILLISECONDS)
            }
            val sx = width.toDouble() / bmp.width.coerceAtLeast(1)
            val sy = height.toDouble() / bmp.height.coerceAtLeast(1)
            data class Box(val text: String, val x: Int, val y: Int, val w: Int, val h: Int)
            val boxes = ArrayList<Box>()
            fun add(result: Text?) {
                if (result == null) return
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val text = line.text.trim().replace(Regex("\\s+"), " ")
                        if (text.isEmpty() || text.length > 120) continue
                        val r = line.boundingBox ?: continue
                        val fx = (r.left * sx).roundToInt().coerceAtLeast(0)
                        val fy = (r.top * sy).roundToInt().coerceAtLeast(0)
                        val fw = (r.width() * sx).roundToInt().coerceAtLeast(1)
                        val fh = (r.height() * sy).roundToInt().coerceAtLeast(1)
                        if (fw * fh < 16) continue
                        val cx = fx + fw / 2
                        val cy = fy + fh / 2
                        if (cx !in 0 until width || cy !in 0 until height) continue
                        boxes.add(Box(text, fx, fy, fw, fh))
                    }
                }
            }
            add(zh.get())
            add(latin.get())
            if (boxes.isEmpty()) return emptyList()
            // Both recognizers read the same lines; keep one box per region,
            // preferring the longer / CJK reading.
            fun score(s: String) = s.length * 2 + s.count { it.code in 0x4e00..0x9fff }
            val merged = ArrayList<Box>()
            for (b in boxes) {
                val hit = merged.indexOfFirst { o ->
                    val ix = minOf(o.x + o.w, b.x + b.w) - maxOf(o.x, b.x)
                    val iy = minOf(o.y + o.h, b.y + b.h) - maxOf(o.y, b.y)
                    if (ix <= 0 || iy <= 0) return@indexOfFirst false
                    val inter = ix.toLong() * iy
                    val small = minOf(o.w.toLong() * o.h, b.w.toLong() * b.h).coerceAtLeast(1)
                    inter * 100 / small >= 55
                }
                if (hit < 0) {
                    merged.add(b)
                } else if (score(b.text) > score(merged[hit].text)) {
                    val o = merged[hit]
                    val left = minOf(o.x, b.x)
                    val top = minOf(o.y, b.y)
                    val right = maxOf(o.x + o.w, b.x + b.w)
                    val bottom = maxOf(o.y + o.h, b.y + b.h)
                    merged[hit] = Box(b.text, left, top, right - left, bottom - top)
                }
            }
            merged.sortWith(compareBy<Box> { it.y }.thenBy { it.x })
            return merged.take(90).mapIndexed { i, b ->
                ElementEntry(
                    n = i + 1, role = "text", title = b.text,
                    x = b.x, y = b.y, w = b.w, h = b.h,
                )
            }
        } catch (_: Throwable) {
            return emptyList()
        } finally {
            runCatching { bmp.recycle() }
        }
    }

    private data class PreparedTable(
        val list: List<ElementEntry>,
        val truncated: Boolean,
        val source: String,
        val pkg: String?,
        val marked: ByteArray? = null,
    )

    /** Run OCR off the capture thread so frames, voice and chat never wait on ML Kit. */
    private fun scheduleOcr(jpeg: ByteArray, width: Int, height: Int, pkg: String) {
        if (ocrBusy) return
        ocrBusy = true
        lastOcrAttemptAt = SystemClock.elapsedRealtime()
        ocrWorker.execute {
            try {
                val ocr = ocrElements(jpeg, width, height)
                if (ocr.isNotEmpty()) {
                    val marked = drawOcrMarks(jpeg, ocr, width, height)
                    val live = FreefallAccessibilityService.instance
                    val nowPkg = live?.lastElementPackage ?: live?.currentPackageName()
                    if (nowPkg == null || nowPkg == pkg) {
                        ocrCache = OcrCache(pkg, ocr, marked, width, height, SystemClock.elapsedRealtime())
                    }
                }
            } catch (_: Throwable) {
            } finally {
                ocrBusy = false
            }
        }
    }

    private fun prepareElementTable(width: Int, height: Int, jpeg: ByteArray): PreparedTable? {
        val svc = FreefallAccessibilityService.instance ?: return null
        if (lastFrontmostBundle != null && lastFrontmostBundle in prefs.blockedApps) return null
        var source = "AX"
        var truncated: Boolean
        var list: List<ElementEntry>
        try {
            val (axList, axTrunc) = svc.collectElementTable(screenW, screenH, width, height)
            list = axList
            truncated = axTrunc
        } catch (_: Throwable) {
            return null
        }
        val useful = list.count {
            !it.title.isNullOrBlank() || !it.label.isNullOrBlank() || !it.placeholder.isNullOrBlank() ||
                !it.id.isNullOrBlank() || it.role == "textfield"
        }
        val pkg = svc.lastElementPackage ?: svc.currentPackageName()
        var marked: ByteArray? = null
        if (list.isEmpty() || useful == 0) {
            val skipOcr = pkg == null || pkg == packageName || pkg == "com.android.systemui"
            if (!skipOcr && pkg != null) {
                val cache = ocrCache
                val samePkg = cache != null && cache.pkg == pkg
                if (samePkg && cache != null) {
                    list = cache.list
                    truncated = false
                    source = "OCR"
                    marked = if (cache.width == width && cache.height == height) cache.marked else null
                }
                val nowMs = SystemClock.elapsedRealtime()
                val last = maxOf(lastOcrAttemptAt, if (samePkg && cache != null) cache.at else 0L)
                if (nowMs - last >= 600) scheduleOcr(jpeg.copyOf(), width, height, pkg)
            }
        }
        return PreparedTable(list, truncated, source, pkg, marked)
    }

    /** Set-of-Marks: draw numbered boxes on the screenshot sent to the model for OCR elements. */
    private fun drawOcrMarks(jpeg: ByteArray, entries: List<ElementEntry>, width: Int, height: Int): ByteArray {
        val src = try { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) } catch (_: Throwable) { null } ?: return jpeg
        val bmp = try { src.copy(Bitmap.Config.ARGB_8888, true) } catch (_: Throwable) { null }
        src.recycle()
        if (bmp == null) return jpeg
        try {
            val canvas = Canvas(bmp)
            val sx = bmp.width.toDouble() / width.coerceAtLeast(1)
            val sy = bmp.height.toDouble() / height.coerceAtLeast(1)
            val textSize = (bmp.width / 38f).coerceAtLeast(14f)
            val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.rgb(255, 64, 64)
                strokeWidth = (bmp.width / 360f).coerceAtLeast(2f)
            }
            val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.argb(215, 235, 40, 40)
            }
            val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                this.textSize = textSize
                typeface = Typeface.DEFAULT_BOLD
            }
            for (e in entries) {
                val l = e.x * sx.toFloat()
                val t = e.y * sy.toFloat()
                val r = (e.x + e.w) * sx.toFloat()
                val b = (e.y + e.h) * sy.toFloat()
                canvas.drawRect(l, t, r, b, box)
                val label = e.n.toString()
                val tw = tagText.measureText(label)
                val th = textSize
                val ty = (t - 2f).coerceAtLeast(th)
                canvas.drawRect(l, ty - th, l + tw + 4f, ty + 3f, tagBg)
                canvas.drawText(label, l + 2f, ty, tagText)
            }
            val out = ByteArrayOutputStream()
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 70, out)) return jpeg
            return out.toByteArray()
        } catch (_: Throwable) {
            return jpeg
        } finally {
            runCatching { bmp.recycle() }
        }
    }

    private fun sendPreparedElements(c: BrainClient, seq: Int, width: Int, height: Int, prep: PreparedTable) {
        val list = prep.list
        val pkg = prep.pkg
        val truncated = prep.truncated
        val source = prep.source
        val sig = buildString {
            append(pkg).append('|').append(width).append('x').append(height).append('|')
            for (e in list) {
                append(e.n).append(',').append(e.role).append(',').append(e.title ?: "").append(',')
                append(e.label ?: "").append(',').append(e.placeholder ?: "").append(',').append(e.id ?: "").append(',')
                append(e.value ?: "").append(',').append(e.enabled).append(',')
                append(e.x).append(',').append(e.y).append(',').append(e.w).append(',').append(e.h).append(';')
            }
            if (truncated) append('T')
        }
        val unchanged = sig == lastElementSig && lastElementTableId != null &&
            lastElementFrameW == width && lastElementFrameH == height
        val tableId: String
        if (unchanged) {
            tableId = lastElementTableId!!
        } else {
            elementSerial += 1
            tableId = "t$elementSerial"
            val map = LinkedHashMap<Int, ElementEntry>()
            for (e in list) map[e.n] = e
            elementTables.put(ElementTable(tableId, seq, width, height, pkg, map, truncated))
            lastElementSig = sig
            lastElementTableId = tableId
            lastElementFrameW = width
            lastElementFrameH = height
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastElementLogAt > 1500) {
                lastElementLogAt = nowMs
                val sample = list.take(6).joinToString("、") { e ->
                    "#${e.n} ${e.role} ${(e.title ?: e.label ?: "").take(14)}".trim()
                }
                AgentBus.log(
                    "元素表 $tableId（$source，${pkg ?: "?"}，${list.size} 项${if (truncated) "+" else ""}）：$sample",
                )
            }
        }
        c.sendElements(tableId, seq, width, height, list, truncated, unchanged)
    }

    override fun onCaptureStopped(reason: String) {
        if (!running || shuttingDown) return
        main.post { failAndStop("录屏已停止：$reason") }
    }

    override fun onCaptureError(message: String) {
        if (shuttingDown) return
        AgentBus.log("录屏错误：$message")
        if (running) main.post { failAndStop("录屏错误：$message") }
    }

    // ------------------------------------------------------------ notification

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            val ch = NotificationChannel(CHANNEL, "Freehand 代理", NotificationManager.IMPORTANCE_LOW)
            ch.description = "屏幕/语音代理运行状态"
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CHANNEL_RESULT) == null) {
            val ch = NotificationChannel(CHANNEL_RESULT, "Freehand 结果通知", NotificationManager.IMPORTANCE_DEFAULT)
            ch.description = "后台任务完成/停止时的结果提示"
            ch.setSound(null, null)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun notifyTaskFinished(state: String, text: String) {
        val ok = state == "done"
        if (!MainActivity.foreground) {
            runCatching {
                val nm = getSystemService(NotificationManager::class.java)
                val pi = PendingIntent.getActivity(
                    this, 3, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val n = Notification.Builder(this, CHANNEL_RESULT)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(if (ok) "Freehand · 已完成" else "Freehand · 已停止")
                    .setContentText(text.take(160))
                    .setStyle(Notification.BigTextStyle().bigText(text.take(600)))
                    .setAutoCancel(true)
                    .setTimeoutAfter(60_000L)
                    .setContentIntent(pi)
                    .build()
                nm.notify(RESULT_NOTIF_ID, n)
            }
        }
        if (!speakReplies || !ttsReady) playTone(ok)
    }

    private fun playTone(ok: Boolean) {
        runCatching {
            val gen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55)
            gen.startTone(if (ok) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK, 160)
            main.postDelayed({ runCatching { gen.release() } }, 400)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        fun servicePi(code: Int, action: String): PendingIntent = PendingIntent.getService(
            this,
            code,
            Intent(this, FreefallService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stat)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Freehand")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (paused) {
            builder.addAction(Notification.Action.Builder(icon, "继续", servicePi(2, ACTION_RESUME)).build())
        } else {
            builder.addAction(Notification.Action.Builder(icon, "暂停", servicePi(1, ACTION_PAUSE)).build())
        }
        builder.addAction(Notification.Action.Builder(icon, "停止", servicePi(3, ACTION_STOP)).build())
        return builder.build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }
}
