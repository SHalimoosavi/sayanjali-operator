package run.freefall.android

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import run.freefall.android.core.BadCommand
import run.freefall.android.core.Button
import run.freefall.android.core.CommandResult
import run.freefall.android.core.Commands
import run.freefall.android.core.ElementEntry
import run.freefall.android.core.ElementTables
import run.freefall.android.core.FrameMappings
import run.freefall.android.core.Line
import run.freefall.android.core.Mapping
import run.freefall.android.core.Mode
import run.freefall.android.core.Safety
import run.freefall.android.core.WireCommand
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Runs one `computer.commands` line on Android, following the macOS/Rust
 * clients' contract (clients/core/src/session.rs):
 *
 *  - dry-run: plans the line (frame pixels -> screen pixels) and posts nothing;
 *  - guide: refuses every acting line, the brain only says and draws;
 *  - background: AccessibilityService actions only (node clicks, text
 *    insertion, scrolling, global actions, opening apps), never pointer input;
 *  - drive: AccessibilityService gestures (tap / long press / swipe) and the
 *    same AccessibilityService actions, after the user's consent toggle.
 *
 * `observed.via` values match the protocol's list.
 */
class Executor(
    private val frames: FrameMappings,
    private val elements: ElementTables = ElementTables(),
    private val ax: () -> FreefallAccessibilityService?,
    private val now: () -> Double,
    private val onPointer: (Double, Double) -> Unit,
    private val native: AndroidNative? = null,
) {
    fun run(cmd: WireCommand, sessionMode: Mode, driveConsent: Boolean, stopped: Boolean): CommandResult {
        if (stopped) return err(cmd, "bad_command: stopped by the user")
        val line = try {
            Commands.parse(cmd.line)
        } catch (e: BadCommand) {
            return err(cmd, "bad_command: ${e.message}")
        }
        if (line.isNative()) return native(cmd, line, sessionMode, driveConsent)
        if (!line.postsInput()) return ok(cmd, "noop")
        if (line is Line.Open) {
            // App launch uses the application context, not accessibility.
            Safety.checkMode(sessionMode, cmd.mode, driveConsent, true)?.let { return err(cmd, it) }
            return open(cmd, line, sessionMode)
        }
        val service = ax()
        Safety.checkMode(sessionMode, cmd.mode, driveConsent, service != null)?.let { return err(cmd, it) }
        if (line.isElement()) return element(cmd, line, sessionMode, service)
        if (line is Line.Release && line.key == "all") {
            if (sessionMode == Mode.DRY_RUN) return dryRun(cmd, listOf("release all"))
            return okObserved(cmd, JSONObject().put("via", "hid-events").put("released", JSONArray()))
        }
        val seq = cmd.frameSeq ?: cmd.seq ?: return err(cmd, "no_frame_mapping")
        val mapping = frames.get(seq) ?: return err(cmd, "no_frame_mapping")
        if (sessionMode == Mode.DRY_RUN) return dryRun(cmd, planned(line, mapping))
        val svc = service ?: return err(cmd, "no_target_app")
        return try {
            when (sessionMode) {
                Mode.BACKGROUND -> background(cmd, line, mapping, svc)
                Mode.DRIVE -> drive(cmd, line, mapping, svc)
                else -> err(cmd, "bad_command: guide mode never acts")
            }
        } catch (e: FreefallAccessibilityService.AxFail) {
            err(cmd, if (e.message.isNullOrBlank()) e.code else "${e.code}: ${e.message}")
        } catch (e: FreefallAccessibilityService.BadOpen) {
            err(cmd, "bad_command: ${e.message}")
        } catch (e: IllegalArgumentException) {
            err(cmd, if (e.message?.startsWith("bad_command") == true) e.message!! else "bad_command: ${e.message}")
        }
    }

    // ------------------------------------------------------------ Android native commands

    /**
     * Android native commands: executed through Android intents / system settings
     * instead of tapping an app (alarm, timer, sms, call, url, navigate, share,
     * volume, brightness, flashlight).
     */
    private fun native(cmd: WireCommand, line: Line, mode: Mode, driveConsent: Boolean): CommandResult {
        val actions = native ?: return err(cmd, "no_target_app")
        Safety.checkMode(mode, cmd.mode, driveConsent, true)?.let { return err(cmd, it) }
        if (mode == Mode.DRY_RUN) return dryRun(cmd, listOf(cmd.line.trim()))
        return try {
            val observed = when (line) {
                is Line.Alarm -> actions.setAlarm(line.hour, line.minute, line.label, line.days)
                is Line.Timer -> actions.setTimer(line.seconds, line.label)
                is Line.Sms -> actions.openSmsComposer(line.number, line.text)
                is Line.Call -> actions.dial(line.number)
                is Line.Url -> actions.openUrl(line.url)
                is Line.Volume -> actions.setVolume(line.value)
                is Line.Brightness -> actions.setBrightness(line.value)
                is Line.Flashlight -> actions.setFlashlight(line.on)
                is Line.Navigate -> actions.navigate(line.place)
                is Line.Share -> actions.shareText(line.text)
                else -> return err(cmd, "bad_command: not a native command")
            }
            okObserved(cmd, observed)
        } catch (e: FreefallAccessibilityService.AxFail) {
            err(cmd, if (e.message.isNullOrBlank()) e.code else "${e.code}: ${e.message}")
        } catch (e: FreefallAccessibilityService.BadOpen) {
            err(cmd, "${nativeVerb(line)}_failed: ${e.message.orEmpty()}")
        } catch (e: IllegalArgumentException) {
            err(cmd, "bad_command: ${e.message}")
        }
    }

    private fun nativeVerb(line: Line): String = when (line) {
        is Line.Alarm -> "alarm"
        is Line.Timer -> "timer"
        is Line.Sms -> "sms"
        is Line.Call -> "call"
        is Line.Url -> "url"
        is Line.Volume -> "volume"
        is Line.Brightness -> "brightness"
        is Line.Flashlight -> "flashlight"
        is Line.Navigate -> "navigate"
        is Line.Share -> "share"
        else -> "native"
    }

    // ------------------------------------------------------------ dry run

    private fun dryRun(cmd: WireCommand, planned: List<String>): CommandResult =
        okObserved(cmd, JSONObject().put("via", "dry-run").put("planned", JSONArray(planned)))

    private fun planned(line: Line, m: Mapping): List<String> {
        fun p(px: Long, py: Long): Pair<Double, Double> = m.toGlobal(px, py)
        fun at(px: Long, py: Long): String = p(px, py).let { "mouse_move ${f(it.first)} ${f(it.second)}" }
        fun click(button: Button, n: Int): List<String> =
            (0 until n).flatMap { listOf("mouse_down ${btn(button)}", "mouse_up ${btn(button)}") }
        fun key(k: String, down: Boolean) = (if (down) "key_down " else "key_up ") + k
        return when (line) {
            is Line.Move -> listOf(at(line.x, line.y))
            is Line.Click -> listOf(at(line.x, line.y)) + click(line.button, line.count)
            is Line.DoubleClick -> listOf(at(line.x, line.y)) + click(Button.LEFT, 2)
            is Line.Drag -> listOf(at(line.x1, line.y1), "mouse_down left", at(line.x2, line.y2), "mouse_up left")
            is Line.Scroll -> {
                val dx = scrollLines(line.dx)
                val dy = scrollLines(line.dy)
                listOf(at(line.x, line.y), "scroll $dx $dy")
            }
            is Line.TypeText -> listOf("unicode ${line.text.length} chars")
            is Line.Press -> line.keys.map { key(it, true) } + line.keys.reversed().map { key(it, false) }
            is Line.Hold -> listOf(key(line.key, true))
            is Line.Release -> listOf(key(line.key, false))
            is Line.Wait -> listOf("sleep ${line.ms}")
            is Line.Open -> listOf("open")
            else -> emptyList()
        }
    }

    /** Rust plan.rs: positive lines move up/left; frame pixels / 40, ties to even. */
    private fun scrollLines(pixels: Long): Long {
        val lines = Math.rint(pixels / 40.0).toLong()
        return if (lines == 0L) -pixels.sign.toLong() else -lines
    }

    private fun btn(b: Button) = when (b) {
        Button.LEFT -> "left"
        Button.RIGHT -> "right"
        Button.MIDDLE -> "middle"
    }

    private fun f(v: Double): String = String.format(Locale.US, "%.1f", v)

    // ------------------------------------------------------------ open

    private fun open(cmd: WireCommand, line: Line.Open, mode: Mode): CommandResult {
        if (mode == Mode.DRY_RUN) return dryRun(cmd, listOf("open"))
        val actions = native ?: return err(cmd, "no_target_app")
        val svc = ax()
        val beforePkg = svc?.foregroundPackage()
        val beforeLabel = svc?.currentLabel()
        val targetPkg = actions.resolveOpenPackage(line.target)
        val want = line.target.trim().lowercase(Locale.ROOT)
        val cur = beforeLabel?.trim()?.lowercase(Locale.ROOT)
        val sameApp = (targetPkg != null && beforePkg != null && targetPkg == beforePkg) ||
            (cur != null && cur.isNotEmpty() && (cur == want || cur.contains(want) || want.contains(cur)))
        if (sameApp) {
            AgentBus.log("open \"${line.target}\"：应用已在前台，跳过重复启动")
            return okObserved(
                cmd,
                JSONObject().put("via", "pid-events").put("opened_app", beforeLabel).put("already_foreground", true),
            )
        }
        val label = try {
            actions.openTarget(line.target)
        } catch (e: FreefallAccessibilityService.BadOpen) {
            return err(cmd, "open_not_found: ${e.message.orEmpty()}")
        }
        if (svc != null) {
            // Wait for the launched app to actually reach the foreground (cold starts can take seconds).
            val deadline = SystemClock.uptimeMillis() + 3000
            while (SystemClock.uptimeMillis() < deadline) {
                val pkg = svc.foregroundPackage()
                val curLabel = svc.currentLabel()
                val changed = (targetPkg != null && pkg == targetPkg) ||
                    (beforePkg == null && pkg != null) ||
                    (beforePkg != null && pkg != null && pkg != beforePkg) ||
                    curLabel == label
                if (changed) {
                    try { Thread.sleep(180) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    break
                }
                try { Thread.sleep(80) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
        } else {
            try { Thread.sleep(700) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        return okObserved(cmd, JSONObject().put("via", "pid-events").put("opened_app", label))
    }

    // ------------------------------------------------------------ element #N commands

    private fun element(
        cmd: WireCommand,
        line: Line,
        mode: Mode,
        svc: FreefallAccessibilityService?,
    ): CommandResult {
        val tableId = cmd.elementTable
        val n = cmd.elementN
        if (tableId == null || n == null) return err(cmd, "bad_command: element line without a table")
        if (mode == Mode.DRY_RUN) {
            val verb = when (line) {
                is Line.TypeElement -> "insert"
                is Line.FocusElement -> "focus"
                else -> "press"
            }
            return dryRun(cmd, listOf("ax $verb #$n"))
        }
        if (mode == Mode.GUIDE) return err(cmd, "bad_command: guide mode never acts")
        val table = elements.get(tableId) ?: return err(cmd, "stale_target")
        val entry = table.elements[n] ?: return err(cmd, "stale_target")
        if (!entry.enabled && line !is Line.FocusElement) return err(cmd, "element_disabled")
        val mapping = frames.get(cmd.frameSeq ?: cmd.seq ?: -1) ?: frames.newest()
            ?: return err(cmd, "no_frame_mapping")
        val m = Mapping(mapping.region, table.width, table.height)
        val (gx, gy) = try {
            m.toGlobal((entry.x + entry.w / 2).toLong(), (entry.y + entry.h / 2).toLong())
        } catch (e: IllegalArgumentException) {
            return err(cmd, e.message ?: "bad_command: point outside the frame")
        }
        val s = svc ?: return err(cmd, "no_target_app")
        val readback = JSONObject()
            .put("role", entry.role)
            .put("title", entry.title ?: "")
            .put("label", entry.label ?: "")
        return try {
            when (line) {
                is Line.PressElement -> {
                    if (mode == Mode.BACKGROUND) {
                        s.activateAt(gx.toFloat(), gy.toFloat(), 1)
                        onPointer(gx, gy)
                        okObserved(cmd, JSONObject().put("via", "ax-press").put("element", readback))
                    } else if (mode == Mode.DRIVE) {
                        if (!s.gestureTap(gx.toFloat(), gy.toFloat(), 1, 45)) {
                            throw FreefallAccessibilityService.AxFail("bad_command", "tap gesture was refused")
                        }
                        onPointer(gx, gy)
                        okObserved(cmd, JSONObject().put("via", "hid-events").put("element", readback))
                    } else {
                        err(cmd, "bad_command: guide mode never acts")
                    }
                }
                is Line.FocusElement -> {
                    if (mode == Mode.BACKGROUND) {
                        throw FreefallAccessibilityService.AxFail(
                            "background_focus",
                            "focusing would steal the foreground in Background mode; use coordinates or Drive mode",
                        )
                    }
                    if (mode != Mode.DRIVE) return err(cmd, "bad_command: guide mode never acts")
                    val ok = s.focusAt(gx.toFloat(), gy.toFloat())
                    if (!ok && !s.gestureTap(gx.toFloat(), gy.toFloat(), 1, 45)) {
                        throw FreefallAccessibilityService.AxFail("bad_command", "focus gesture was refused")
                    }
                    onPointer(gx, gy)
                    okObserved(cmd, JSONObject().put("via", "ax-press").put("element", readback))
                }
                is Line.TypeElement -> {
                    if (mode == Mode.DRIVE) {
                        val ok = s.focusAt(gx.toFloat(), gy.toFloat())
                        if (!ok) s.gestureTap(gx.toFloat(), gy.toFloat(), 1, 45)
                        Thread.sleep(140)
                    }
                    if (!s.typeText(line.text)) {
                        throw FreefallAccessibilityService.AxFail("bad_command", "no focused text field to type into")
                    }
                    onPointer(gx, gy)
                    okObserved(cmd, JSONObject().put("via", "ax-insert").put("element", readback))
                }
                else -> err(cmd, "bad_command: unsupported element line")
            }
        } catch (e: FreefallAccessibilityService.AxFail) {
            err(cmd, if (e.message.isNullOrBlank()) e.code else "${e.code}: ${e.message}")
        } catch (e: FreefallAccessibilityService.BadOpen) {
            err(cmd, "bad_command: ${e.message}")
        } catch (e: IllegalArgumentException) {
            err(cmd, "bad_command: ${e.message}")
        }
    }

    // ------------------------------------------------------------ background: AX only

    private fun background(cmd: WireCommand, line: Line, m: Mapping, svc: FreefallAccessibilityService): CommandResult {
        return when (line) {
            is Line.Move -> ok(cmd, "noop")
            is Line.Click -> {
                val (x, y) = point(line.x, line.y, m)
                svc.activateAt(x, y, line.count)
                onPointer(x.toDouble(), y.toDouble())
                ok(cmd, "ax-press")
            }
            is Line.DoubleClick -> {
                val (x, y) = point(line.x, line.y, m)
                svc.activateAt(x, y, 1)
                onPointer(x.toDouble(), y.toDouble())
                ok(cmd, "ax-press")
            }
            is Line.Scroll -> {
                val (x, y) = point(line.x, line.y, m)
                val forward = if (line.dy != 0L) line.dy > 0 else line.dx > 0
                svc.scrollAt(x, y, forward)
                ok(cmd, "ax-value")
            }
            is Line.TypeText -> typeText(cmd, svc, line.text, "background_focus")
            is Line.Press -> {
                if (line.keys.size != 1) {
                    throw FreefallAccessibilityService.AxFail("background_focus", "key combos need Drive mode on Android")
                }
                ok(cmd, pressKey(svc, line.keys[0]))
            }
            is Line.Drag, is Line.Hold, is Line.Release ->
                throw FreefallAccessibilityService.AxFail("background_focus", "pointer input needs Drive mode on Android")
            else -> err(cmd, "bad_command: unsupported line in Background mode")
        }
    }

    // ------------------------------------------------------------ drive: gestures + AX

    private fun drive(cmd: WireCommand, line: Line, m: Mapping, svc: FreefallAccessibilityService): CommandResult {
        return when (line) {
            is Line.Move -> ok(cmd, "noop")
            is Line.Click -> {
                val (x, y) = point(line.x, line.y, m)
                if (line.button == Button.LEFT) {
                    if (!svc.gestureTap(x, y, line.count.coerceIn(1, 3), 45)) throw FreefallAccessibilityService.AxFail("bad_command", "tap gesture was refused")
                } else {
                    repeat(line.count.coerceIn(1, 3)) {
                        if (!svc.gestureTap(x, y, 1, 650)) throw FreefallAccessibilityService.AxFail("bad_command", "long press gesture was refused")
                        if (it < line.count - 1) Thread.sleep(120)
                    }
                }
                onPointer(x.toDouble(), y.toDouble())
                ok(cmd, "hid-events")
            }
            is Line.DoubleClick -> {
                val (x, y) = point(line.x, line.y, m)
                if (!svc.gestureTap(x, y, 2, 45)) throw FreefallAccessibilityService.AxFail("bad_command", "double tap gesture was refused")
                onPointer(x.toDouble(), y.toDouble())
                ok(cmd, "hid-events")
            }
            is Line.Drag -> {
                val (x1, y1) = point(line.x1, line.y1, m)
                val (x2, y2) = point(line.x2, line.y2, m)
                if (!svc.gestureSwipe(x1, y1, x2, y2, 350)) throw FreefallAccessibilityService.AxFail("bad_command", "drag gesture was refused")
                onPointer(x2.toDouble(), y2.toDouble())
                ok(cmd, "hid-events")
            }
            is Line.Scroll -> {
                val (x, y) = point(line.x, line.y, m)
                val screenW = m.region[0] + m.region[2]
                val screenH = m.region[1] + m.region[3]
                // dy > 0 scrolls down: the finger moves up. Distances are frame
                // pixels mapped to screen pixels, with a floor so a wheel notch
                // still moves on a phone-sized screen.
                var dx = m.sx(line.dx.toDouble())
                var dy = m.sy(line.dy.toDouble())
                if (abs(dy) < 90) dy = if (dy >= 0) 220.0 else -220.0
                if (abs(dx) > 0 && abs(dx) < 90) dx = if (dx >= 0) 180.0 else -180.0
                val gap = 48.0
                val toX = (x - dx).coerceIn(gap, screenW - gap)
                val toY = (y - dy).coerceIn(gap, screenH - gap)
                val fromX = (x + dx * 0.18).coerceIn(gap, screenW - gap)
                val fromY = (y + dy * 0.18).coerceIn(gap, screenH - gap)
                if (!svc.gestureSwipe(fromX.toFloat(), fromY.toFloat(), toX.toFloat(), toY.toFloat(), 320)) {
                    throw FreefallAccessibilityService.AxFail("bad_command", "scroll gesture was refused")
                }
                ok(cmd, "hid-events")
            }
            is Line.TypeText -> typeText(cmd, svc, line.text, "bad_command")
            is Line.Press -> {
                if (line.keys.size != 1) {
                    throw FreefallAccessibilityService.AxFail("bad_command", "key combo \"${line.keys.joinToString("+")}\" is not available on Android")
                }
                ok(cmd, pressKey(svc, line.keys[0]))
            }
            is Line.Hold, is Line.Release ->
                throw FreefallAccessibilityService.AxFail("bad_command", "hold/release is not available on Android")
            else -> err(cmd, "bad_command: unsupported line in Drive mode")
        }
    }

    // ------------------------------------------------------------ helpers

    /**
     * Type into the focused/visible editable field. When the screen has no
     * editable field, Android has no launcher search to type into, so a text
     * that names an app (the Linux planner's `press win`, `type "settings"`,
     * `press return`) opens that app instead, like typing into the launcher search.
     */
    private fun typeText(cmd: WireCommand, svc: FreefallAccessibilityService, text: String, noFieldCode: String): CommandResult {
        if (svc.typeText(text)) return ok(cmd, "ax-insert")
        val label = try {
            svc.openTarget(text.trim())
        } catch (_: FreefallAccessibilityService.BadOpen) {
            null
        } catch (_: FreefallAccessibilityService.AxFail) {
            null
        }
        if (label != null) return okObserved(cmd, JSONObject().put("via", "pid-events").put("opened_app", label))
        throw FreefallAccessibilityService.AxFail(noFieldCode, "no focused text field to type into")
    }

    /** Single key presses Android can do through Accessibility: IME actions, text edits, global actions. */
    private fun pressKey(svc: FreefallAccessibilityService, key: String): String = when (key) {
        // Enter with no focused text field is a harmless no-op on Android; the
        // Linux planner writes it after typing an app name into "search".
        "return", "enter" -> if (svc.imeEnter()) "ax-press" else "noop"
        "backspace", "delete", "del" -> if (svc.deleteLastChar()) "ax-insert" else throw FreefallAccessibilityService.AxFail("bad_command", "no focused editable field to delete from")
        "space" -> if (svc.typeText(" ")) "ax-insert" else throw FreefallAccessibilityService.AxFail("bad_command", "no focused text field to type into")
        else -> if (svc.globalAction(key)) "ax-press" else throw FreefallAccessibilityService.AxFail("bad_command", "key \"$key\" is not available on Android")
    }

    private fun point(px: Long, py: Long, m: Mapping): Pair<Float, Float> {
        val g = m.toGlobal(px, py)
        return g.first.toFloat() to g.second.toFloat()
    }

    private fun ok(cmd: WireCommand, via: String): CommandResult =
        okObserved(cmd, JSONObject().put("via", via))

    private fun okObserved(cmd: WireCommand, observed: JSONObject): CommandResult =
        CommandResult(cmd.cmdId, true, now(), observed = observed)

    private fun err(cmd: WireCommand, error: String): CommandResult =
        CommandResult(cmd.cmdId, false, now(), error = error)

    @Suppress("unused")
    private fun roundF(v: Double): Double = (v * 10).roundToInt() / 10.0
}
