package com.r1.audioprobe

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.r1.hermes.HermesClient
import com.r1.hermes.Settings
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通話, with the Hermes agent on the other end.
 *
 * The other engine talks to a model that hears and speaks. This one talks to an
 * agent that reads and writes, so every turn goes through text twice:
 *
 *     listen ─▶ find the end of the sentence ─▶ transcribe ─▶ prompt.submit
 *        ▲                                                        │
 *        └── speaker falls silent ◀── speak ◀── message.delta ◀───┘
 *
 * That costs seconds — measured on 2026-12-28, the agent's first sentence alone
 * arrived 4.2 s after a short prompt — and it buys the thing the live session
 * cannot offer: this is Hermes, with its memory and its tools, and the
 * conversation is a session that can be opened in the chat afterwards and read.
 *
 * The device finds the ends of sentences itself here, with [Vad]. The
 * interpreter was told off for doing exactly that, and rightly: a live model
 * reads the pauses for itself and a local gate took them away. Nothing reads
 * them for a file upload. Somebody has to decide the recording is over, and
 * the only one listening is this device.
 *
 * Half duplex, for the reason [RealtimeCall] gives, and more so: while a reply
 * is being awaited or spoken the microphone is not consulted at all, so a
 * second question cannot be queued behind the first by accident.
 */
