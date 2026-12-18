package run.freefall.android

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import rikka.shizuku.Shizuku
import run.freefall.android.core.Mode

/**
 * Freehand (the Android port of Freefall): the app is split into four tabs — Run (status,
 * start/stop, push-to-talk and typed input), Settings (brain, models, keys),
 * Safety (mode, consent, permissions) and Log. The agent itself runs in
 * [FreefallService] as a foreground service.
 */
class MainActivity : Activity(), AgentBus.Listener {
    companion object {
        @Volatile var foreground = false
            private set
        private const val REQ_CAPTURE = 1001
        private const val REQ_MIC = 1002
        private const val REQ_NOTIF = 1003
        private const val REQ_SMS = 1004
        private const val REQ_EXPORT_LOG = 1005
        private const val REQ_SHIZUKU = 3001

        private val BG = Color.parseColor("#0B0D12")
        private val CARD = Color.parseColor("#151924")
        private val CARD_STROKE = Color.parseColor("#232A3A")
        private val FIELD = Color.parseColor("#0F121B")
        private val BORDER = Color.parseColor("#2A3245")
        private val TEXT = Color.parseColor("#EDEFF5")
        private val MUTED = Color.parseColor("#9AA3B2")
        private val ACCENT = Color.parseColor("#5B8CFF")
        private val ACCENT_SOFT = Color.parseColor("#1C2A4D")
        private val OK_GREEN = Color.parseColor("#30D158")
        private val WARN = Color.parseColor("#FF9F0A")

        private val TAB_TITLES = listOf("运行", "设置", "权限", "日志")
        private val TAB_SUBS = listOf(
            "运行 · 语音与实时操作",
            "设置 · Brain、模型与 Key",
            "权限 · 安全模式与系统授权",
            "日志 · 实时输出",
        )
    }

