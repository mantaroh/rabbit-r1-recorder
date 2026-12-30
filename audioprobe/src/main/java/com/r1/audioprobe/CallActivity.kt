package com.r1.audioprobe

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 通話, on screen.
 *
 * The chat is a thing you read and this is a thing you listen to, which is why
 * they are two screens. Nothing here needs holding down, nothing needs reading
 * to be used, and the things a person can do each have one control: speak to
 * talk, tap to cut in, turn the wheel for volume, the centre key to hang up.
 *
 * Like the interpreter, it exists only while it is the thing on screen. A
 * session billed by the minute that outlives the screen showing it is the kind
 * of thing discovered on an invoice, so leaving ends it — and so does silence,
 * and so does the ceiling, both of which belong to the engine.
 *
 * What is on the other end is a [CallEngine], and there are two: a live OpenAI
 * session that answers at once and knows nothing, and the Hermes agent, which
 * takes a few seconds and has its memory and its tools. Tapping the title swaps
 * between them, and swapping means hanging up and dialling again.
 *
 * The wheel used to do the swapping and now does the volume. Volume is touched
 * on most calls and the other end is changed on few, so the control that is
 * always under a thumb goes to the first. It also takes the sting out of the
 * wheel's habit of falling back one detent on its own: that used to hang up a
 * conversation, and now it is one step of loudness.
 */
class CallActivity : Activity() {

    private companion object {
        const val ORANGE = 0xFFFE5000.toInt()
        const val INK = 0xFFF2F2F2.toInt()
        const val DIM = 0xFF8A8A8A.toInt()

        /** How much of a reply stays on screen. It is a caption, not a transcript. */
        const val SAID_CHARS = 200

        /** How long the last state stays up before the screen closes itself. */
        const val CLOSE_AFTER_MS = 2_500L

        /**
         * The same, after a failure. Longer, because the remembered engine may
         * be the one that is down — and then the only way to reach the other is
         * the wheel, on this screen, before it closes.
         */
        const val CLOSE_AFTER_FAILURE_MS = 8_000L

        const val MODE_REALTIME = "realtime"
        const val MODE_HERMES = "hermes"

        /** How long the volume stays on screen after the wheel stops. */
        const val METER_MS = 1_500L
    }

    private lateinit var meter: TextView
    private var volume = 10
    private var maxVolume = 15
    private val hideMeter = Runnable { meter.text = "" }

    private lateinit var title: TextView

    private lateinit var status: TextView
    private lateinit var said: TextView
    private lateinit var heard: TextView

    private var engine: CallEngine? = null
    private var mode = MODE_REALTIME

    /**
     * Bumped for every engine started. A stopped engine still reports that it
     * has closed, and without this the report from the one just replaced would
     * close the screen on the one replacing it.
     */
    private var generation = 0
    private val close = Runnable { if (!isFinishing) finish() }
    private val saidText = StringBuilder()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var metrics: Metrics

    /**
     * Whether this screen started the capture service, and so should stop it.
     *
     * The call hears through the recorder's own stream — see
     * [RecorderService.audioTap] — so the service has to be up. If it was not,
     * it is started with the archive off and put back the way it was found:
     * somebody who had stopped recording did not ask for it to resume because
     * they made a call.
     */
    private var startedRecorder = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        metrics = Metrics(this)