class HermesCall(
    private val context: Context,
    private val settings: Settings,
    private val stt: SpeechToText,
    private val tts: TextToSpeech,
    private val onState: (CallEngine.State, String?) -> Unit,
    private val onLine: (CallEngine.Line) -> Unit,
    /** The volume to start at; see [CallEngine.setVolume]. */
    volume: Int,
) : CallEngine {

    companion object {
        private const val TAG = "R1AudioProbe"

        /** Same tail as the other engine, for the same reason. */
        private const val ECHO_TAIL_MS = 600L

        /**
         * How long a pause has to be before it is the end of the sentence.
         *
         * The recorder's own detector waits two seconds, which is right for
         * cutting an archive into utterances and far too long between turns of
         * a conversation. This is a guess at the other end of the trade: short
         * enough not to feel like the device has stopped paying attention, long
         * enough to survive somebody drawing breath. It is the number most
         * likely to need changing once this has been used.
         */
        private const val END_OF_SPEECH_MS = 900L

        /** Kept from before the detector fired, so the first syllable is not lost. */
        private const val PRE_ROLL_SAMPLES = Realtime.WIRE_RATE / 2

        /** A runaway recording is cut here and sent as it is. */
        private const val MAX_UTTERANCE_SAMPLES = Realtime.WIRE_RATE * 30

        /**
         * Shorter than this and it was a click, a cough or a cup put down.
         * Not sent: each one would cost a round trip to be told it was silence.
         */
        private const val MIN_UTTERANCE_SAMPLES = Realtime.WIRE_RATE * 4 / 10

        /** Silence from both sides for this long, and the call is over. */
        private const val IDLE_MS = 60_000L

        /** The ceiling. The same size as the other engine's. */
        private const val MAX_MS = 15 * 60_000L

        private const val TICK_MS = 250L

        /**
         * Rides in front of the first thing said, once.
         *
         * The agent writes for a terminal by default — the reply that prompted
         * this was seven thousand characters of markdown — and nothing in the
         * protocol says the answer is going to be read aloud. So it is told, in
         * the one place it is certain to read.
         */
        private const val VOICE_NOTE =
            "（これは音声通話です。あなたの返事は読み上げられます。" +
                "短い話し言葉で答えてください。箇条書き、記号、見出し、URL は使わないでください。）\n"

        private const val NEEDS_APPROVAL =
            "承認が必要な操作なので、通話では実行しません。チャットの画面で続けてください。"
        private const val NEEDS_TYPING =
            "入力が必要な操作なので、通話では続けられません。チャットの画面で続けてください。"
    }

    /** Finer than the screen's states: transcribing and thinking look the same from outside. */
    private enum class Phase { CONNECTING, LISTENING, TRANSCRIBING, THINKING, SPEAKING, OVER }

    private val main = Handler(Looper.getMainLooper())
    private val client = HermesClient(settings, context)
    private val speaker = Speaker(context, volume)
    private val running = AtomicBoolean(false)

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "call-stt").apply { isDaemon = true }
    }

    @Volatile private var phase = Phase.OVER
    private var reported = CallEngine.State.CLOSED

    private var startedAt = 0L
    private var lastVoiceAt = 0L
    private var sessionId: String? = null
    private var noted = false

    // One reply at a time. All of this is touched on the main thread only.
    private var utterance: TextToSpeech.Utterance? = null
    private var replyDone = false
    private var speechDone = false
    private var fedAny = false

    /** Bumped whenever a reply is abandoned, so its late events are not acted on. */
    private var turn = 0

    /** A question the agent is waiting on; the next thing heard answers it. */
    private var clarifyId: String? = null

    // Capture thread only.
    private val vad = Vad(hangoverMs = END_OF_SPEECH_MS)
    private val preRoll = ShortArray(PRE_ROLL_SAMPLES)
    private var preRollAt = 0
    private var preRollFilled = 0
    private var take = ShortArray(Realtime.WIRE_RATE * 4)
    private var taken = 0
    private var taking = false
    private var mono = ShortArray(4096)

    override val seconds: Int get() =
        if (startedAt == 0L) 0 else ((System.currentTimeMillis() - startedAt) / 1000).toInt()

    // ---------------------------------------------------------- lifecycle ---

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        startedAt = System.currentTimeMillis()
        lastVoiceAt = startedAt
        enter(Phase.CONNECTING)

        client.setListener(object : HermesClient.Listener {
            override fun onState(state: HermesClient.State, detail: String?) {
                when (state) {
                    HermesClient.State.FAILED -> fail(detail ?: "Hermes につながりません")
                    // Dropped mid-call. Whatever was being said is over; the
                    // client is already trying again and onReady picks it up.
                    HermesClient.State.RECONNECTING -> {
                        abandonReply(tellServer = false)
                        enter(Phase.CONNECTING)
                    }
                    else -> Unit
                }
            }

            override fun onReady(payload: JSONObject) = openSession()

            override fun onEvent(type: String, payload: JSONObject) = handle(type, payload)

            override fun onLog(line: String) = Unit
        })
        client.connect()
        main.postDelayed(tick, TICK_MS)
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        release()
        report(CallEngine.State.CLOSED, null)
    }

    private fun fail(why: String) {
        if (!running.compareAndSet(true, false)) return
        release()
        report(CallEngine.State.FAILED, settings.mask(why))
    }

    private fun release() {
        phase = Phase.OVER
        main.removeCallbacks(tick)
        RecorderService.audioTap = null
        utterance?.stop()
        utterance = null
        speaker.stop()
        client.setListener(null)
        client.disconnect()
        runCatching { worker.shutdown() }
    }

    /**
     * A new session per call, and the same one again after a dropped socket.
     *
     * New, so that a call is one thing in the session list afterwards rather
     * than a continuation of whatever the chat was last doing.
     */
    private fun openSession() {
        if (!running.get()) return
        val existing = sessionId
        if (existing == null) {
            attach("session.create", JSONObject().put("cols", Settings.COLS).put("profile", settings.profile), null)
        } else {
            // activate first: a live session not yet written down answers only
            // to it. The chat does the same, for the reason PROTOCOL.md gives.
            attach(
                "session.activate",
                JSONObject().put("session_id", existing).put("omit_messages", true),
                JSONObject().put("session_id", existing).put("cols", Settings.COLS)
                    .put("profile", settings.profile).put("omit_messages", true),
            )
        }
    }

    private fun attach(method: String, params: JSONObject, resumeParams: JSONObject?) {
        client.call(method, params) { result, error ->
            if (!running.get()) return@call
            if (error != null || result == null) {
                if (resumeParams != null) {
                    attach("session.resume", resumeParams, null)
                } else {
                    fail("$method: ${error ?: "no result"}")
                }
                return@call
            }
            sessionId = result.optString("session_id").ifEmpty { sessionId }
            if (sessionId == null) {
                fail("$method: no session")
                return@call
            }
            if (!speakerStarted) {
                speakerStarted = true
                speaker.start()
            }
            RecorderService.audioTap = { buffer, count -> feed(buffer, count) }
            lastVoiceAt = System.currentTimeMillis()
            enter(Phase.LISTENING)
        }
    }

    /** The speaker is claimed once per call, not once per reconnect. */
    private var speakerStarted = false

    // -------------------------------------------------------------- listen ---

    /**
     * Called on the capture thread with interleaved 48 kHz stereo.
     *
     * Brought down to 24 kHz mono the way [Downmix] does it — four samples to
     * one, which is both channels and an exact 2:1 — because that is plenty for
     * a transcriber and a quarter of the upload.
     */
    private fun feed(buffer: ShortArray, count: Int) {
        if (phase != Phase.LISTENING || speaker.speaking(ECHO_TAIL_MS)) {
            // Whatever was half-heard belongs to a moment that has passed.
            taking = false
            taken = 0
            return
        }

        val frames = count / 4
        if (mono.size < frames) mono = ShortArray(frames)
        for (i in 0 until frames) {
            val at = i * 4
            mono[i] = ((buffer[at] + buffer[at + 1] + buffer[at + 2] + buffer[at + 3]) / 4).toShort()
        }

        val now = System.currentTimeMillis()
        val ended = vad.accept(mono, frames, now)

        if (vad.isSpeaking && !taking) {
            taking = true
            taken = 0
            appendPreRoll()
        }
        if (taking) append(mono, frames) else remember(mono, frames)

        if (taking && (ended || taken >= MAX_UTTERANCE_SAMPLES)) {
            taking = false
            val samples = take.copyOf(taken)
            taken = 0
            if (samples.size >= MIN_UTTERANCE_SAMPLES) {
                phase = Phase.TRANSCRIBING
                main.post { heard(samples) }
            }
        }
    }

    private fun remember(samples: ShortArray, count: Int) {
        for (i in 0 until count) {
            preRoll[preRollAt] = samples[i]
            preRollAt = (preRollAt + 1) % preRoll.size
        }
        preRollFilled = minOf(preRoll.size, preRollFilled + count)
    }

    private fun appendPreRoll() {
        val start = (preRollAt - preRollFilled + preRoll.size) % preRoll.size
        ensure(preRollFilled)
        for (i in 0 until preRollFilled) take[taken++] = preRoll[(start + i) % preRoll.size]
        preRollFilled = 0
    }

    private fun append(samples: ShortArray, count: Int) {
        val room = minOf(count, MAX_UTTERANCE_SAMPLES - taken)
        if (room <= 0) return
        ensure(room)
        System.arraycopy(samples, 0, take, taken, room)
        taken += room
    }

    private fun ensure(more: Int) {
        if (taken + more > take.size) take = take.copyOf(maxOf(take.size * 2, taken + more))
    }

    /** Main thread: a sentence has been recorded and is about to become text. */
    private fun heard(samples: ShortArray) {
        if (!running.get()) return
        enter(Phase.TRANSCRIBING)
        lastVoiceAt = System.currentTimeMillis()
        val mine = turn

        runCatching {
            worker.execute {
                val outcome = runCatching { stt.transcribe(samples.toWav(samples.size, Realtime.WIRE_RATE)) }
                main.post {
                    if (!running.get() || mine != turn || phase != Phase.TRANSCRIBING) return@post
                    val text = outcome.getOrNull()
                    when {
                        outcome.isFailure -> {
                            // The call cannot go on without ears, and a screen
                            // that went back to "listening" would be lying.
                            fail("文字起こし: " + (outcome.exceptionOrNull()?.message ?: "失敗"))
                        }
                        text.isNullOrEmpty() -> enter(Phase.LISTENING)
                        else -> say(text)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- turn ---

    private fun say(text: String) {
        val sid = sessionId ?: return
        onLine(CallEngine.Heard(text))
        onLine(CallEngine.ReplyStarted)

        turn += 1
        val mine = turn
        replyDone = false
        speechDone = false
        fedAny = false
        utterance = tts.begin(object : TextToSpeech.Sink {
            override fun onAudio(pcm: ByteArray) {
                speaker.play(pcm)
            }

            override fun onDone(problem: String?) {
                main.post {
                    if (mine != turn) return@post
                    if (problem != null) Log.w(TAG, "call: reply not fully spoken — $problem")
                    speechDone = true
                }
            }
        })
        enter(Phase.THINKING)

        val pending = clarifyId
        if (pending != null) {
            clarifyId = null
            client.call(
                "clarify.respond",
                JSONObject().put("request_id", pending).put("answer", text),
            ) { _, error -> if (error != null && mine == turn) fail("clarify.respond: $error") }
            return
        }

        val body = if (noted) text else VOICE_NOTE + text
        noted = true
        client.call(
            "prompt.submit",
            JSONObject().put("session_id", sid).put("text", body),
        ) { _, error -> if (error != null && mine == turn) fail("prompt.submit: $error") }
    }

    private fun handle(type: String, payload: JSONObject) {
        if (!running.get()) return
        // Only while a reply is open. Anything else is the tail of one that
        // was interrupted, or the session saying something nobody asked for.
        if (phase != Phase.THINKING && phase != Phase.SPEAKING) return

        when (type) {
            "message.delta" -> speak(payload.optString("text"))

            "message.complete" -> {
                // A reply that never streamed still has to be heard.
                if (!fedAny) speak(payload.optString("text"))
                utterance?.finish()
                replyDone = true
            }

            // Nothing can be approved by voice — the choice is between a
            // command being run and not, and mishearing "no" is not a risk
            // worth a hands-free screen. Refused, and said so.
            "approval.request" -> {
                sessionId?.let { sid ->
                    client.call(
                        "approval.respond",
                        JSONObject().put("session_id", sid).put("choice", "deny"),
                    ) { _, _ -> }
                }
                speak(NEEDS_APPROVAL)
            }

            // A question back. It is read out, and whatever is said next is
            // the answer rather than a new prompt.
            "clarify.request" -> {
                clarifyId = payload.optString("request_id").ifEmpty { null }
                speak(payload.optString("question"))
                utterance?.finish()
                replyDone = clarifyId != null
            }

            // A password or a secret. Not something to say aloud into a room
            // that is being recorded.
            "sudo.request", "secret.request" -> {
                sessionId?.let { sid ->
                    client.call("session.interrupt", JSONObject().put("session_id", sid)) { _, _ -> }
                }
                speak(NEEDS_TYPING)
                utterance?.finish()
                replyDone = true
            }

            "error" -> Log.w(TAG, "call: hermes error — " + settings.mask(payload.optString("text")))
        }
    }

    private fun speak(text: String) {
        if (text.isEmpty()) return
        fedAny = true
        onLine(CallEngine.Said(text))
        utterance?.feed(text)
    }

    override fun setVolume(level: Int) = speaker.setLevel(level)

    override fun interrupt() {
        if (!running.get()) return
        if (phase != Phase.THINKING && phase != Phase.SPEAKING) return
        abandonReply(tellServer = !replyDone)
        lastVoiceAt = System.currentTimeMillis()
        enter(Phase.LISTENING)
    }

    private fun abandonReply(tellServer: Boolean) {
        turn += 1
        utterance?.stop()
        utterance = null
        speaker.flush()
        clarifyId = null
        if (tellServer) {
            sessionId?.let { sid ->
                // One call: it also denies what is outstanding and clears the queue.
                client.call("session.interrupt", JSONObject().put("session_id", sid)) { _, _ -> }
            }
        }
    }

    // --------------------------------------------------------------- clock ---

    /**
     * Notices the things nothing announces: the speaker falling silent, and
     * nobody being there.
     */
    private val tick = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val now = System.currentTimeMillis()

            if (now - startedAt > MAX_MS) {
                stop()
                return
            }

            when (phase) {
                Phase.THINKING, Phase.SPEAKING -> {
                    lastVoiceAt = now
                    when {
                        speaker.speaking() -> enter(Phase.SPEAKING)
                        // Written, spoken, and the last of it has played.
                        replyDone && speechDone -> {
                            utterance = null
                            enter(Phase.LISTENING)
                        }
                        // Between sentences, or a tool is running.
                        else -> enter(Phase.THINKING)
                    }
                }

                Phase.LISTENING -> {
                    if (vad.isSpeaking) lastVoiceAt = now
                    if (now - lastVoiceAt > IDLE_MS) {
                        Log.i(TAG, "call: nobody has spoken for ${IDLE_MS / 1000}s, ending")
                        stop()
                        return
                    }
                }

                else -> Unit
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    private fun enter(next: Phase) {
        phase = next
        report(
            when (next) {
                Phase.CONNECTING -> CallEngine.State.CONNECTING
                Phase.LISTENING -> CallEngine.State.LISTENING
                Phase.TRANSCRIBING, Phase.THINKING -> CallEngine.State.THINKING
                Phase.SPEAKING -> CallEngine.State.SPEAKING
                Phase.OVER -> CallEngine.State.CLOSED
            },
            null,
        )
    }

    private fun report(next: CallEngine.State, detail: String?) {
        if (reported == next) return
        reported = next
        onState(next, detail)
    }
}
