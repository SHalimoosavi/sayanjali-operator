package run.freefall.android

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.SmsManager
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import run.freefall.android.core.AxElementInfo
import run.freefall.android.core.KillSwitch
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android's counterpart to the macOS Accessibility permission: reads the
 * foreground app's accessibility tree (never password fields or what is under
 * them), acts through node actions and accessibility gestures, and turns a
 * double press of Volume Down into Freefall's "Esc twice" stop-everything.
 */
class FreefallAccessibilityService : AccessibilityService() {

    interface Listener {
        fun onForegroundChanged(app: String, pkg: String, focusRole: String?, focusTitle: String?)
        fun onStopGesture()
        fun onAccessibilityReadyChanged(ready: Boolean)
        fun onGestureState(active: Boolean) {}
    }

    companion object {
        @Volatile var instance: FreefallAccessibilityService? = null
            private set
        @Volatile var listener: Listener? = null

        fun isReady(): Boolean = instance != null
    }

    private val main = Handler(Looper.getMainLooper())
    private val shotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freehand-a11y-shot").apply { isDaemon = true }
    }
    private val stopSwitch = KillSwitch()
    @Volatile var lastShotError: String? = null
        private set
    @Volatile var lastElementPackage: String? = null
        private set
    private var lastPkg: String? = null
    private var lastLabel: String? = null
    private var lastPublishAt = 0L
    private var lastFocusKey: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastPkg = null
        // Some apps mark result text as not important for accessibility; keep it
        // visible and re-apply at runtime in case the service config was stale.
        serviceInfo?.let { info ->
            val want = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            if (info.flags and want == 0) {
                info.flags = info.flags or want
                serviceInfo = info
            }
        }
        PrivilegedShell.init(applicationContext)
        listener?.onAccessibilityReadyChanged(true)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        listener?.onAccessibilityReadyChanged(false)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        runCatching { shotExecutor.shutdownNow() }
        listener?.onAccessibilityReadyChanged(false)
        super.onDestroy()
    }

    /** Android 11+ accessibility screenshot (no MediaProjection permission dialog needed). */
    @android.annotation.TargetApi(Build.VERSION_CODES.R)
    fun captureScreenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            lastShotError = "api_level"
            return null
        }
        val latch = CountDownLatch(1)
        var out: Bitmap? = null
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        if (hw != null) {
                            out = runCatching { hw.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                            hw.recycle()
                        }
                    } catch (_: Throwable) {
                    } finally {
                        runCatching { buffer.close() }
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    lastShotError = when (errorCode) {
                        6 -> "secure_window"
                        3 -> "rate_limited"
                        else -> "error_$errorCode"
                    }
                    latch.countDown()
                }
            })
        } catch (t: Throwable) {
            lastShotError = t.message ?: t.javaClass.simpleName
            return null
        }
        if (!latch.await(2000, TimeUnit.MILLISECONDS)) {
            lastShotError = "timeout"
            return null
        }
        return out
    }

    /** Android 13+ IME input connection: commit Unicode text even when no editable AX node is exposed. */
    private fun commitViaInputConnection(text: String): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val conn = try { inputMethod?.currentInputConnection } catch (_: Throwable) { null } ?: return false
        return try {
            conn.commitText(text, 1, null)
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN) {
            val l = listener
            if (l != null && stopSwitch.onEscape(SystemClock.uptimeMillis() / 1000.0)) {
                l.onStopGesture()
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            -> publishForeground(e.packageName?.toString())
        }
    }

    private fun publishForeground(eventPkg: String? = null) {
        val pkg = (eventPkg ?: lastPkg)?.takeIf { it != packageName && it != "com.android.systemui" } ?: return
        val label = labelForPackage(pkg) ?: lastLabel ?: return
        val changedPkg = pkg != lastPkg || label != lastLabel
        if (changedPkg) {
            lastPkg = pkg
            lastLabel = label
        }
        val focus = focusedSummary()
        val key = "$pkg|${focus?.first}|${focus?.second}"
        val now = SystemClock.uptimeMillis()
        if (!changedPkg && key == lastFocusKey && now - lastPublishAt < 400) return
        lastFocusKey = key
        lastPublishAt = now
        listener?.onForegroundChanged(label, pkg, focus?.first, focus?.second)
    }

    private fun focusedSummary(): Pair<String, String>? {
        val root = try { rootInActiveWindow } catch (_: Throwable) { null } ?: return null
        val f = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Throwable) { null } ?: return null
        if (f.isPassword) return null
        val role = roleOf(f)
        val title = (f.contentDescription ?: f.text)?.toString()?.take(80) ?: ""
        return role to title
    }

    fun currentLabel(): String? = lastLabel
    fun currentPackageName(): String? = lastPkg

    /** Active app package without system UI / our own overlay events. */
    fun foregroundPackage(): String? {
        val p = lastPkg
        if (!p.isNullOrEmpty() && p != packageName && p != "com.android.systemui") return p
        return lastElementPackage?.takeIf { it != packageName && it != "com.android.systemui" }
    }

    fun labelForPackage(pkg: String): String? = try {
        val pm = packageManager
        val ai = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(ai).toString()
    } catch (_: Throwable) {
        pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }

    private fun roleOf(node: AccessibilityNodeInfo): String {
        val cls = node.className?.toString() ?: return "unknown"
        val simple = cls.substringAfterLast('.')
        if (simple.contains("EditText", ignoreCase = true) ||
            simple.contains("AutoComplete", ignoreCase = true) ||
            simple.contains("TextInput", ignoreCase = true)
        ) return "textfield"
        return when (simple) {
            "Button", "MaterialButton", "ImageButton" -> "button"
            "EditText", "TextInputEditText", "AutoCompleteTextView" -> "textfield"
            "TextView", "AppCompatTextView", "MaterialTextView" -> "text"
            "ImageView", "AppCompatImageView" -> "image"
            "CheckBox", "MaterialCheckBox" -> "checkbox"
            "Switch", "SwitchCompat", "MaterialSwitch" -> "switch"
            "RadioButton", "MaterialRadioButton" -> "radio"
            "ListView", "RecyclerView" -> "list"
            "ScrollView", "NestedScrollView" -> "scrollarea"
            "WebView" -> "webarea"
            "SeekBar", "Slider" -> "slider"
            else -> simple.replaceFirstChar { it.lowercase() }
        }
    }

    private fun isEditableNode(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || roleOf(node) == "textfield"

    /** Roots of the active window and every interactive window (IME, popups, dialogs). */
    private fun windowRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try { rootInActiveWindow } catch (_: Throwable) { null }?.let { out.add(it) }
        val wins = try { windows } catch (_: Throwable) { emptyList() }
        for (w in wins) {
            val r = try { w.root } catch (_: Throwable) { null } ?: continue
            if (out.none { it === r || it == r }) out.add(r)
        }
        return out
    }

    private fun describeWindows(): String {
        val wins = try { windows } catch (_: Throwable) { emptyList() }
        return wins.joinToString(" | ") { w ->
            val pkg = try { w.root?.packageName?.toString() } catch (_: Throwable) { null } ?: "?"
            val typ = when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
                AccessibilityWindowInfo.TYPE_APPLICATION -> "APP"
                AccessibilityWindowInfo.TYPE_SYSTEM -> "SYS"
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "OVL"
                else -> w.type.toString()
            }
            "$typ:$pkg"
        }.ifEmpty { "none" }
    }

    private fun findFocusedEditable(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        for (root in roots) {
            val f = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Throwable) { null } ?: continue
            if (isEditableNode(f)) return f
        }
        return null
    }

    private fun findEditableIn(roots: List<AccessibilityNodeInfo>, requireVisible: Boolean): AccessibilityNodeInfo? {
        for (root in roots) {
            val found = findEditable(root, requireVisible)
            if (found != null) return found
        }
        return null
    }

    private fun nodeTexts(node: AccessibilityNodeInfo): List<String> = buildList {
        runCatching { node.hintText?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        runCatching { node.contentDescription?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        runCatching { node.text?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { add(it) }
    }

    private fun inputKeywordScore(node: AccessibilityNodeInfo): Int {
        val id = runCatching { node.viewIdResourceName }.getOrNull().orEmpty().lowercase()
        var score = 0
        if (id.contains("edit") || id.contains("input") || id.contains("chat") || id.contains("footer")) score += 3
        val keywords = listOf("输入", "消息", "发送", "聊天", "搜索", "內容", "内容", "message", "chat", "send", "search", "type", "input")
        val texts = nodeTexts(node)
        for (t in texts) {
            val low = t.lowercase()
            if (keywords.any { low.contains(it) }) score += if (t === texts.firstOrNull() || low.length <= 12) 4 else 2
        }
        return score
    }

    /** Clickable/focusable nodes that look like a text input, found through the
     * accessibility tree (no model-supplied coordinates involved). */
    private fun findInputCandidates(roots: List<AccessibilityNodeInfo>): List<AccessibilityNodeInfo> {
        val scored = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 1500) {
                val node = queue.removeFirst()
                visited++
                if (isEditableNode(node)) {
                    scored.add(100 to node)
                } else {
                    val cls = runCatching { node.className?.toString() }.getOrNull().orEmpty()
                    val simple = cls.substringAfterLast('.')
                    val iconLike = simple.contains("ImageView", true) || simple.contains("Button", true) ||
                        simple.contains("TextView", true)
                    val desc = nodeTexts(node).joinToString(" ")
                    val voiceLike = listOf("语音", "表情", "emoji", "voice", "按住", "键盘", "更多", "加号").any {
                        desc.contains(it, ignoreCase = true)
                    }
                    val clickable = runCatching { node.isClickable || node.isFocusable }.getOrDefault(false)
                    if (!iconLike && !voiceLike && clickable) {
                        val score = inputKeywordScore(node)
                        if (score > 0) scored.add(score to node)
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                    queue.add(child)
                }
            }
        }
        return scored.sortedByDescending { it.first }.map { it.second }.distinctBy { it.hashCode() }
    }

    /**
     * Type text without relying on a coordinate tap: find the focused or any
     * editable field through accessibility (all windows), otherwise locate an
     * input-like node by hint/description and click/focus it via its node
     * action, then write through ACTION_SET_TEXT (with paste and on-screen
     * keyboard fallbacks).
     */
    fun typeText(text: String): Boolean {
        val node = waitForEditable(450)
        if (node != null) {
            if (writeNodeText(node, text, focused = true)) return true
            if (commitViaInputConnection(text)) {
                AgentBus.log("输入：无障碍写入失败，改用无障碍输入法通道(InputConnection)输入")
                return true
            }
            if (PrivilegedShell.inputText(text)) {
                AgentBus.log("输入：无障碍写入失败，改用 ${PrivilegedShell.mode()} 的 input text")
                return true
            }
            if (typeViaImeKeys(text)) return true
            return false
        }
        // No editable node exposed yet: click input candidates through the
        // accessibility tree (e.g. a custom chat footer / WebView input).
        val candidates = findInputCandidates(windowRoots())
        for (cand in candidates.take(4)) {
            val cls = runCatching { cand.className?.toString() }.getOrNull()
            val focusedNow = try {
                cand.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                cand.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Throwable) { false }
            AgentBus.log("输入：尝试聚焦输入候选（${cls ?: "?"}，action=$focusedNow）")
            val ready = waitForEditable(500)
            if (ready != null) {
                if (writeNodeText(ready, text, focused = true)) return true
                break
            }
            // Some apps open a WebView/custom editor that never exposes an
            // editable node: let the now-open keyboard receive key clicks.
            if (typeViaImeKeys(text)) return true
        }
        if (commitViaInputConnection(text)) {
            AgentBus.log("输入：无障碍无节点，已通过无障碍输入法通道(InputConnection)输入")
            return true
        }
        if (typeViaImeKeys(text)) return true
        val priv = PrivilegedShell.mode()
        if (priv == PrivilegedShell.Mode.SHIZUKU) {
            PrivilegedShell.waitForShizukuService(1200)
            if (PrivilegedShell.inputText(text)) {
                AgentBus.log("输入：无障碍无节点，已用 SHIZUKU UserService(UiAutomation) 输入")
                return true
            }
        }
        if (priv != PrivilegedShell.Mode.NONE) {
            // If the IME window is already up, some field has input focus even
            // when neither accessibility nor uiautomator exposes its node.
            val imeUp = try { windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } } catch (_: Throwable) { false }
            if (priv != PrivilegedShell.Mode.SHIZUKU && imeUp && PrivilegedShell.inputText(text)) {
                AgentBus.log("输入：无障碍无节点，输入法已弹出，改用 $priv 的 input text")
                return true
            }
            if (priv == PrivilegedShell.Mode.ROOT && PrivilegedShell.typeTextViaUi(text)) {
                AgentBus.log("输入：无障碍找不到可编辑节点，已用 ROOT + uiautomator/input 输入")
                return true
            }
        }
        AgentBus.log(
            "输入失败：未找到可编辑输入框（窗口数=${windowRoots().size}，候选=${candidates.size}，窗口=${describeWindows()}，" +
                "特权=$priv）",
        )
        return false
    }

    private fun waitForEditable(timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val roots = windowRoots()
            findFocusedEditable(roots)?.let { return it }
            findEditableIn(roots, requireVisible = true)?.let { return it }
            if (SystemClock.uptimeMillis() >= deadline) {
                // Last resort: an editable node hidden from isVisibleToUser.
                return findEditableIn(roots, requireVisible = false)
            }
            try { Thread.sleep(50) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt(); return null
            }
        }
    }

    private fun writeNodeText(node: AccessibilityNodeInfo, text: String, focused: Boolean): Boolean {
        if (!focused) {
            try { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Throwable) {}
        }
        val existing = if (node.isPassword) "" else runCatching { node.text?.toString().orEmpty() }.getOrDefault("")
        val target = existing + text
        if (setNodeText(node, target)) return true
        try { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) {}
        try { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Throwable) {}
        if (setNodeText(node, target)) return true
        val pasted = try {
            val cm = getSystemService(ClipboardManager::class.java)
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("freehand", target))
                node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } else false
        } catch (_: Throwable) {
            false
        }
        if (pasted) return true
        return false
    }

    /** Fallback: click the on-screen keyboard's keys through accessibility
     * (only ASCII/digits; the Honor keyboard exposes each key's label). */
    private fun typeViaImeKeys(text: String): Boolean {
        if (text.isEmpty() || text.any { it.code !in 33..126 }) return false
        val wins = try { windows } catch (_: Throwable) { emptyList() }
        val ime = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return false
        val root = try { ime.root } catch (_: Throwable) { null } ?: return false
        val keys = HashMap<String, AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 600) {
            val n = queue.removeFirst()
            visited++
            val clickable = runCatching { n.isClickable }.getOrDefault(false)
            if (clickable) {
                val labels = buildList {
                    runCatching { n.text?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                    runCatching { n.contentDescription?.toString()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }
                for (l in labels) {
                    keys.putIfAbsent(l, n)
                    val first = l.firstOrNull()
                    // "a/A", "1" style labels (not "abc" word keys with full desc)
                    if (l.length == 1) keys.putIfAbsent(first.toString().lowercase(), n)
                }
            }
            for (i in 0 until n.childCount) {
                val child = try { n.getChild(i) } catch (_: Throwable) { null } ?: continue
                queue.add(child)
            }
        }
        var typed = 0
        for (ch in text) {
            val s = ch.toString()
            val key = keys[s] ?: keys[s.lowercase()] ?: keys[s.uppercase()]
            if (key == null) {
                if (typed > 0) AgentBus.log("输入：屏幕键盘完成 $typed/${text.length} 个字符")
                return false
            }
            val ok = try { key.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
            if (!ok) {
                if (typed > 0) AgentBus.log("输入：屏幕键盘完成 $typed/${text.length} 个字符")
                return false
            }
            typed++
            try { Thread.sleep(60) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
        }
        if (typed == text.length) {
            AgentBus.log("输入：已通过屏幕键盘输入 $typed 个字符")
            return true
        }
        AgentBus.log("输入：屏幕键盘按键匹配失败（已输入 $typed/${text.length}，识别按键=${keys.size}）")
        return false
    }

    /** First visible, non-password editable field in the window (breadth-first, capped). */
    private fun findEditable(root: AccessibilityNodeInfo, requireVisible: Boolean = true): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 1200) {
            val node = queue.removeFirst()
            visited++
            val password = runCatching { node.isPassword }.getOrDefault(false)
            if (password) continue
            if (isEditableNode(node)) {
                val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
                if (visible || !requireVisible) return node
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                queue.add(child)
            }
        }
        return null
    }

    /** Press the IME action (Return / Done / Send) of the focused editable field. */
    fun imeEnter(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        waitForEditable(250)?.let { node ->
            val ok = try {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } catch (_: Throwable) {
                false
            }
            if (ok) return true
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val conn = try { inputMethod?.currentInputConnection } catch (_: Throwable) { null }
            if (conn != null) {
                return try {
                    conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    conn.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                    true
                } catch (_: Throwable) {
                    false
                }
            }
        }
        return false
    }

    fun deleteLastChar(): Boolean {
        val node = findFocusedEditable(windowRoots()) ?: return false
        if (!isEditableNode(node)) return false
        if (node.isPassword) return false
        val existing = node.text?.toString().orEmpty()
        if (existing.isEmpty()) return true
        return setNodeText(node, existing.dropLast(1))
    }

    private fun setNodeText(node: AccessibilityNodeInfo, value: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Throwable) {
            false
        }
    }

    fun globalAction(name: String): Boolean {
        val action = when (name) {
            "back", "escape", "esc" -> GLOBAL_ACTION_BACK
            // The planner runs with platform=linux, where Super/Win opens the
            // app launcher; Android's launcher is the Home screen.
            "home", "win", "super", "meta", "cmd", "command", "windows" -> GLOBAL_ACTION_HOME
            "recents", "app_switcher", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quicksettings", "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lockscreen", "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            "screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            else -> return false
        }
        return runOnMainAndWait { try { performGlobalAction(action) } catch (_: Throwable) { false } } ?: false
    }

    /** Tap, double tap, long press, drag and scroll through accessibility gestures. */
    private fun imeCovers(x: Float, y: Float): Boolean {
        val wins = try { windows } catch (_: Throwable) { emptyList() }
        val px = x.toInt()
        val py = y.toInt()
        for (w in wins) {
            if (w.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val r = Rect()
            try { w.getBoundsInScreen(r) } catch (_: Throwable) { continue }
            if (r.contains(px, py)) return true
        }
        return false
    }

    /** The IME may cover the app UI that the screenshot showed (the model often
     * clicks a Send button at the bottom-right). Click the underlying app
     * control through its accessibility node instead of the keyboard key. */
    private fun clickUnderlyingIme(x: Float, y: Float): Boolean {
        val wins = try { windows } catch (_: Throwable) { emptyList() }
        for (w in wins) {
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val root = try { w.root } catch (_: Throwable) { null } ?: continue
            if (root.packageName?.toString() == packageName) continue
            val node = try { nodeAt(root, x, y) } catch (_: Throwable) { null } ?: continue
            if (activateNodeOrParent(node)) return true
        }
        return false
    }

    private fun activateNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        while (cur != null) {
            if (isEditableNode(cur)) {
                runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                return true
            }
            val clickable = runCatching { cur.isClickable || cur.isCheckable }.getOrDefault(false)
            if (clickable) {
                val enabled = runCatching { cur.isEnabled }.getOrDefault(true)
                if (enabled) {
                    val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (ok) return true
                }
            }
            cur = try { cur.parent } catch (_: Throwable) { null }
        }
        return false
    }

    fun gestureTap(x: Float, y: Float, count: Int = 1, durationMs: Long = 45): Boolean {
        if (imeCovers(x, y)) {
            if (clickUnderlyingIme(x, y)) {
                AgentBus.log("命令：点击落在输入法区域，已改为点击被遮挡控件 (${x.toInt()},${y.toInt()})")
                return true
            }
            if (ShizukuUserService.ready && ShizukuUserService.clickAt(x.toInt(), y.toInt())) {
                AgentBus.log("命令：点击落在输入法区域，已用 Shizuku 点击被遮挡控件 (${x.toInt()},${y.toInt()})")
                return true
            }
            // Last resort: close the IME and tap the same point on the app.
            AgentBus.log("命令：点击落在输入法区域且未找到被遮挡控件，先收起输入法再点 (${x.toInt()},${y.toInt()})")
            globalAction("back")
            Thread.sleep(280)
        }
        for (i in 0 until count.coerceIn(1, 3)) {
            val path = Path().apply { moveTo(x, y) }
            if (!gesture(path, durationMs.coerceAtLeast(1))) {
                val fallback = if (durationMs >= 400) {
                    PrivilegedShell.swipe(x.toInt(), y.toInt(), x.toInt(), y.toInt(), durationMs)
                } else {
                    PrivilegedShell.tap(x.toInt(), y.toInt())
                }
                if (!fallback) return false
            }
            if (i + 1 < count) Thread.sleep(90)
        }
        return true
    }

    fun gestureSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return gesture(path, durationMs.coerceAtLeast(40)) ||
            PrivilegedShell.swipe(x1.toInt(), y1.toInt(), x2.toInt(), y2.toInt(), durationMs.coerceAtLeast(40))
    }

    private fun gesture(path: Path, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        main.post {
            listener?.onGestureState(true)
            // Let WindowManager apply FLAG_NOT_TOUCHABLE before the tap is injected,
            // otherwise the overlay chip can still swallow this gesture.
            main.postDelayed({
                try {
                    val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
                    val gd = GestureDescription.Builder().addStroke(stroke).build()
                    val accepted = dispatchGesture(gd, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            ok.set(true)
                            listener?.onGestureState(false)
                            latch.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            listener?.onGestureState(false)
                            latch.countDown()
                        }
                    }, null)
                    if (!accepted) {
                        listener?.onGestureState(false)
                        latch.countDown()
                    }
                } catch (_: Throwable) {
                    listener?.onGestureState(false)
                    latch.countDown()
                }
            }, 50)
        }
        val done = latch.await(durationMs + 2600, TimeUnit.MILLISECONDS)
        if (!done) main.post { listener?.onGestureState(false) }
        return done && ok.get()
    }

    private fun <T> runOnMainAndWait(timeoutMs: Long = 2000, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        main.post {
            try { result = block() } catch (_: Throwable) {} finally { latch.countDown() }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result
    }

    class AxFail(val code: String, message: String) : Exception(message)
    class BadOpen(message: String) : Exception(message)

    private fun rootNode(): AccessibilityNodeInfo? =
        try { runOnMainAndWait { rootInActiveWindow } } catch (_: Throwable) { null }

    /** Smallest visible, non-password node whose screen bounds contain (x, y). */
    private fun nodeAt(root: AccessibilityNodeInfo, x: Float, y: Float): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        var visited = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (visited > 2500) return
            visited++
            if (node.isPassword) return
            val r = Rect()
            try { node.getBoundsInScreen(r) } catch (_: Throwable) { return }
            if (x < r.left || x >= r.right || y < r.top || y >= r.bottom) return
            val visible = try { node.isVisibleToUser } catch (_: Throwable) { true }
            val area = r.width().toLong() * r.height().toLong()
            if (visible && area in 1 until bestArea) {
                bestArea = area
                best = node
            }
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                walk(child)
            }
        }
        walk(root)
        return best
    }

    /** Background mode click: press the clickable node at the point, never a pointer. */
    fun activateAt(x: Float, y: Float, count: Int) {
        val root = rootNode() ?: throw AxFail("off_target_element", "no active window")
        var node: AccessibilityNodeInfo? = nodeAt(root, x, y) ?: throw AxFail("off_target_element", "no element at the point")
        repeat(count.coerceIn(1, 3)) {
            var cur = node
            var clicked = false
            while (cur != null && !clicked) {
                if (cur.isEditable) throw AxFail("background_focus", "focusing a text field would steal the foreground; use Drive mode")
                if (cur.isClickable || cur.isCheckable) {
                    if (!cur.isEnabled) throw AxFail("element_disabled", "element is disabled")
                    clicked = try { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) { false }
                }
                cur = try { cur.parent } catch (_: Throwable) { null }
            }
            if (!clicked) throw AxFail("off_target_element", "nothing clickable at the point")
            node = nodeAt(root, x, y) ?: node
        }
    }

    /** Background mode scroll: the scrollable node at the point scrolls a page. */
    fun scrollAt(x: Float, y: Float, forward: Boolean) {
        val root = rootNode() ?: throw AxFail("off_target_element", "no active window")
        var node: AccessibilityNodeInfo? = nodeAt(root, x, y) ?: throw AxFail("off_target_element", "no element at the point")
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        while (node != null) {
            if (node.isScrollable || roleOf(node) in setOf("list", "scrollarea", "webarea")) {
                val ok = try { node.performAction(action) } catch (_: Throwable) { false }
                if (ok) return
            }
            node = try { node.parent } catch (_: Throwable) { null }
        }
        throw AxFail("off_target_element", "nothing scrollable at the point")
    }

    /**
     * Open an app by its launcher label or package, or a URL / bare domain in
     * the default handler. Mirrors the `open "..."` line of the desktop clients.
     * Returns the opened app's display name for `observed.opened_app`.
     */
    private fun openAliasKeywords(lower: String): List<String>? = when (lower) {
        "settings", "设置", "設定", "系统设置", "系統設定" -> listOf("settings")
        "camera", "相机", "相機" -> listOf("camera")
        "phone", "dialer", "电话", "電話", "拨号" -> listOf("dialer", "phone")
        "clock", "alarm", "时钟", "時鐘", "闹钟", "鬧鐘" -> listOf("clock", "alarm")
        "sms", "mms", "messages", "messaging", "短信", "信息", "消息", "訊息" ->
            listOf("mms", "messaging", "sms", "message")
        "wechat", "weixin", "微信" -> listOf("tencent.mm")
        "contacts", "联系人", "聯絡人", "通讯录", "通訊錄" -> listOf("contacts", "dialer")
        else -> null
    }

    private fun openAliasIntent(lower: String): Intent? = when (lower) {
        "settings", "设置", "設定", "系统设置", "系統設定" -> Intent("android.settings.SETTINGS")
        "camera", "相机", "相機" -> Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        "phone", "dialer", "电话", "電話", "拨号" -> Intent(Intent.ACTION_DIAL)
        "clock", "alarm", "时钟", "時鐘", "闹钟", "鬧鐘" -> Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS)
        "sms", "mms", "messages", "messaging", "短信", "信息", "消息", "訊息" ->
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING)
        "contacts", "联系人", "聯絡人", "通讯录", "通訊錄" ->
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS)
        else -> null
    }

    /** Package that `open "..."` resolves to, without launching it; null when unknown. */
    fun resolveOpenPackage(target: String): String? {
        val t = target.trim()
        val lower = t.lowercase()
        val pm = packageManager
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:") || lower.startsWith("tel:")) {
            return try { pm.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t)), 0)?.activityInfo?.packageName } catch (_: Throwable) { null }
        }
        if (Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/\\S*)?$").matches(t) && !t.contains(' ')) {
            val host = t.substringBefore('/').substringBefore(':')
            if (host.substringAfterLast('.').length in 2..24) {
                return try { pm.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://$t")), 0)?.activityInfo?.packageName } catch (_: Throwable) { null }
            }
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try { pm.queryIntentActivities(launcher, 0) } catch (_: Throwable) { emptyList() }
        val matches = resolved.filter { ri ->
            val label = ri.loadLabel(pm)?.toString().orEmpty()
            label.equals(t, ignoreCase = true) ||
                ri.activityInfo.packageName.equals(t, ignoreCase = true) ||
                ri.activityInfo.name.equals(t, ignoreCase = true)
        }
        if (matches.isNotEmpty()) return matches.map { it.activityInfo.packageName }.distinct().singleOrNull()
        val aliasKeywords = openAliasKeywords(lower)
        if (aliasKeywords != null) {
            val byPkg = resolved.filter { ri ->
                val p = ri.activityInfo.packageName.lowercase()
                aliasKeywords.any { p.contains(it) }
            }
            val pkgs = byPkg.map { it.activityInfo.packageName }.distinct()
            if (pkgs.size == 1) return pkgs.first()
            openAliasIntent(lower)?.let { ai ->
                return try { pm.resolveActivity(ai, 0)?.activityInfo?.packageName } catch (_: Throwable) { null }
            }
        }
        return if (pm.getLaunchIntentForPackage(t) != null) t else null
    }

    @Throws(BadOpen::class)
    fun openTarget(target: String): String {
        val t = target.trim()
        val lower = t.lowercase()
        val pm = packageManager
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:") || lower.startsWith("tel:")) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(t))
            val label = try {
                pm.resolveActivity(view, 0)?.loadLabel(pm)?.toString()
            } catch (_: Throwable) { null } ?: t
            launchOrThrow(view, target)
            return label
        }
        if (Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(/\\S*)?$").matches(t) && !t.contains(' ')) {
            val host = t.substringBefore('/').substringBefore(':')
            if (host.substringAfterLast('.').length in 2..24) {
                val view = Intent(Intent.ACTION_VIEW, Uri.parse("https://$t"))
                val label = try {
                    pm.resolveActivity(view, 0)?.loadLabel(pm)?.toString()
                } catch (_: Throwable) { null } ?: t
                launchOrThrow(view, target)
                return label
            }
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try { pm.queryIntentActivities(launcher, 0) } catch (_: Throwable) { emptyList() }
        fun launchMatch(ri: android.content.pm.ResolveInfo): String {
            val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).apply {
                component = ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            val label = ri.loadLabel(pm)?.toString() ?: target
            launchOrThrow(launch, target)
            return label
        }
        val matches = resolved.filter { ri ->
            val label = ri.loadLabel(pm)?.toString().orEmpty()
            label.equals(t, ignoreCase = true) ||
                ri.activityInfo.packageName.equals(t, ignoreCase = true) ||
                ri.activityInfo.name.equals(t, ignoreCase = true)
        }
        if (matches.isNotEmpty()) {
            val packages = matches.map { it.activityInfo.packageName }.distinct()
            if (packages.size > 1) {
                throw BadOpen("\"$target\" matches more than one app; use the package name")
            }
            return launchMatch(matches.first())
        }
        // Localized system apps ("设置", "时钟"): an English/Chinese alias first
        // finds a launcher app by package keyword, then falls back to the
        // standard intent (e.g. Settings even when only "设置" exists).
        val aliasKeywords: List<String>? = openAliasKeywords(lower)
        if (aliasKeywords != null) {
            val byPkg = resolved.filter { ri ->
                val p = ri.activityInfo.packageName.lowercase()
                aliasKeywords.any { p.contains(it) }
            }
            val pkgs = byPkg.map { it.activityInfo.packageName }.distinct()
            if (pkgs.size == 1) return launchMatch(byPkg.first())
            val aliasIntent: Intent? = openAliasIntent(lower)
            if (aliasIntent != null) {
                val label = try {
                    pm.resolveActivity(aliasIntent, 0)?.loadLabel(pm)?.toString()
                } catch (_: Throwable) {
                    null
                } ?: t
                launchOrThrow(aliasIntent, target)
                return label
            }
        }
        val direct = pm.getLaunchIntentForPackage(t)
        if (direct != null) {
            val label = try { pm.getApplicationLabel(pm.getApplicationInfo(t, 0)).toString() } catch (_: Throwable) { t }
            launchOrThrow(direct, target)
            return label
        }
        throw BadOpen("no app or domain named \"$target\"")
    }

    /** Android native alarm through AlarmClock.ACTION_SET_ALARM (clock app handles SKIP_UI). */
    @Throws(BadOpen::class)
    fun setAlarm(hour: Int, minute: Int, label: String?, days: String?): JSONObject {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.take(120))
        val dayList = alarmDays(days, hour, minute)
        if (dayList.isNotEmpty()) intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(dayList))
        val hhmm = String.format(Locale.US, "%02d:%02d", hour, minute)
        launchOrThrow(intent, "alarm $hhmm")
        val obs = JSONObject().put("via", "pid-events").put("alarm", hhmm)
        if (!days.isNullOrEmpty()) obs.put("days", days)
        return obs
    }

    private fun alarmDays(days: String?, hour: Int, minute: Int): List<Int> {
        if (days.isNullOrBlank()) return emptyList()
        val byName = mapOf(
            "sun" to Calendar.SUNDAY, "mon" to Calendar.MONDAY, "tue" to Calendar.TUESDAY,
            "wed" to Calendar.WEDNESDAY, "thu" to Calendar.THURSDAY, "fri" to Calendar.FRIDAY,
            "sat" to Calendar.SATURDAY,
        )
        return when (days) {
            "daily" -> listOf(
                Calendar.SUNDAY, Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
                Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY,
            )
            "weekdays" -> listOf(
                Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY,
            )
            "weekends" -> listOf(Calendar.SATURDAY, Calendar.SUNDAY)
            "tomorrow" -> {
                // "next HH:MM" is already tomorrow when that time passed today (one-shot).
                // Otherwise the clock app only takes weekdays, so pass tomorrow's weekday;
                // shortcut: that weekly-repeats when the requested time is still ahead today.
                val now = Calendar.getInstance()
                val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                if (hour * 60 + minute <= nowMin) {
                    emptyList()
                } else {
                    now.add(Calendar.DAY_OF_YEAR, 1)
                    listOf(now.get(Calendar.DAY_OF_WEEK))
                }
            }
            else -> days.split(',').mapNotNull { byName[it.trim()] }.distinct()
        }
    }

    /** Android native countdown timer through AlarmClock.ACTION_SET_TIMER. */
    @Throws(BadOpen::class)
    fun setTimer(seconds: Int, label: String?): JSONObject {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label.take(120))
        launchOrThrow(intent, "timer $seconds")
        return JSONObject().put("via", "pid-events").put("timer_seconds", seconds)
    }

    private var torchCameraId: String? = null

    /** Android native SMS through SmsManager (needs the SEND_SMS runtime permission). */
    @Throws(BadOpen::class)
    fun sendSms(number: String, text: String): JSONObject {
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            throw BadOpen("SEND_SMS permission is not granted; grant 短信 in the Freehand app's 权限 page")
        }
        try {
            @Suppress("DEPRECATION")
            val sms = if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java) else SmsManager.getDefault()
            val parts = sms.divideMessage(text)
            if (parts.size > 1) sms.sendMultipartTextMessage(number, null, parts, null, null)
            else sms.sendTextMessage(number, null, text, null, null)
        } catch (e: SecurityException) {
            throw BadOpen("SEND_SMS permission is not granted: ${e.message}")
        } catch (e: Exception) {
            throw BadOpen("SMS failed: ${e.message}")
        }
        return JSONObject().put("via", "pid-events").put("sms_to", number).put("chars", text.length)
    }

    /** Open the dialer with the number filled in (ACTION_DIAL needs no permission). */
    @Throws(BadOpen::class)
    fun dial(number: String): JSONObject {
        launchOrThrow(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)), "call $number")
        return JSONObject().put("via", "pid-events").put("dialer", number)
    }

    @Throws(BadOpen::class)
    fun openUrl(url: String): JSONObject {
        launchOrThrow(Intent(Intent.ACTION_VIEW, Uri.parse(url)), url)
        return JSONObject().put("via", "pid-events").put("opened_url", url)
    }

    @Throws(BadOpen::class)
    fun navigate(place: String): JSONObject {
        launchOrThrow(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(place))), "navigate $place")
        return JSONObject().put("via", "pid-events").put("navigating_to", place)
    }

    @Throws(BadOpen::class)
    fun shareText(text: String): JSONObject {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launchOrThrow(chooser, "share")
        return JSONObject().put("via", "pid-events").put("shared", true)
    }

    /** Media volume: 0-100, up, down or mute (STREAM_MUSIC). */
    @Throws(BadOpen::class)
    fun setVolume(value: String): JSONObject {
        val am = getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val cur = am.getStreamVolume(stream)
        val step = (max / 10).coerceAtLeast(1)
        val target = when (value) {
            "up" -> (cur + step).coerceAtMost(max)
            "down" -> (cur - step).coerceAtLeast(0)
            "mute" -> 0
            else -> ((value.toIntOrNull() ?: throw BadOpen("bad volume \"$value\"")) * max / 100).coerceIn(0, max)
        }
        try {
            am.setStreamVolume(stream, target, 0)
        } catch (e: SecurityException) {
            throw BadOpen("system refused the volume change: ${e.message}")
        }
        return JSONObject().put("via", "pid-events").put("volume", target * 100 / max)
    }

    /** Screen brightness: 0-100, up or down (needs the WRITE_SETTINGS special access). */
    @Throws(BadOpen::class)
    fun setBrightness(value: String): JSONObject {
        if (!Settings.System.canWrite(this)) {
            throw BadOpen("WRITE_SETTINGS is not granted; enable 修改系统设置 for Freefall in the 权限 page")
        }
        val cur = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        val target = when (value) {
            "up" -> (cur + 26).coerceAtMost(255)
            "down" -> (cur - 26).coerceAtLeast(1)
            else -> ((value.toIntOrNull() ?: throw BadOpen("bad brightness \"$value\"")) * 255 / 100).coerceIn(0, 255)
        }
        try {
            // Write the value before switching to manual: Honor/Huawei ROMs react to the
            // mode change by restoring their saved slider value, dropping a value written first.
            if (!Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)) {
                throw BadOpen("writing system settings was refused")
            }
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        } catch (e: SecurityException) {
            throw BadOpen("WRITE_SETTINGS was refused: ${e.message}")
        }
        // Read back what the system actually holds; some ROMs (Honor/Huawei) re-enable
        // auto brightness right after an app write, so the requested value may not stick.
        val after = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)
        val auto = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) ==
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        return JSONObject().put("via", "pid-events").put("brightness", after * 100 / 255)
            .put("requested", target * 100 / 255).put("auto", auto)
    }

    @Throws(BadOpen::class)
    fun setFlashlight(on: Boolean): JSONObject {
        val cm = getSystemService(CameraManager::class.java)
        val id = torchCameraId ?: try {
            cm.cameraIdList.firstOrNull { cam ->
                cm.getCameraCharacteristics(cam).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: throw BadOpen("this device has no flashlight")
        } catch (e: BadOpen) {
            throw e
        } catch (e: Exception) {
            throw BadOpen("cannot query cameras: ${e.message}")
        }.also { torchCameraId = it }
        try {
            cm.setTorchMode(id, on)
        } catch (e: Exception) {
            throw BadOpen("torch toggle failed: ${e.message}")
        }
        return JSONObject().put("via", "pid-events").put("flashlight", if (on) "on" else "off")
    }

    private fun launchOrThrow(intent: Intent, target: String) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        var error: Throwable? = null
        var ok = false
        val run = {
            try {
                startActivity(intent)
                ok = true
            } catch (t: Throwable) {
                error = t
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            run()
        } else {
            val latch = CountDownLatch(1)
            main.post { run(); latch.countDown() }
            latch.await(2000, TimeUnit.MILLISECONDS)
        }
        if (!ok) throw BadOpen("could not open \"$target\"${error?.message?.let { ": $it" } ?: ""}")
    }

    /**
     * Read the foreground app's accessibility tree for an `ax.query` /
     * Live `find`. Password fields and everything under them are never listed.
     */
    /** Builds the numbered element table for the active app (controls first, then content). */
    fun collectElementTable(
        screenW: Int,
        screenH: Int,
        frameW: Int,
        frameH: Int,
        max: Int = 150,
    ): Pair<List<run.freefall.android.core.ElementEntry>, Boolean> {
        data class Raw(
            val group: Int,
            val top: Int,
            val left: Int,
            val role: String,
            val title: String?,
            val label: String?,
            val placeholder: String?,
            val id: String?,
            val value: String?,
            val enabled: Boolean,
            val x: Int,
            val y: Int,
            val w: Int,
            val h: Int,
        )
        val sx = frameW.toDouble() / screenW.coerceAtLeast(1)
        val sy = frameH.toDouble() / screenH.coerceAtLeast(1)
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            val wins = windows.sortedByDescending { it.layer }
            for (w in wins) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                    w.type == AccessibilityWindowInfo.TYPE_SYSTEM
                ) continue
                val r = w.root ?: continue
                if (r.packageName?.toString() == packageName) continue
                roots.add(r)
            }
        } catch (_: Throwable) {
        }
        if (roots.isEmpty()) rootNode()?.let { roots.add(it) }
        lastElementPackage = roots.firstOrNull()?.packageName?.toString()
        val found = ArrayList<Raw>()
        var visited = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (visited > 2500) return
            visited++
            val password = runCatching { node.isPassword }.getOrDefault(false)
            if (password) return
            val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
            if (visible) {
                val r = Rect()
                runCatching { node.getBoundsInScreen(r) }
                if (r.width() > 0 && r.height() > 0) {
                    val role = roleOf(node)
                    val text = runCatching { node.text?.toString() }.getOrNull()?.trim()?.take(180)?.takeIf { it.isNotEmpty() }
                    val desc = runCatching { node.contentDescription?.toString() }.getOrNull()?.trim()?.take(180)?.takeIf { it.isNotEmpty() }
                    val hint = if (Build.VERSION.SDK_INT >= 26) runCatching { node.hintText?.toString() }.getOrNull()?.trim()?.take(120)?.takeIf { it.isNotEmpty() } else null
                    val clickable = runCatching { node.isClickable }.getOrDefault(false)
                    val checkable = runCatching { node.isCheckable }.getOrDefault(false)
                    val editable = runCatching { node.isEditable || role == "textfield" }.getOrDefault(role == "textfield")
                    val focusable = runCatching { node.isFocusable }.getOrDefault(false)
                    val actionable = clickable || checkable || editable || focusable
                    val hasContent = text != null || desc != null
                    if (actionable || hasContent) {
                        val enabled = runCatching { node.isEnabled }.getOrDefault(true)
                        val group = when {
                            actionable && enabled -> 0
                            actionable -> 1
                            else -> 2
                        }
                        val fx = (r.left * sx).toInt()
                        val fy = (r.top * sy).toInt()
                        val fw = (r.width() * sx).toInt().coerceAtLeast(1)
                        val fh = (r.height() * sy).toInt().coerceAtLeast(1)
                        val cx = fx + fw / 2
                        val cy = fy + fh / 2
                        if (cx in 0 until frameW && cy in 0 until frameH) {
                            found.add(
                                Raw(
                                    group = group,
                                    top = r.top,
                                    left = r.left,
                                    role = role,
                                    title = text ?: desc,
                                    label = if (desc != null && desc != text) desc else null,
                                    placeholder = hint,
                                    id = runCatching { node.viewIdResourceName }.getOrNull(),
                                    value = if (editable) text else null,
                                    enabled = enabled,
                                    x = fx, y = fy, w = fw, h = fh,
                                ),
                            )
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                if (visited > 2500) return
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                walk(child)
            }
        }
        for (root in roots) walk(root)
        found.sortWith(compareBy<Raw> { it.group }.thenBy { it.top }.thenBy { it.left })
        val truncated = found.size > max
        val out = found.take(max).mapIndexed { i, e ->
            run.freefall.android.core.ElementEntry(
                n = i + 1,
                role = e.role,
                title = e.title,
                label = e.label,
                placeholder = e.placeholder,
                id = e.id,
                value = e.value,
                enabled = e.enabled,
                x = e.x, y = e.y, w = e.w, h = e.h,
            )
        }
        return out to truncated
    }

    /** Focus or tap the editable/clickable node at a screen point (for element #N commands). */
    fun focusAt(x: Float, y: Float): Boolean {
        val roots = windowRoots()
        for (root in roots) {
            val node = nodeAt(root, x, y) ?: continue
            var cur: AccessibilityNodeInfo? = node
            while (cur != null) {
                if (isEditableNode(cur)) {
                    val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }.getOrDefault(false)
                    if (ok) return true
                    if (runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) return true
                }
                cur = try { cur.parent } catch (_: Throwable) { null }
            }
        }
        return false
    }

    fun collectElements(screenW: Int, screenH: Int, frameW: Int, frameH: Int, max: Int = 150): List<AxElementInfo> {
        val root = rootNode() ?: return emptyList()
        val out = ArrayList<AxElementInfo>()
        val sx = frameW.toDouble() / screenW.coerceAtLeast(1)
        val sy = frameH.toDouble() / screenH.coerceAtLeast(1)
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (out.size >= max || depth > 40) return
            if (node.isPassword) return
            val visible = try { node.isVisibleToUser } catch (_: Throwable) { false }
            if (visible) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val role = roleOf(node)
                    val text = node.text?.toString()?.take(160)
                    val desc = node.contentDescription?.toString()?.take(160)
                    val editable = isEditableNode(node)
                    out.add(
                        AxElementInfo(
                            n = out.size + 1,
                            role = role,
                            title = text ?: desc,
                            label = if (desc != null && desc != text) desc else null,
                            placeholder = if (Build.VERSION.SDK_INT >= 26) node.hintText?.toString()?.take(120) else null,
                            id = node.viewIdResourceName,
                            value = if (editable && !node.isPassword) text else null,
                            enabled = node.isEnabled,
                            x = (r.left * sx).toInt(),
                            y = (r.top * sy).toInt(),
                            w = (r.width() * sx).toInt(),
                            h = (r.height() * sy).toInt(),
                        ),
                    )
                }
            }
            for (i in 0 until node.childCount) {
                if (out.size >= max) return
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return out
    }
}
