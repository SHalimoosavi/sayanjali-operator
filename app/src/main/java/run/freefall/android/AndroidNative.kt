package run.freefall.android

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.SmsManager
import org.json.JSONObject
import run.freefall.android.FreefallAccessibilityService.BadOpen
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Android native actions (app launch, alarm, timer, SMS, dialer, URL, maps,
 * share, volume, brightness, flashlight) backed by the application context,
 * so system commands keep working even when the accessibility service is
 * disconnected or reconnecting.
 */
class AndroidNative(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())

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
        val pm = context.packageManager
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
        val pm = context.packageManager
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
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            throw BadOpen("SEND_SMS permission is not granted; grant 短信 in the Freehand app's 权限 page")
        }
        try {
            @Suppress("DEPRECATION")
            val sms = if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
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
        val am = context.getSystemService(AudioManager::class.java)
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
        if (!Settings.System.canWrite(context)) {
            throw BadOpen("WRITE_SETTINGS is not granted; enable 修改系统设置 for Freefall in the 权限 page")
        }
        val cur = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        val target = when (value) {
            "up" -> (cur + 26).coerceAtMost(255)
            "down" -> (cur - 26).coerceAtLeast(1)
            else -> ((value.toIntOrNull() ?: throw BadOpen("bad brightness \"$value\"")) * 255 / 100).coerceIn(0, 255)
        }
        try {
            // Write the value before switching to manual: Honor/Huawei ROMs react to the
            // mode change by restoring their saved slider value, dropping a value written first.
            if (!Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)) {
                throw BadOpen("writing system settings was refused")
            }
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        } catch (e: SecurityException) {
            throw BadOpen("WRITE_SETTINGS was refused: ${e.message}")
        }
        // Read back what the system actually holds; some ROMs (Honor/Huawei) re-enable
        // auto brightness right after an app write, so the requested value may not stick.
        val after = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, target)
        val auto = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) ==
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        return JSONObject().put("via", "pid-events").put("brightness", after * 100 / 255)
            .put("requested", target * 100 / 255).put("auto", auto)
    }

    @Throws(BadOpen::class)
    fun setFlashlight(on: Boolean): JSONObject {
        val cm = context.getSystemService(CameraManager::class.java)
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
                context.startActivity(intent)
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

}