    private lateinit var prefs: Prefs
    private lateinit var urlInput: EditText
    private lateinit var modeGroup: RadioGroup
    private lateinit var modeDesc: TextView
    private lateinit var consentCheck: CheckBox
    private lateinit var speakCheck: CheckBox
    private lateinit var statusText: TextView
    private lateinit var infoText: TextView
    private lateinit var logText: TextView
    private lateinit var startBtn: TextView
    private lateinit var stopBtn: TextView
    private lateinit var setupHint: TextView
    private lateinit var pttBtn: TextView
    private lateinit var continuousBtn: TextView
    private lateinit var wakeBtn: TextView
    private lateinit var input: EditText
    private lateinit var sendBtn: TextView
    private lateinit var embeddedCheck: CheckBox
    private lateinit var providerInput: EditText
    private lateinit var deciderInput: EditText
    private lateinit var sttInput: EditText
    private lateinit var openrouterInput: EditText
    private lateinit var openaiInput: EditText
    private lateinit var deepseekInput: EditText
    private lateinit var mimoInput: EditText
    private lateinit var extraEnvInput: EditText
    private lateinit var maxTurnsInput: EditText
    private lateinit var confirmCheck: CheckBox
    private lateinit var headerSub: TextView
    private lateinit var headerStatus: TextView
    private lateinit var screens: List<View>
    private lateinit var navItems: List<TextView>
    private var selectedTab = 0
    private val permStatus = HashMap<String, TextView>()
    private val logBuffer = StringBuilder()
    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQ_SHIZUKU) {
            val ok = grantResult == PackageManager.PERMISSION_GRANTED
            AgentBus.log(if (ok) "Shizuku 已授权" else "Shizuku 授权被拒绝")
            if (ok) PrivilegedShell.init(applicationContext)
            runOnUiThread { updatePerms() }
        }
    }

    private val dp get() = resources.displayMetrics.density

    private fun d(v: Int): Int = (v * dp).toInt()

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * dp
            if (strokeColor != null) setStroke((strokeDp * dp).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun textView(text: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun action(text: String, bg: Int, fg: Int, stroke: Int? = null): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(fg)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = rounded(bg, 12f, stroke)
            setPadding(d(14), d(10), d(14), d(10))
            isClickable = true
            isFocusable = true
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        AgentBus.init(this)
        PrivilegedShell.init(applicationContext)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        setContentView(buildUi())
        showTab(savedInstanceState?.getInt("tab", 0) ?: 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", selectedTab)
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        AgentBus.addListener(this)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuListener) }
        updatePerms()
    }

    override fun onPause() {
        foreground = false
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuListener) }
        AgentBus.removeListener(this)
        prefs.brainUrl = urlInput.text.toString()
        saveBrainSettings()
        super.onPause()
    }

    private fun saveBrainSettings() {
        prefs.embeddedBrain = embeddedCheck.isChecked
        prefs.provider = providerInput.text.toString()
        prefs.decider = deciderInput.text.toString()
        prefs.stt = sttInput.text.toString()
        prefs.openrouterKey = openrouterInput.text.toString()
        prefs.openaiKey = openaiInput.text.toString()
        prefs.deepseekKey = deepseekInput.text.toString()
        prefs.mimoKey = mimoInput.text.toString()
        prefs.extraEnv = extraEnvInput.text.toString()
        prefs.maxTurns = (maxTurnsInput.text.toString().trim().toIntOrNull() ?: 0).coerceIn(0, 9999)
        prefs.confirmations = confirmCheck.isChecked
    }

    // ------------------------------------------------------------ UI shell

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }

        // Header with a live status pill visible on every tab.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(18), d(16), d(18), d(12))
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(textView("Freehand", 24f, TEXT, bold = true))
        headerSub = textView(TAB_SUBS[0], 12f, MUTED)
        titles.addView(headerSub)
        header.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        headerStatus = textView("未运行", 12f, MUTED, bold = true).apply {
            background = rounded(Color.parseColor("#171C29"), 20f, BORDER)
            setPadding(d(12), d(6), d(12), d(6))
        }
        header.addView(headerStatus)
        root.addView(header)

        val content = FrameLayout(this)
        screens = listOf(screenRun(), screenSettings(), screenSafety(), screenLog())
        for (s in screens) {
            content.addView(
                s,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
        }
        root.addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(
            View(this).apply { setBackgroundColor(CARD_STROKE) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(1)),
        )
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0E1119"))
            setPadding(d(8), d(8), d(8), d(8))
        }
        navItems = TAB_TITLES.mapIndexed { i, title ->
            val item = textView(title, 13f, MUTED, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, d(10), 0, d(10))
                isClickable = true
                setOnClickListener { showTab(i) }
            }
            nav.addView(
                item,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = d(4)
                    marginEnd = d(4)
                },
            )
            item
        }
        root.addView(nav)
        return root
    }

    private fun showTab(index: Int) {
        val i = index.coerceIn(0, screens.size - 1)
        selectedTab = i
        screens.forEachIndexed { n, v -> v.visibility = if (n == i) View.VISIBLE else View.GONE }
        navItems.forEachIndexed { n, item ->
            val selected = n == i
            item.setTextColor(if (selected) TEXT else MUTED)
            item.background = if (selected) rounded(ACCENT_SOFT, 12f) else null
        }
        headerSub.text = TAB_SUBS[i]
    }

    private fun screen(build: LinearLayout.() -> Unit): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), d(10), d(16), d(28))
            build()
        }
        scroll.addView(
            column,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT),
        )
        return scroll
    }

    // ------------------------------------------------------------ Run tab

    private fun screenRun(): View = screen {
        addView(card {
            setupHint = textView("检查权限…", 12f, MUTED).apply { setLineSpacing(0f, 1.2f) }
            addView(setupHint)
            val permsBtn = action("打开权限页", ACCENT_SOFT, Color.WHITE, ACCENT).apply {
                setOnClickListener { showTab(2) }
            }
            addView(permsBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(8) })
        })

        addView(card {
            addView(textView("状态", 12f, MUTED, bold = true))
            statusText = textView("未运行", 20f, MUTED, bold = true).apply { setPadding(0, d(4), 0, d(2)) }
            addView(statusText)
            infoText = textView("服务未启动", 12f, MUTED).apply { setLineSpacing(0f, 1.15f) }
            addView(infoText)
        })

        addView(linearRow {
            startBtn = action("开始", ACCENT, Color.WHITE).apply {
                setOnClickListener {
                    val st = AgentBus.state
                    val svc = FreefallService.instance
                    when {
                        !st.running -> startFlow()
                        st.paused -> svc?.resumeAgent()
                        else -> svc?.pauseAgent()
                    }
                }
            }
            stopBtn = action("停止服务", Color.parseColor("#222838"), TEXT, BORDER).apply {
                setOnClickListener {
                    if (AgentBus.state.running) {
                        startService(Intent(this@MainActivity, FreefallService::class.java).setAction(FreefallService.ACTION_STOP))
                        AgentBus.log("正在停止…")
                    } else {
                        stopService(Intent(this@MainActivity, FreefallService::class.java))
                    }
                }
            }
            addView(startBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(stopBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = d(10)
            })
        })

        addView(card {
            setPadding(d(14), d(12), d(14), d(14))
            addView(textView("按住说话（松开后发送给 brain 转写）", 12f, MUTED, bold = true))
            pttBtn = action("按住说话", ACCENT_SOFT, Color.WHITE, ACCENT).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(d(14), d(18), d(14), d(18))
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.alpha = 0.7f
                            val svc = FreefallService.instance
                            if (svc != null && AgentBus.state.running) svc.startTalk() else AgentBus.log("请先启动代理")
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            v.alpha = 1f
                            v.performClick()
                            FreefallService.instance?.takeIf { AgentBus.state.running }?.stopTalk()
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            v.alpha = 1f
                            FreefallService.instance?.takeIf { AgentBus.state.running }?.stopTalk()
                            true
                        }
                        else -> false
                    }
                }
                setOnClickListener {}
            }
            addView(pttBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = d(8)
            })
            continuousBtn = action("连续对话：关", Color.parseColor("#1B2436"), TEXT, BORDER).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setOnClickListener {
                    val svc = FreefallService.instance
                    if (svc == null || !AgentBus.state.running) {
                        AgentBus.log("请先启动代理")
                        return@setOnClickListener
                    }
                    if (AgentBus.state.continuous) svc.stopContinuous() else svc.startContinuous()
                }
            }
            addView(continuousBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = d(8)
            })
            addView(textView("连续对话开启后不用按住：检测到你说话就开始听，停顿后自动发给 brain，回复完自动继续听；再点一次关闭。", 11f, MUTED).apply {
                setPadding(d(2), d(6), d(2), 0)
                setLineSpacing(0f, 1.25f)
            })
            wakeBtn = action("语音唤醒：关（说「小爱同学」唤醒）", Color.parseColor("#1B2436"), TEXT, BORDER).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setOnClickListener {
                    val svc = FreefallService.instance
                    if (svc == null || !AgentBus.state.running) {
                        AgentBus.log("请先启动代理")
                        return@setOnClickListener
                    }
                    if (AgentBus.state.wake) svc.stopWakeWord() else svc.startWakeWord()
                }
            }
            addView(wakeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = d(8)
            })
            addView(textView("语音唤醒离线运行：首次开启会下载约 42 MB 中文模型（Vosk），之后说「小爱同学」即可唤醒并进入一次连续对话；需要保持代理服务运行。", 11f, MUTED).apply {
                setPadding(d(2), d(6), d(2), 0)
                setLineSpacing(0f, 1.25f)
            })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                input = EditText(this@MainActivity).apply {
                    setHint("或输入请求，例如：明天八点半叫我起床")
                    setHintTextColor(MUTED)
                    setTextColor(TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    background = rounded(FIELD, 10f, BORDER)
                    setPadding(d(12), d(10), d(12), d(10))
                    maxLines = 4
                }
                sendBtn = action("发送", ACCENT, Color.WHITE).apply {
                    setOnClickListener { sendTyped() }
                }
                addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(sendBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = d(8)
                })
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = d(10)
            })
        })

        addView(card {
            addView(textView("快速上手", 12f, MUTED, bold = true))
            addView(textView(
                "1. 在「设置」配置 Brain 与模型 Key；\n" +
                    "2. 在「权限」选择安全模式，授权麦克风、悬浮窗、无障碍，以及短信/修改系统设置（按需）；\n" +
                    "3. 回到这里点「开始（授权录屏）」，然后按住说话、开启连续对话，或输入请求。\n" +
                    "支持的原生命令：闹钟、计时器、短信、拨号、网址、导航、分享、音量、亮度、手电筒。",
                12f, MUTED,
            ).apply {
                setPadding(0, d(6), 0, 0)
                setLineSpacing(0f, 1.3f)
            })
        })
    }

    // ------------------------------------------------------------ Settings tab

    private fun screenSettings(): View = screen {
        addView(card {
            addView(textView("Brain 地址", 12f, MUTED, bold = true))
            addView(textView("内置 brain 运行时保持默认 ws://127.0.0.1:8765/v1/session；关闭内置 brain 后可填电脑地址 ws://电脑IP:8765/v1/session，或用 adb reverse tcp:8765 tcp:8765", 11f, MUTED).apply {
                setPadding(0, d(2), 0, d(8))
            })
            urlInput = EditText(this@MainActivity).apply {
                setText(prefs.brainUrl)
                setTextColor(TEXT)
                setHintTextColor(MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                isSingleLine = true
                background = rounded(FIELD, 10f, BORDER)
                setPadding(d(12), d(10), d(12), d(10))
            }
            addView(urlInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(textView("启动后再修改地址或模式，需要停止并重新开始。", 11f, MUTED).apply {
                setPadding(0, d(6), 0, 0)
            })
        })

        addView(card {
            addView(textView("内置 brain（服务器已随 APK 打包）", 12f, MUTED, bold = true))
            addView(textView("在本机运行原版 freefall serve（Python 3.13 + websockets/httpx/Pillow）。需要模型 API Key 和联网；地址须是本机回环。", 11f, MUTED).apply {
                setPadding(0, d(2), 0, d(6))
            })
            embeddedCheck = CheckBox(this@MainActivity).apply {
                text = "在手机内运行 brain（无需电脑）"
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = prefs.embeddedBrain
                buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            }
            addView(embeddedCheck)
            addView(fieldLabel("Planner（provider）"))
            providerInput = field(prefs.provider, "openrouter:anthropic/claude-haiku-5.5")
            addView(providerInput)
            addView(fieldLabel("安全判定（decider）"))
            deciderInput = field(prefs.decider, "openai:gpt-6-luna")
            addView(deciderInput)
            addView(fieldLabel("语音转写（stt）"))
            sttInput = field(prefs.stt, "openai:gpt-4o-mini-transcribe（填 off 关闭语音）")
            addView(sttInput)
            addView(fieldLabel("OPENROUTER_API_KEY"))
            openrouterInput = field(prefs.openrouterKey, "sk-or-…", secret = true)
            addView(openrouterInput)
            addView(fieldLabel("OPENAI_API_KEY"))
            openaiInput = field(prefs.openaiKey, "sk-…", secret = true)
            addView(openaiInput)
            addView(fieldLabel("DEEPSEEK_API_KEY"))
            deepseekInput = field(prefs.deepseekKey, "sk-…（配 DeepSeek：provider 填 deepseek:deepseek-flash）", secret = true)
            addView(deepseekInput)
            addView(fieldLabel("MIMO_API_KEY"))
            mimoInput = field(prefs.mimoKey, "sk-…（配 MiMo：provider 填 mimo:mimo-v2.6-flash）", secret = true)
            addView(mimoInput)
            addView(textView("示例：MiMo 用 provider=mimo:mimo-v2.6-flash（全模态、支持看图；也可填 mimo:mimo-v2.6-pro），默认地址 https://api.xiaomimimo.com/v1。DeepSeek 用 provider=deepseek:deepseek-flash，decider=local（或 structured:deepseek:deepseek-flash），stt=deepseek:asr。", 11f, MUTED).apply {
                setPadding(0, d(6), 0, 0)
            })
            addView(fieldLabel("其他环境变量（每行 KEY=VALUE，可选）"))
            addView(textView("如 ANTHROPIC_API_KEY=…、GEMINI_API_KEY=…、DEEPSEEK_API_KEY=…、AI_GATEWAY_API_KEY=…；也可覆盖 FREEFALL_* 配置。", 11f, MUTED))
            extraEnvInput = field(prefs.extraEnv, "ANTHROPIC_API_KEY=…", secret = false, multiLine = true)
            addView(extraEnvInput)
            addView(fieldLabel("单任务最大轮数（0 = 上游默认：Drive 10 轮 / 其他 6 轮）"))
            maxTurnsInput = field(prefs.maxTurns.toString(), "0", secret = false).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                isSingleLine = true
            }
            addView(maxTurnsInput)
            addView(textView("Key 使用 Android Keystore AES-GCM 加密保存（旧的明文 Key 会自动迁移）。轮数修改需重新开始服务生效。关闭内置 brain 时以上配置不生效。", 11f, MUTED).apply {
                setPadding(0, d(6), 0, 0)
            })
        })
    }

    // ------------------------------------------------------------ Safety tab

    private fun screenSafety(): View = screen {
        addView(card {
            addView(textView("安全模式", 12f, MUTED, bold = true))
            modeGroup = RadioGroup(this@MainActivity).apply { orientation = RadioGroup.VERTICAL }
            val items = listOf(
                Mode.DRY_RUN to "仅预览（dry-run）— 只规划，不操作",
                Mode.BACKGROUND to "后台辅助（background）— 纯无障碍操作",
                Mode.DRIVE to "驾驶（drive）— 允许直接点击和滑动",
                Mode.GUIDE to "指导（guide）— 只解释和标注，绝不操作",
            )
            for ((mode, label) in items) {
                val rb = RadioButton(this@MainActivity).apply {
                    id = View.generateViewId()
                    text = label
                    tag = mode
                    setTextColor(TEXT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                }
                modeGroup.addView(rb)
                if (mode == prefs.mode) modeGroup.check(rb.id)
            }
            addView(modeGroup)
            modeDesc = textView("", 12f, MUTED).apply { setPadding(d(4), d(4), 0, 0) }
            addView(modeDesc)
            modeGroup.setOnCheckedChangeListener { group, checkedId ->
                val mode = group.findViewById<RadioButton>(checkedId)?.tag as? Mode ?: return@setOnCheckedChangeListener
                prefs.mode = mode
                renderModeDesc(mode)
            }
            renderModeDesc(prefs.mode)

            consentCheck = CheckBox(this@MainActivity).apply {
                text = "我同意 Drive 模式下由代理直接操作屏幕（可随时取消勾选）"
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = prefs.driveConsent
                buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                setPadding(0, d(8), 0, 0)
                setOnCheckedChangeListener { _, checked ->
                    prefs.driveConsent = checked
                    FreefallService.instance?.updateDriveConsent(checked)
                }
            }
            addView(consentCheck)

            confirmCheck = CheckBox(this@MainActivity).apply {
                text = "执行前需要我确认（关闭后高风险操作自动执行；退出/关闭快捷键仍确认，需重新开始生效）"
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = prefs.confirmations
                buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                setOnCheckedChangeListener { _, checked -> prefs.confirmations = checked }
            }
            addView(confirmCheck)

            speakCheck = CheckBox(this@MainActivity).apply {
                text = "语音播报（小爱同学式对话）：用系统 TTS 朗读回复、操作结果和错误"
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = prefs.speakReplies
                buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                setOnCheckedChangeListener { _, checked ->
                    prefs.speakReplies = checked
                    FreefallService.instance?.updateSpeakReplies(checked)
                }
            }
            addView(speakCheck)

            val chipCheck = CheckBox(this@MainActivity).apply {
                text = "显示桌面悬浮胶囊（状态/按住说/停止按钮；默认关闭，不用它也能语音唤醒和音量下键×2急停）"
                setTextColor(TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isChecked = prefs.showOverlayChip
                buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                setOnCheckedChangeListener { _, checked ->
                    prefs.showOverlayChip = checked
                    FreefallService.instance?.updateOverlayChip(checked)
                }
            }
            addView(chipCheck)
        })

        addView(card {
            addView(textView("权限清单（对应 macOS 版的辅助功能 / 录屏 / 麦克风授权）", 12f, MUTED, bold = true).apply {
                setPadding(0, 0, 0, d(6))
            })
            addView(permRow("mic", "麦克风", "按住说话（24 kHz PCM16）必选", "授权") {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            })
            addView(permRow("overlay", "悬浮窗", "说话气泡 / 确认条 / 绘图（悬浮胶囊可选）", "授权") {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            })
            addView(permRow("a11y", "无障碍服务", "读取界面、截图(Android 11+)、点击输入、音量下键×2暂停；Android 13+ 侧载需先在应用信息 ⋮ 允许受限设置", "去开启") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
            addView(permRow("sms", "短信", "sms 原生命令：发送短信", "授权") {
                requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SMS)
            })
            addView(permRow("writesettings", "修改系统设置", "brightness 原生命令：调节屏幕亮度", "授权") {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")),
                )
            })
            addView(permRow("notif", "通知", "前台服务通知（Android 13+ 可选）", "授权") {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                } else {
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                }
            })
            addView(permRow(
                "battery",
                "后台保活（忽略电池优化）",
                "允许应用后台持续运行；荣耀/华为还需在「应用启动管理」中设为手动管理并允许自启动、关联启动、后台活动",
                "去设置",
            ) {
                val pm = getSystemService(PowerManager::class.java)
                if (pm?.isIgnoringBatteryOptimizations(packageName) == true) {
                    toast("已忽略电池优化")
                    AgentBus.log("后台保活：已忽略电池优化")
                    updatePerms()
                } else {
                    val direct = Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    )
                    try {
                        startActivity(direct)
                    } catch (_: Throwable) {
                        runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }
                }
            })
            addView(permRow(
                "autostart",
                "自启动 / 后台活动",
                "打开系统应用启动管理（或应用信息），允许 Freehand 自启动、关联启动和后台活动",
                "去设置",
            ) { openStartupSettings() })
            addView(permRow(
                "tile",
                "快捷设置磁贴",
                "在通知栏快捷开关里一键 暂停/继续 语音唤醒或连续对话，无需打开应用",
                "添加",
            ) {
                if (Build.VERSION.SDK_INT >= 33) {
                    val sbm = getSystemService(android.app.StatusBarManager::class.java)
                    val ok = runCatching {
                        sbm?.requestAddTileService(
                            ComponentName(this@MainActivity, FreehandTileService::class.java),
                            "Freehand 语音",
                            android.graphics.drawable.Icon.createWithResource(this@MainActivity, R.drawable.ic_stat),
                            mainExecutor,
                        ) {}
                        true
                    }.getOrDefault(false)
                    if (!ok) runCatching { startActivity(Intent("android.settings.QUICK_SETTINGS_TILES")) }
                    toast("请在快捷设置中确认添加「Freehand 语音」")
                } else {
                    runCatching { startActivity(Intent("android.settings.QUICK_SETTINGS_TILES")) }
                    toast("请手动添加「Freehand 语音」磁贴")
                }
            })
            addView(permRow(
                "blocked",
                "敏感应用黑名单",
                "选中的应用禁止读屏/截图和操作：前台命中时暂停发送屏幕并拒绝命令（银行、密码类 App 建议加入）",
                "设置",
            ) { showBlockedAppsDialog() })
            addView(permRow(
                "priv",
                "Root / Shizuku（可选）",
                "有 Root 或运行 Shizuku 并授权时，用 shell 的 uiautomator / input 作为输入与手势兜底",
                "检测/授权",
            ) {
                Thread {
                    val mode = PrivilegedShell.mode(true)
                    val alive = mode == PrivilegedShell.Mode.NONE && PrivilegedShell.shizukuAlive()
                    val st = PrivilegedShell.statusText(this@MainActivity)
                    runOnUiThread {
                        when {
                            mode != PrivilegedShell.Mode.NONE -> {
                                if (mode == PrivilegedShell.Mode.SHIZUKU) {
                                    PrivilegedShell.init(applicationContext)
                                    val ok = PrivilegedShell.waitForShizukuService(2500)
                                    AgentBus.log("高级输入：Shizuku · UserService=${if (ok) "已连接" else "未连接"}")
                                } else {
                                    val idOut = PrivilegedShell.exec("id")?.trim()?.take(120)
                                    AgentBus.log("高级输入：Root · exec(id)=${idOut ?: "失败"}")
                                }
                                toast(st)
                            }
                            alive -> {
                                toast("请在 Shizuku 弹窗中允许 Freehand")
                                runCatching { Shizuku.requestPermission(REQ_SHIZUKU) }
                            }
                            else -> {
                                toast("未检测到 Root 或 Shizuku 服务")
                                AgentBus.log("高级输入：未检测到 Root 或 Shizuku")
                            }
                        }
                        updatePerms()
                    }
                }.apply { isDaemon = true; start() }
            })
            addView(textView("闹钟、计时器、拨号、网址、导航、分享、音量、手电筒不需要额外权限。", 11f, MUTED).apply {
                setPadding(0, d(8), 0, 0)
            })
        })
    }

    // ------------------------------------------------------------ Log tab

    private fun screenLog(): View = screen {
        addView(card {
            addView(textView("日志", 12f, MUTED, bold = true).apply { setPadding(0, 0, 0, d(6)) })
            val exportBtn = action("导出日志", ACCENT_SOFT, Color.WHITE, ACCENT).apply {
                setOnClickListener {
                    val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TITLE, "freehand-log-${System.currentTimeMillis()}.txt")
                    runCatching { startActivityForResult(i, REQ_EXPORT_LOG) }
                }
            }
            addView(exportBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(8) })
            logText = textView("", 11f, Color.parseColor("#A9B4C6")).apply {
                typeface = Typeface.MONOSPACE
                setLineSpacing(0f, 1.15f)
                setTextIsSelectable(true)
            }
            addView(logText)
        })
        if (logBuffer.isEmpty()) logBuffer.append("就绪。授权后点击「开始」，brain 运行在电脑上。\n")
        logText.text = logBuffer
    }

    // ------------------------------------------------------------ helpers

    private fun card(build: LinearLayout.() -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 16f, CARD_STROKE)
            setPadding(d(14), d(12), d(14), d(12))
            build()
        }.also { c ->
            c.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(12) }
        }

    private fun linearRow(build: LinearLayout.() -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            build()
        }.also { c ->
            c.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(12) }
        }

    private fun fieldLabel(text: String): TextView =
        textView(text, 11f, MUTED).apply { setPadding(0, d(8), 0, d(4)) }

    private fun field(value: String, hint: String, secret: Boolean = false, multiLine: Boolean = false): EditText =
        EditText(this).apply {
            setText(value)
            setHint(hint)
            setHintTextColor(MUTED)
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            inputType = when {
                multiLine -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else -> InputType.TYPE_CLASS_TEXT
            }
            if (multiLine) {
                minLines = 2
                maxLines = 6
            } else {
                isSingleLine = true
                setSelection(text.length)
            }
            background = rounded(FIELD, 10f, BORDER)
            setPadding(d(12), d(9), d(12), d(9))
        }

    private fun renderModeDesc(mode: Mode) {
        modeDesc.text = when (mode) {
            Mode.DRY_RUN -> "dry-run：brain 只把计划发回，本机不执行任何操作，ack 里带上 planned 列表。"
            Mode.BACKGROUND -> "background：只通过无障碍服务操作（按节点点击、插入文字、滚动、打开应用），不注入指针手势。需要开启无障碍服务。"
            Mode.DRIVE -> "drive：允许代理用无障碍手势真实点击、长按、滑动和输入。必须勾选下方同意，且需开启无障碍服务。"
            Mode.GUIDE -> "guide：brain 只解释、说话和标注，任何操作类指令都会在客户端被拒绝。"
        }
    }

    private fun permRow(key: String, title: String, detail: String, btnLabel: String, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, d(6), 0, d(6))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(textView(title, 14f, TEXT, bold = true))
        col.addView(textView(detail, 11f, MUTED))
        val status = textView("…", 12f, MUTED, bold = true)
        permStatus[key] = status
        col.addView(status)
        val btn = action(btnLabel, Color.parseColor("#222838"), TEXT, BORDER).apply {
            setOnClickListener { onClick() }
        }
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = d(8)
        })
        return row
    }

    // ------------------------------------------------------------ permissions

    private fun accessibilityEnabled(): Boolean {
        val setting = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val cn = ComponentName(this, FreefallAccessibilityService::class.java)
        val full = cn.flattenToString()
        val short = cn.flattenToShortString()
        return setting.split(':').any { it.equals(full, true) || it.equals(short, true) }
    }

    private fun setPerm(key: String, ok: Boolean, optionalMissing: Boolean = false) {
        val s = permStatus[key] ?: return
        when {
            ok -> {
                s.text = "✓ 已授权"
                s.setTextColor(OK_GREEN)
            }
            optionalMissing -> {
                s.text = "未开启（可选）"
                s.setTextColor(MUTED)
            }
            else -> {
                s.text = "未授权"
                s.setTextColor(WARN)
            }
        }
    }

    private fun updateSetupCard() {
        if (!::setupHint.isInitialized) return
        val missing = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) missing += "麦克风"
        if (!(FreefallAccessibilityService.isReady() || accessibilityEnabled())) missing += "无障碍"
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) missing += "通知"
        val power = getSystemService(PowerManager::class.java)
        if (power?.isIgnoringBatteryOptimizations(packageName) != true) missing += "忽略电池优化"
        if (PrivilegedShell.mode() == PrivilegedShell.Mode.NONE) missing += "Shizuku/Root（可选）"
        if (missing.isEmpty()) {
            setupHint.text = "✓ 基础权限、无障碍、后台保活与高级输入已就绪"
            setupHint.setTextColor(OK_GREEN)
        } else {
            setupHint.text = "待完成/可选 ${missing.size} 项：${missing.joinToString("、")}"
            setupHint.setTextColor(WARN)
        }
    }

    private fun showBlockedAppsDialog() {
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName) return@mapNotNull null
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                label to pkg
            }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
        if (apps.isEmpty()) {
            toast("没有可选择的已安装应用")
            return
        }
        val labels = apps.map { it.first }.toTypedArray()
        val checked = BooleanArray(apps.size) { apps[it].second in prefs.blockedApps }
        android.app.AlertDialog.Builder(this)
            .setTitle("敏感应用黑名单")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("保存") { _, _ ->
                prefs.blockedApps = apps.mapIndexedNotNull { i, p -> if (checked[i]) p.second else null }.toSet()
                AgentBus.log("隐私黑名单：已选 ${prefs.blockedApps.size} 个应用")
                updatePerms()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openStartupSettings() {
        val pm = packageManager
        val candidates = listOf(
            Intent().setComponent(ComponentName(
                "com.hihonor.systemmanager",
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            )),
            Intent().setComponent(ComponentName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            )),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
        )
        val intent = candidates.firstOrNull { runCatching { it.resolveActivity(pm) != null }.getOrDefault(false) }
            ?: candidates.last()
        runCatching { startActivity(intent) }
        AgentBus.log("后台保活：已打开自启动/应用管理设置")
    }

    private fun updatePerms() {
        setPerm("mic", checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        setPerm("overlay", Settings.canDrawOverlays(this))
        setPerm("a11y", FreefallAccessibilityService.isReady() || accessibilityEnabled())
        setPerm("sms", checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED)
        setPerm("writesettings", Settings.System.canWrite(this))
        val notifOk = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        setPerm("notif", notifOk, optionalMissing = true)
        val power = getSystemService(PowerManager::class.java)
        setPerm("battery", power?.isIgnoringBatteryOptimizations(packageName) == true, optionalMissing = true)
        permStatus["autostart"]?.let { s ->
            s.text = "按系统设置（荣耀/华为建议手动允许）"
            s.setTextColor(MUTED)
        }
        permStatus["blocked"]?.let { s ->
            val n = prefs.blockedApps.size
            s.text = if (n == 0) "未设置" else "已屏蔽 $n 个应用"
            s.setTextColor(if (n == 0) MUTED else OK_GREEN)
        }
        permStatus["tile"]?.let { s ->
            s.text = "可在通知栏快捷开关中添加"
            s.setTextColor(MUTED)
        }
        updateSetupCard()
        Thread {
            val priv = PrivilegedShell.mode()
            val alive = priv == PrivilegedShell.Mode.NONE && PrivilegedShell.shizukuAlive()
            runOnUiThread {
                permStatus["priv"]?.let { s ->
                    when (priv) {
                        PrivilegedShell.Mode.ROOT -> {
                            s.text = "✓ 已启用（Root）"
                            s.setTextColor(OK_GREEN)
                        }
                        PrivilegedShell.Mode.SHIZUKU -> {
                            s.text = "✓ 已启用（Shizuku）"
                            s.setTextColor(OK_GREEN)
                        }
                        PrivilegedShell.Mode.NONE -> {
                            s.text = if (alive) "Shizuku 运行中（未授权）" else "未检测到（可选）"
                            s.setTextColor(MUTED)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updatePerms()
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (requestCode == REQ_MIC) {
            AgentBus.log(if (granted) "已授予麦克风权限" else "麦克风权限未授予：按住说话不可用")
        } else if (requestCode == REQ_SMS) {
            AgentBus.log(if (granted) "已授予短信权限" else "短信权限未授予：sms 命令不可用")
        }
    }

    // ------------------------------------------------------------ actions

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun selectedMode(): Mode {
        val rb = modeGroup.findViewById<RadioButton>(modeGroup.checkedRadioButtonId)
        return rb?.tag as? Mode ?: Mode.DRY_RUN
    }

    private fun startFlow() {
        val url = urlInput.text.toString().trim()
        if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
            toast("Brain 地址需以 ws:// 或 wss:// 开头")
            return
        }
        prefs.brainUrl = url
        val mode = selectedMode()
        prefs.mode = mode
        prefs.driveConsent = consentCheck.isChecked
        prefs.speakReplies = speakCheck.isChecked
        saveBrainSettings()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("请先授予麦克风权限")
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (mode == Mode.DRIVE && !consentCheck.isChecked) {
            toast("Drive 模式需要勾选“我同意…”")
            return
        }
        if ((mode == Mode.BACKGROUND || mode == Mode.DRIVE) && !(FreefallAccessibilityService.isReady() || accessibilityEnabled())) {
            AgentBus.log("提示：无障碍服务未开启，点击/输入/滚动类指令会被拒绝（no_target_app）")
        }
        if (mode == Mode.DRIVE && !Settings.canDrawOverlays(this)) {
            AgentBus.log("提示：悬浮窗未授权，将不发送确认请求（风险操作会按拒绝处理），也不显示绘图")
        }
        val a11yCapture = FreefallAccessibilityService.isReady()
        val shizukuCapture = !a11yCapture && PrivilegedShell.mode() == PrivilegedShell.Mode.SHIZUKU &&
            PrivilegedShell.waitForShizukuService(1500)
        if (a11yCapture || shizukuCapture) {
            AgentBus.log(if (a11yCapture) "使用无障碍截图（Android 11+），跳过录屏授权" else "使用 Shizuku UiAutomation 截图，跳过录屏授权")
            val i = Intent(this, FreefallService::class.java)
                .setAction(FreefallService.ACTION_START)
                .putExtra(FreefallService.EXTRA_URL, prefs.brainUrl)
                .putExtra(FreefallService.EXTRA_MODE, prefs.mode.wire)
                .putExtra(FreefallService.EXTRA_CONSENT, prefs.driveConsent)
                .putExtra(FreefallService.EXTRA_SPEAK, prefs.speakReplies)
            startForegroundService(i)
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Deprecated("Activity result API not used to keep the project free of AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_EXPORT_LOG) {
            if (resultCode == RESULT_OK && data?.data != null) {
                Thread {
                    val ok = runCatching {
                        val text = File(filesDir, "freefall.log").takeIf { it.isFile }?.readText()
                            ?: logBuffer.toString()
                        contentResolver.openOutputStream(data.data!!)?.use { it.write(text.toByteArray()) }
                            ?: error("无法打开输出流")
                    }.isSuccess
                    runOnUiThread {
                        toast(if (ok) "日志已导出" else "日志导出失败")
                        AgentBus.log(if (ok) "日志已导出" else "日志导出失败")
                    }
                }.apply { isDaemon = true; start() }
            }
            return
        }
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            AgentBus.log("已取消录屏授权")
            return
        }
        val i = Intent(this, FreefallService::class.java)
            .setAction(FreefallService.ACTION_START)
            .putExtra(FreefallService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(FreefallService.EXTRA_RESULT_DATA, data)
            .putExtra(FreefallService.EXTRA_URL, prefs.brainUrl)
            .putExtra(FreefallService.EXTRA_MODE, prefs.mode.wire)
            .putExtra(FreefallService.EXTRA_CONSENT, prefs.driveConsent)
            .putExtra(FreefallService.EXTRA_SPEAK, prefs.speakReplies)
        startForegroundService(i)
    }

    private fun sendTyped() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        val svc = FreefallService.instance
        if (svc == null || !AgentBus.state.running) {
            toast("请先点击「开始」")
            return
        }
        svc.sendText(t)
        input.setText("")
    }

    // ------------------------------------------------------------ AgentBus

    override fun onState(state: AgentBus.State) {
        headerStatus.text = if (state.running) "运行中" else "未运行"
        headerStatus.setTextColor(
            when {
                !state.running -> MUTED
                state.label == "Paused" || state.label == "Waiting for you" -> WARN
                else -> OK_GREEN
            },
        )
        statusText.text = if (state.running) {
            state.label + (state.detail?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        } else {
            "未运行"
        }
        statusText.setTextColor(
            when {
                !state.running -> MUTED
                state.label == "Paused" || state.label == "Waiting for you" -> WARN
                state.label == "Listening" || state.label == "Working" || state.label == "Thinking" || state.label == "Speaking" -> OK_GREEN
                else -> TEXT
            },
        )
        val info = buildList {
            state.session?.takeIf { it.isNotBlank() }?.let { add("会话 $it") }
            state.info?.takeIf { it.isNotBlank() }?.let { add(it) }
            state.error?.takeIf { it.isNotBlank() }?.let { add("⚠ $it") }
        }.joinToString("\n").ifEmpty { "服务未启动" }
        infoText.text = info
        startBtn.text = when {
            !state.running -> "开始"
            state.paused -> "继续"
            else -> "暂停"
        }
        startBtn.background = rounded(
            if (state.running && !state.paused) Color.parseColor("#2A3245") else ACCENT,
            12f,
            if (state.running && !state.paused) BORDER else null,
        )
        startBtn.alpha = 1f
        stopBtn.alpha = if (state.running) 1f else 0.45f
        stopBtn.isEnabled = state.running
        pttBtn.alpha = if (state.running) 1f else 0.55f
        continuousBtn.alpha = if (state.running) 1f else 0.55f
        continuousBtn.isEnabled = state.running
        continuousBtn.text = if (state.continuous) "连续对话：开（直接说话，点击关闭）" else "连续对话：关（自动检测说话并发送）"
        continuousBtn.setTextColor(if (state.continuous) Color.WHITE else TEXT)
        continuousBtn.background = rounded(if (state.continuous) ACCENT_SOFT else Color.parseColor("#1B2436"), 12f, if (state.continuous) ACCENT else BORDER)
        wakeBtn.alpha = if (state.running) 1f else 0.55f
        wakeBtn.isEnabled = state.running
        wakeBtn.text = if (state.wake) "语音唤醒：开（说「小爱同学」）" else "语音唤醒：关（说「小爱同学」唤醒）"
        wakeBtn.setTextColor(if (state.wake) Color.WHITE else TEXT)
        wakeBtn.background = rounded(if (state.wake) ACCENT_SOFT else Color.parseColor("#1B2436"), 12f, if (state.wake) ACCENT else BORDER)
        input.isEnabled = state.running
        sendBtn.alpha = if (state.running) 1f else 0.45f
    }

    override fun onLog(line: String) {
        logBuffer.append(line).append('\n')
        if (logBuffer.length > 9000) logBuffer.delete(0, logBuffer.length - 6500)
        logText.text = logBuffer
    }
}
