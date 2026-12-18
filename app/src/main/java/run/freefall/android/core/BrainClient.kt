package run.freefall.android.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class DisplayInfo(val id: Int, val widthPt: Double, val heightPt: Double, val scale: Double) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("width_pt", widthPt).put("height_pt", heightPt)
        .put("scale", scale).put("origin", JSONArray().put(0).put(0))
}

data class WireCommand(
    val cmdId: String,
    val line: String,
    val seq: Int?,
    val frameSeq: Int?,
    val mode: Mode?,
    val target: Pair<Double, Double>?,
    val elementTable: String?,
    val elementN: Int?,
    val axOnly: Boolean,
)

data class CommandResult(
    val cmdId: String,
    val ok: Boolean,
    val at: Double,
    val error: String? = null,
    val observed: JSONObject? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("cmd_id", cmdId); put("ok", ok); put("at", at)
        if (error != null) put("error", error)
        if (observed != null) put("observed", observed)
    }
}

data class AxElementInfo(
    val n: Int?,
    val role: String,
    val title: String? = null,
    val label: String? = null,
    val placeholder: String? = null,
    val id: String? = null,
    val value: String? = null,
    val enabled: Boolean? = null,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        if (n != null) put("n", n)
        put("role", role)
        if (title != null) put("title", title)
        if (label != null) put("label", label)
        if (placeholder != null) put("placeholder", placeholder)
        if (id != null) put("id", id)
        if (value != null) put("value", value)
        if (enabled != null) put("enabled", enabled)
        put("x", x).put("y", y).put("w", w).put("h", h)
    }
}

interface BrainListener {
    fun onOpen() {}
    fun onSessionCreated(session: String, brain: String, provider: String?, decider: String?, stt: String?, voiceLocal: Boolean) {}
    fun onLabel(label: String, detail: String?) {}
    fun onSay(text: String) {}
    fun onTask(taskId: String, state: String, title: String, notes: List<String>) {}
    fun onCommands(cmds: List<WireCommand>) {}
    fun onConfirmRequest(confirmId: String, summary: String, countdownS: Double) {}
    fun onSafety(cmdId: String, target: Pair<Double, Double>?, risk: Double?, outcome: String?, withdrawn: Boolean) {}
    fun onAxQuery(queryId: String?, app: String?) {}
    fun onError(code: String, message: String) {}
    fun onInkDraw(shape: String, params: JSONObject, color: String?, ttlMs: Long?) {}
    fun onClosed(reason: String?) {}
    fun onFailure(error: String) {}
}

/**
 * The WebSocket to the Freefall brain (`ws://HOST:8765/v1/session`), speaking
 * protocol v1 envelopes and binary media frames. Pure JVM: no Android imports,
 * so it is exercised by unit tests against a real brain too.
 */