        // Held for the call, on battery as well as on mains, for the reason the
        // interpreter gives: nobody touches the device while talking to it, so
        // the system timeout fires, the screen sleeps, and the call goes with it.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(buildUi())
        val saved = UploadSettings(this)
        mode = if (saved.callMode == MODE_HERMES) MODE_HERMES else MODE_REALTIME
        maxVolume = getSystemService(android.media.AudioManager::class.java)
            ?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            ?.takeIf { it > 0 } ?: 15
        volume = saved.callVolume.coerceIn(1, maxVolume)
        begin()
    }

    override fun onPause() {
        end()
        super.onPause()
        if (!isFinishing) finish()
    }

    private fun begin() {
        // The arrows are the only sign that the title is a control.
        title.text = if (mode == MODE_HERMES) "通話 · Hermes ⇄" else "通話 · Realtime ⇄"
        saidText.setLength(0)
        said.text = ""
        heard.text = ""

        val settings = UploadSettings(this)
        val hermes = com.r1.hermes.Settings(this)
        val missing = when {
            mode == MODE_REALTIME && !settings.isConfigured -> "送信先が未設定です"
            mode == MODE_HERMES && !hermes.isConfigured -> "Hermes が未設定です"
            else -> null
        }
        if (missing != null) {
            show(missing)
            closeSoon(CLOSE_AFTER_FAILURE_MS)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            show("マイクの許可がありません")
            Recorder.ensurePermissions(this)
            closeSoon(CLOSE_AFTER_FAILURE_MS)
            return
        }

        if (!RecorderService.running) {
            Recorder.start(this, writeAudio = false)
            startedRecorder = true
        }
        RecorderService.callActive = true

        generation += 1
        val mine = generation
        val onState: (CallEngine.State, String?) -> Unit = { state, detail ->
            main.post { if (mine == generation) render(state, detail) }
        }
        val onLine: (CallEngine.Line) -> Unit = { line ->
            main.post { if (mine == generation) caption(line) }
        }

        metrics.write("call", mapOf("state" to "start", "engine" to mode))
        engine = if (mode == MODE_HERMES) {
            HermesCall(
                context = this,
                settings = hermes,
                // Both on the Hermes host today. Either can be swapped for
                // something else that fits the interface; see HermesSpeech.kt.
                stt = HermesStt(hermes),
                tts = HermesTts(hermes),
                onState = onState,
                onLine = onLine,
                volume = volume,
            )
        } else {
            RealtimeCall(
                context = this,
                settings = settings,
                onState = onState,
                onLine = onLine,
                volume = volume,
                // Somebody for the live session to ask, when there is a Hermes
                // to ask. Without one it is the conversation it always was.
                hermes = if (hermes.isConfigured) HermesAsk(this, hermes) else null,
            )
        }.also { it.start() }
    }

    /** Hangs up, without touching what the call borrowed from the recorder. */
    private fun hangUp() {
        val live = engine ?: return
        engine = null
        generation += 1
        live.stop()
        metrics.write("call", mapOf("state" to "end", "engine" to mode, "seconds" to live.seconds))
    }

    private fun end() {
        hangUp()
        main.removeCallbacks(close)
        main.removeCallbacks(hideMeter)
        RecorderService.callActive = false

        if (startedRecorder) {
            startedRecorder = false
            Recorder.stop(this)
        }
    }

    // --------------------------------------------------------------- view ---

    private fun buildUi(): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(12), dp(16), dp(10))
        }

        title = TextView(this).apply {
            text = "通話"
            setTextColor(ORANGE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
            // The whole row, not just the words: it is the only thing on this
            // screen that has to be aimed at.
            setPadding(0, dp(2), 0, dp(6))
            setOnClickListener { swap() }
            // Clickable makes a view focusable, and a focused view takes the
            // centre key before the Activity sees it — which would turn "hang
            // up" into "call the other one". Touch only.
            isFocusable = false
        }
        // Large, because it is the one line that answers "may I speak now".
        status = TextView(this).apply {
            setTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(2))
        }
        // Empty except for a moment after the wheel turns. It keeps its line
        // either way, so the caption below does not jump when it appears.
        meter = TextView(this).apply {
            setTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, 0, 0, dp(6))
            maxLines = 1
        }
        said = TextView(this).apply {
            setTextColor(INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(3).toFloat(), 1f)
            maxLines = 6
            ellipsize = android.text.TextUtils.TruncateAt.START
        }
        // Dimmer, and below: a check that the room was heard correctly.
        heard = TextView(this).apply {
            setTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(8), 0, 0)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.START
        }

        column.addView(title, wide())
        column.addView(status, wide())
        column.addView(meter, wide())
        column.addView(said, wide())
        column.addView(heard, wide())
        column.addView(TextView(this).apply {
            text = "タップで割り込み\nホイールで音量\n中央キーで終了"
            setTextColor(DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }, wide())
        return column
    }

    private fun render(state: CallEngine.State, detail: String?) {
        show(
            when (state) {
                CallEngine.State.CONNECTING -> "接続中…"
                CallEngine.State.LISTENING -> "聞いています"
                CallEngine.State.THINKING -> "考え中…"
                CallEngine.State.CONSULTING -> "Hermes に確認中…"
                CallEngine.State.SPEAKING -> "話しています"
                CallEngine.State.CLOSED -> "終了"
                CallEngine.State.FAILED -> detail ?: "接続できません"
            },
            // Lit only when the microphone is open: the colour is the answer to
            // whether speaking now will be heard.
            lit = state == CallEngine.State.LISTENING,
        )

        if (state == CallEngine.State.FAILED) {
            metrics.write("call", mapOf("state" to "failed", "detail" to detail))
        }
        when (state) {
            CallEngine.State.CLOSED -> closeSoon(CLOSE_AFTER_MS)
            CallEngine.State.FAILED -> closeSoon(CLOSE_AFTER_FAILURE_MS)
            else -> Unit
        }
    }

    private fun show(text: String, lit: Boolean = false) {
        status.text = text
        status.setTextColor(if (lit) ORANGE else DIM)
    }

    private fun caption(line: CallEngine.Line) {
        when (line) {
            is CallEngine.ReplyStarted -> {
                saidText.setLength(0)
                said.text = ""
            }

            is CallEngine.Said -> {
                saidText.append(line.text)
                if (saidText.length > SAID_CHARS) saidText.delete(0, saidText.length - SAID_CHARS)
                said.text = saidText.toString()
            }

            is CallEngine.Heard -> heard.text = line.text
        }
    }

    /**
     * Leaves the last word on screen long enough to be read, then closes.
     *
     * A finished call left lit on a desk is a screen that looks as though it is
     * still listening.
     */
    private fun closeSoon(afterMs: Long) {
        main.removeCallbacks(close)
        main.postDelayed(close, afterMs)
    }

    /**
     * One turn of the wheel: one step of volume, up or down.
     *
     * Stops at 1 rather than at silence, and at whatever the platform calls
     * full. The level is saved as it changes, so the next call — to either end
     * — starts where this one was left. It is shown for a moment and then
     * taken away again: a number nobody is changing is not worth a line.
     */
    private fun turn(by: Int) {
        val next = (volume + by).coerceIn(1, maxVolume)
        if (next != volume) {
            volume = next
            UploadSettings(this).callVolume = next
            engine?.setVolume(next)
            metrics.write("call", mapOf("state" to "volume", "level" to next))
        }
        meter.text = "音量 " + "▮".repeat(volume) + "▯".repeat(maxVolume - volume)
        main.removeCallbacks(hideMeter)
        main.postDelayed(hideMeter, METER_MS)
    }

    /**
     * A tap on the title: hang up, and call the other one.
     *
     * A new call rather than a change in place, because the two have nothing
     * in common past the screen — a different socket, a different host, a
     * different idea of whose turn it is. The choice is remembered, and it is
     * remembered at the moment it is made rather than once the call connects:
     * somebody who turns to an engine that is down and turns back should land
     * where they turned back to.
     */
    private fun swap() {
        main.removeCallbacks(close)
        hangUp()
        mode = if (mode == MODE_HERMES) MODE_REALTIME else MODE_HERMES
        UploadSettings(this).callMode = mode
        show("接続中…")
        begin()
    }

    // -------------------------------------------------------------- input ---

    /**
     * A tap cuts in. Anywhere but the title, which takes its own taps before
     * they get here: nobody aims at a 240 dp panel mid-sentence.
     */
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (event?.action == MotionEvent.ACTION_DOWN) {
            engine?.interrupt()
            return true
        }
        return super.onTouchEvent(event)
    }

    /**
     * The centre key hangs up, and the wheel is the volume: up is louder.
     *
     * The side button is left alone. It belongs to the launcher and to
     * KeyService before it belongs to any window, and a call that ended every
     * time the device was picked up by its edge would not be used twice.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
            finish()
            true
        }

        KeyEvent.KEYCODE_DPAD_UP -> { turn(1); true }
        KeyEvent.KEYCODE_DPAD_DOWN -> { turn(-1); true }

        else -> super.onKeyDown(keyCode, event)
    }

    private fun wide() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