class BrainClient(
    private val url: String,
    private val clientName: String = "freefall-android/0.1.0",
    private val displays: List<DisplayInfo>,
    private val capabilities: List<String>,
    private val listener: BrainListener,
    // "android" for the patched brain bundled in the app; "linux" when talking
    // to an unmodified upstream brain (which only accepts macos/windows/linux).
    private val platform: String = "linux",
) {
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var ws: WebSocket? = null
    private val started = System.nanoTime()
    private var eventId = 0L
    @Volatile var session: String? = null
        private set
    @Volatile var closed = false
        private set
    @Volatile private var closing = false
    private var mode: Mode = Mode.DRY_RUN
    @Volatile private var driveConsent = false
    @Volatile private var ownerToken: String? = null
    @Volatile private var ownerNonce: String? = null
    // Until the brain proves it holds our owner token, only session.created is read.
    @Volatile private var verified = true

    fun now(): Double = (System.nanoTime() - started) / 1_000_000_000.0

    fun connect(mode: Mode, driveConsent: Boolean, confirmations: Boolean = true, ownerToken: String? = null) {
        this.mode = mode
        this.driveConsent = driveConsent
        this.ownerToken = ownerToken
        this.ownerNonce = null
        this.verified = ownerToken == null
        closed = false
        closing = false
        val request = Request.Builder().url(url).build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                listener.onOpen()
                val modes = JSONArray().put("dry-run")
                if (mode != Mode.DRY_RUN) modes.put(mode.wire)
                val data = JSONObject()
                    .put("client", clientName)
                    .put("displays", JSONArray().put(displays.first().toJson()))
                    .put("modes", modes)
                    .put("mode", mode.wire)
                    .put("input_backend", if (mode == Mode.DRY_RUN) "dry-run" else "android-accessibility")
                    .put("platform", platform)
                    .put("capabilities", JSONArray(capabilities))
                    .put("confirmations", confirmations)
                if (mode == Mode.DRIVE) data.put("drive_consent", driveConsent)
                val token = ownerToken
                if (token != null) {
                    val nonce = Owner.randomHex()
                    ownerNonce = nonce
                    data.put("owner_nonce", nonce).put("owner_proof", Owner.proofForApp(token, nonce))
                }
                sendRaw("session.create", data)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    handleText(text)
                } catch (e: Exception) {
                    listener.onError("bad_event", "Bad event from brain: ${e.message}")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleBinary(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                closed = true
                webSocket.close(1000, null)
                if (!closing) listener.onClosed(reason.ifEmpty { null })
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed = true
                if (!closing) listener.onClosed(reason.ifEmpty { null })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closed = true
                if (!closing) listener.onFailure(t.message ?: t.javaClass.simpleName)
            }
        })
    }

    fun close() {
        closing = true
        closed = true
        ws?.close(1000, "bye")
        ws = null
    }

    fun updateDriveConsent(consent: Boolean) {
        driveConsent = consent
        if (session != null) sendClientState(emptyList(), null, null, 0.0, 0.0, consent)
    }

    private fun nextId(): String {
        eventId += 1
        return "evt_%016x".format(eventId)
    }

    @Synchronized
    private fun sendRaw(type: String, data: JSONObject) {
        val env = JSONObject()
            .put("type", type)
            .put("id", nextId())
            .put("session", session ?: JSONObject.NULL)
            .put("ts", now())
            .put("data", data)
        ws?.send(env.toString())
    }

    @Synchronized
    private fun sendBinary(bytes: ByteArray) {
        ws?.send(bytes.toByteString())
    }

    // ---- client -> brain events ----

    fun sendTextRequest(text: String) = sendRaw("input.text.append", JSONObject().put("text", text))

    fun sendFrame(seq: Int, jpeg: ByteArray, width: Int, height: Int, captured: Double, scale: Double) {
        val ts = now()
        sendBinary(Media.pack(Media.KIND_SCREEN_FRAME, ts, seq, jpeg))
        sendRaw(
            "media.frame.meta",
            JSONObject()
                .put("seq", seq)
                .put("width", width)
                .put("height", height)
                .put("display", displays.first().id)
                .put("scale", scale)
                .put("captured", captured.coerceAtMost(ts)),
        )
    }

    fun sendAudio(seq: Int, pcm16le: ByteArray, offset: Int = 0, length: Int = pcm16le.size) {
        if (length <= 0) return
        sendBinary(Media.pack(Media.KIND_AUDIO_IN, now(), seq, pcm16le, offset, length))
    }

    fun sendAudioEnd(pointerX: Double, pointerY: Double) {
        sendRaw(
            "input.audio.end",
            JSONObject().put("pointer", JSONObject().put("x", pointerX).put("y", pointerY)),
        )
    }

    fun sendResults(results: List<CommandResult>) {
        if (results.isEmpty()) return
        val arr = JSONArray()
        results.forEach { arr.put(it.toJson()) }
        sendRaw("computer.command.results", JSONObject().put("results", arr))
    }

    fun sendElements(
        tableId: String,
        frameSeq: Int,
        width: Int,
        height: Int,
        elements: List<ElementEntry>,
        truncated: Boolean,
        unchanged: Boolean,
    ) {
        val data = JSONObject()
            .put("table", tableId)
            .put("frame_seq", frameSeq)
            .put("frame", JSONArray().put(width).put(height))
        if (unchanged) {
            data.put("unchanged", true)
        } else {
            val arr = JSONArray()
            for (e in elements) arr.put(e.toJson())
            data.put("elements", arr)
            if (truncated) data.put("truncated", true)
        }
        sendRaw("ax.elements", data)
    }

    fun sendConfirmReply(confirmId: String, approved: Boolean) {
        sendRaw("confirm.reply", JSONObject().put("confirm_id", confirmId).put("approved", approved))
    }

    fun sendNack(scope: String, cmdIds: List<String>, released: List<String> = emptyList()) {
        sendRaw(
            "computer.input.nack",
            JSONObject()
                .put("scope", scope)
                .put("cmd_ids", JSONArray(cmdIds))
                .put("released", JSONArray(released)),
        )
    }

    fun sendClientState(
        held: List<String>,
        frontmostApp: String?,
        frontmostBundle: String?,
        pointerX: Double,
        pointerY: Double,
        consent: Boolean = driveConsent,
        axFocusRole: String? = null,
        axFocusTitle: String? = null,
    ) {
        val data = JSONObject()
            .put("held", JSONArray(held))
            .put("pointer", JSONObject().put("x", pointerX).put("y", pointerY))
            .put("drive_consent", consent)
        if (frontmostApp != null) data.put("frontmost_app", frontmostApp) else data.put("frontmost_app", JSONObject.NULL)
        if (frontmostBundle != null) data.put("frontmost_bundle", frontmostBundle)
        if (axFocusRole != null) {
            data.put("ax_focus", JSONObject().put("role", axFocusRole).put("title", axFocusTitle ?: ""))
        }
        sendRaw("client.state", data)
    }

    fun sendAxResult(queryId: String, app: String?, elements: List<AxElementInfo>, frame: Pair<Int, Int>?) {
        val arr = JSONArray()
        elements.forEach { arr.put(it.toJson()) }
        val data = JSONObject().put("query_id", queryId).put("elements", arr)
        if (app != null) data.put("app", app) else data.put("app", JSONObject.NULL)
        if (frame != null) data.put("frame", JSONArray().put(frame.first).put(frame.second))
        sendRaw("ax.result", data)
    }

    fun sendDrawEvent(kind: String, ids: List<String> = emptyList(), by: String = "user") {
        val data = JSONObject().put("kind", kind).put("by", by)
        if (ids.isNotEmpty()) data.put("ids", JSONArray(ids))
        sendRaw("draw.event", data)
    }

    fun sendAnswerInsert(text: String) = sendRaw("answer.insert", JSONObject().put("text", text))

    // ---- brain -> client events ----

    internal fun handleText(text: String) {
        if (closing) return
        val env = JSONObject(text)
        val type = env.optString("type")
        val d = env.optJSONObject("data") ?: JSONObject()
        if (type == "session.created" && !verified) {
            val token = ownerToken
            val nonce = ownerNonce
            val got = d.optStringOrNull("owner_proof")
            if (token == null || nonce == null || got == null || !Owner.matches(Owner.proofForBrain(token, nonce), got)) {
                closed = true
                closing = true
                runCatching { ws?.close(1008, "owner proof mismatch") }
                listener.onFailure("brain 未通过 owner 校验（不是本应用启动的 brain，或 token 不一致）")
                return
            }
            verified = true
        } else if (!verified) {
            return
        }
        when (type) {
            "session.created" -> {
                session = env.optString("session").takeIf { it.isNotEmpty() && it != "null" }
                listener.onSessionCreated(
                    session = session ?: "",
                    brain = d.optString("brain", "freefall"),
                    provider = d.optStringOrNull("provider"),
                    decider = d.optStringOrNull("decider"),
                    stt = d.optStringOrNull("stt"),
                    voiceLocal = d.optBoolean("voice_local", false),
                )
            }
            "computer.label.updated" -> listener.onLabel(d.optString("label", "Idle"), d.optStringOrNull("detail"))
            "say" -> listener.onSay(d.optString("text", ""))
            "task.updated" -> {
                val notes = ArrayList<String>()
                val a = d.optJSONArray("notes")
                if (a != null) for (i in 0 until a.length()) notes.add(a.optString(i))
                else d.optStringOrNull("notes")?.let { notes.add(it) }
                listener.onTask(d.opt("task_id")?.toString() ?: "", d.optString("state", ""), d.optString("title", ""), notes)
            }
            "computer.commands" -> {
                val arr = d.optJSONArray("cmds") ?: JSONArray()
                val cmds = ArrayList<WireCommand>()
                for (i in 0 until arr.length()) {
                    val c = arr.optJSONObject(i) ?: continue
                    val mode = c.optStringOrNull("mode")?.let { Mode.parse(it) }
                    val t = c.optJSONObject("target")
                    val el = c.optJSONObject("element")
                    cmds.add(
                        WireCommand(
                            cmdId = c.optString("cmd_id"),
                            line = c.optString("line"),
                            seq = c.optIntOrNull("seq"),
                            frameSeq = c.optIntOrNull("frame_seq") ?: c.optIntOrNull("seq"),
                            mode = mode,
                            target = if (t != null) t.optDouble("x") to t.optDouble("y") else null,
                            elementTable = el?.optStringOrNull("table"),
                            elementN = el?.optIntOrNull("n"),
                            axOnly = c.optBoolean("ax_only", false),
                        ),
                    )
                }
                listener.onCommands(cmds)
            }
            "confirm.request" -> listener.onConfirmRequest(
                d.optString("confirm_id"), d.optString("summary"), d.optDouble("countdown_s", 30.0),
            )
            "computer.safety.started" -> {
                val t = d.optJSONObject("target")
                listener.onSafety(
                    d.optString("cmd_id"),
                    if (t != null) t.optDouble("x") to t.optDouble("y") else null,
                    d.optDoubleOrNull("risk"), d.optStringOrNull("outcome"), false,
                )
            }
            "computer.safety.finished" -> listener.onSafety(
                d.optString("cmd_id"), null, d.optDoubleOrNull("risk"),
                d.optStringOrNull("outcome"), d.optBoolean("withdrawn", false),
            )
            "ax.query" -> listener.onAxQuery(d.optStringOrNull("query_id"), d.optStringOrNull("app"))
            "error" -> listener.onError(d.optString("code", "error"), d.optString("message", ""))
            "ink.draw" -> listener.onInkDraw(
                d.optString("shape", "rect"), d.optJSONObject("params") ?: JSONObject(),
                d.optStringOrNull("color"), d.optLongOrNull("ttl_ms"),
            )
            else -> {}
        }
    }

    private fun handleBinary(bytes: ByteArray) {
        // Only kind 3 (voice_out, PCM16 24 kHz mono) comes from the brain; spoken
        // replies are played by the app's own TTS, so nothing to do here yet.
        if (bytes.size < Media.HEADER_BYTES) return
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key)

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key)

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key)

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)
}
