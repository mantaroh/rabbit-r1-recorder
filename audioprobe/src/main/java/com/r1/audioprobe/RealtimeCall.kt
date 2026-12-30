package com.r1.audioprobe

import android.content.Context
import android.util.Base64
import android.util.Log
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.internal.EMPTY_REQUEST
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通話, with a live OpenAI session on the other end.
 *
 * The same plumbing as [NudgeSession] and most of the same lessons, with the
 * one thing that made 声かけ what it is taken out: nothing here decides the
 * conversation is over because enough has been said. A person started this from
 * the menu and a person ends it. What is left to bound it is the pair of limits
 * that do not depend on anybody behaving — a stretch of silence, and a ceiling —
 * both of which the Worker sends down with the key.
 *
 * Kept as its own class rather than folded into [NudgeSession]. That file was
 * got right one measured failure at a time, on a device, and the rules it
 * enforces (three exchanges, a farewell, a report of whether anybody answered)
 * are the feature. Parameterising them away would leave a class that was
 * neither thing.
 *
 * **Half duplex, so a voice cannot interrupt.** The microphone hears the
 * speaker, and a session that hears itself answers itself — see
 * [NudgeSession]'s ECHO_TAIL_MS for the day that was found out. While this
 * device is talking, silence goes up instead of the room. The way to cut in is
 * [interrupt], which the screen wires to a tap.
 */
class RealtimeCall(
    private val context: Context,
    private val settings: UploadSettings,
    private val onState: (CallEngine.State, String?) -> Unit,
    private val onLine: (CallEngine.Line) -> Unit,
    /** The volume to start at; see [CallEngine.setVolume]. */
    volume: Int,
    /**
     * Somebody to ask when the conversation needs a fact, or null for a session
     * that can only talk. See [consult].
     */
    private val hermes: HermesAsk? = null,
) : CallEngine {

    companion object {
        private const val TAG = "R1AudioProbe"

        /**
         * The tool's name, as the Worker declares it (`ASK_HERMES` in talk.ts).
         * The two have to agree: a call under a name this does not recognise is
         * turned down, and the session says it could not find out.
         */
        private const val ASK_HERMES = "ask_hermes"

        /** Same tail as 声かけ, for the same reason. */
        private const val ECHO_TAIL_MS = 600L

        /** Used when the Worker's reply does not carry the bounds. */
        private const val FALLBACK_MAX_SECONDS = 15 * 60
        private const val FALLBACK_IDLE_SECONDS = 60

        /**
         * How long a reply may be awaited before the screen stops saying so.
         *
         * A pause the far side took for the end of a sentence does not always
         * produce a reply — a cough is a sound and not a question. Without this
         * the screen would sit on "thinking" until somebody spoke again.
         */
        private const val REPLY_WAIT_MS = 15_000L

        private const val TICK_MS = 250L

        /** How long the Worker has to hand over a key. */
        private const val MINT_TIMEOUT_SECONDS = 20L

        /**
         * The first thing asked of the model: say hello, briefly.
         *
         * A call that connects in silence looks exactly like one that failed
         * to. The greeting is how somebody not looking at the screen knows it
         * is their turn.
         */
        private const val GREETING = "短くひとこと挨拶して、相手が話すのを待ってください。"
    }

    private val http = Realtime.http()
    private val speaker = Speaker(context, volume)
    private val running = AtomicBoolean(false)
    @Volatile private var socket: WebSocket? = null

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "call-send").apply { isDaemon = true }
    }
    private val clock: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "call-clock").apply { isDaemon = true }
    }

    private val downmix = Downmix { chunk -> worker.execute { send(chunk) } }
    private val seen = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile private var state = CallEngine.State.CLOSED
    @Volatile private var muted = false
    @Volatile private var startedAt = 0L
    @Volatile private var idleMs = FALLBACK_IDLE_SECONDS * 1000L

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** Whether the Worker put the tool on this session; see [openSocket]. */
    @Volatile private var toolGranted = false

    /** True while Hermes is working on a question; see [consult]. */
    @Volatile private var asking = false

    /** The call being answered, so a late result for an old one is dropped. */
    @Volatile private var askId: String? = null

    /** Set once the far side has confirmed the session; see the "error" case. */
    @Volatile private var live = false

    /** Which dial this is. Bumped by [refused]; older sockets are ignored. */
    @Volatile private var attempt = 0

    /** Whether the one second chance has been used; see [refused]. */
    @Volatile private var retried = false

    /** Whether the speaker and the timers have been started for this call. */
    @Volatile private var opened = false

    /** True between speech_started and speech_stopped: somebody is mid-sentence. */
    @Volatile private var personSpeaking = false

    /** True between response.created and response.done. */
    @Volatile private var replying = false

    /** When a reply started being awaited, or 0 when none is. */
    @Volatile private var awaitingSince = 0L

    /** The last moment either side was heard, which is what silence is measured from. */
    @Volatile private var lastVoiceAt = 0L

    /**
     * Set by [interrupt], cleared when the next reply begins.
     *
     * Cancelling a reply does not un-send the part of it already on the wire,
     * and these models send far ahead of what is playing. Whatever arrives for
     * the reply that was cut off has to be thrown away rather than played.
     */
    @Volatile private var dropAudio = false

    /** What this device has just said, for [looksLikeEcho]. */
    private val saidRecently = StringBuilder()

    override val seconds: Int get() =
        if (startedAt == 0L) 0 else ((System.currentTimeMillis() - startedAt) / 1000).toInt()

    // ---------------------------------------------------------- lifecycle ---

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        startedAt = System.currentTimeMillis()
        lastVoiceAt = startedAt
        move(CallEngine.State.CONNECTING)
        connect()
    }

    /** Asks the Worker for a key and dials with it. Once, or once more; see [refused]. */
    private fun connect() {
        runCatching {
            worker.execute {
                val session = runCatching { mint() }.getOrElse { Minted(null, "ネットワークに届きません") }
                val json = session.json
                if (json == null) {
                    fail(session.why)
                    return@execute
                }
                if (!running.get()) return@execute
                openSocket(json)
            }
        }
    }

    /**
     * OpenAI turned the call away before it began.
     *
     * Tried again, once, with a new key. The one time this was seen on the
     * device — "Invalid realtime token", for a key minted a second earlier —
     * the very next call went through, which is what a fault in one key rather
     * than in the account looks like. A second refusal is not that, and is
     * shown.
     *
     * Only this. A Worker that will not mint, a network that is not there and
     * a session that fails once it is running are all reported as they were:
     * none of them is improved by asking again, and the last of them would
     * mean a conversation restarting itself halfway through.
     */
    private fun refused(why: String) {
        if (retried || !running.get()) {
            fail(why)
            return
        }
        retried = true
        Log.i(TAG, "call: refused before the session began ($why), trying once more")

        // The attempt number is what the old socket's callbacks check, so
        // whatever it still has to say after this is ignored.
        attempt += 1
        val old = socket
        socket = null
        runCatching { old?.cancel() }
        RecorderService.audioTap = null
        refresh()
        connect()
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { socket?.close(1000, "done") }
        socket = null
        release()
        move(CallEngine.State.CLOSED)
    }

    private fun fail(why: String?) {
        if (!running.compareAndSet(true, false)) return
        runCatching { socket?.cancel() }
        socket = null
        release()
        move(CallEngine.State.FAILED, why)
    }

    private fun release() {
        asking = false
        askId = null
        main.post { hermes?.close() }
        RecorderService.audioTap = null
        speaker.stop()
        runCatching { clock.shutdownNow() }
        runCatching { worker.shutdown() }
    }

    private class Minted(val json: JSONObject?, val why: String?)

    /** The Worker mints the credential; this device never sees the API key. */
    private fun mint(): Minted {
        val request = Request.Builder()
            // Asked for only when there is something here to answer the tool
            // with. A session given a tool nobody answers goes silent on its
            // first call to it.
            .url(settings.baseUrl + "/v1/talk/session" + if (hermes != null) "?tools=hermes" else "")
            .post(EMPTY_REQUEST)
            .apply {
                addHeader("Authorization", "Bearer " + settings.bearer)
                if (settings.accessClientId.isNotEmpty()) {
                    addHeader("CF-Access-Client-Id", settings.accessClientId)
                    addHeader("CF-Access-Client-Secret", settings.accessClientSecret)
                }
            }
            .build()

        // [Realtime.http] never times out a read, which is right for the
        // socket and wrong here: a Worker that accepted the connection and
        // then said nothing would leave the screen on "connecting" for good.
        val bounded = http.newBuilder()
            .readTimeout(MINT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()

        bounded.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                Log.w(TAG, "call mint failed ${response.code}: ${body.take(200)}")
                // The number, because it is the difference between a Worker
                // that has not been deployed with this route (403 or 404), one
                // without its key (500) and OpenAI saying no (502).
                return Minted(null, "鍵を発行できません (${response.code})")
            }
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (json == null ||
                json.optString("client_secret").isEmpty() ||
                json.optString("url").isEmpty()
            ) {
                return Minted(null, "鍵の応答が読めません")
            }
            return Minted(json, null)
        }
    }

    private fun openSocket(session: JSONObject) {
        val maxSeconds = session.optInt("max_seconds", FALLBACK_MAX_SECONDS)
            .takeIf { it > 0 } ?: FALLBACK_MAX_SECONDS
        idleMs = (session.optInt("idle_seconds", FALLBACK_IDLE_SECONDS)
            .takeIf { it > 0 } ?: FALLBACK_IDLE_SECONDS) * 1000L

        // What the Worker says it granted, not what was asked for: one that
        // predates the tool ignores the request and says nothing about tools.
        toolGranted = hermes != null && (session.optJSONArray("tools")?.let { granted ->
            (0 until granted.length()).any { granted.optString(it) == "hermes" }
        } ?: false)

        val request = Request.Builder()
            .url(session.getString("url"))
            .addHeader("Authorization", "Bearer " + session.getString("client_secret"))
            .build()

        // Checked by every callback below. A reference to the socket would not
        // do: these can fire before the assignment that would hold it returns.
        val mine = attempt

        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (!running.get() || mine != attempt) {
                    ws.close(1000, "done")
                    return
                }
                // Once per call, not once per attempt: starting the speaker
                // again would take the in-call volume for the one to put back.
                if (!opened) {
                    opened = true
                    speaker.start()
                    armTimers(maxSeconds)
                }
                RecorderService.audioTap = { buffer, count -> feed(buffer, count) }
                lastVoiceAt = System.currentTimeMillis()
                awaitingSince = lastVoiceAt
                ws.send(
                    JSONObject().apply {
                        put("type", "response.create")
                        put("response", JSONObject().put("instructions", GREETING))
                    }.toString(),
                )
                refresh()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (mine == attempt) handle(text)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (mine != attempt) return
                Log.w(TAG, "call socket failed", t)
                when {
                    // Refused at the door rather than after it: the same thing
                    // as an error before the session, by another route.
                    response != null && !live -> refused("接続できません (${response.code})")
                    response != null -> fail("接続できません (${response.code})")
                    else -> fail("接続が切れました")
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (mine != attempt) return
                // The far side hung up — the key expired, or the session hit a
                // limit of its own. Not a failure worth a number on screen.
                if (running.compareAndSet(true, false)) {
                    release()
                    move(CallEngine.State.CLOSED)
                }
            }
        })
    }

    // ------------------------------------------------------------- events ---

    private fun handle(text: String) {
        val message = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = message.optString("type")

        when {
            // Audio out. Both the current name and the one before it.
            type.endsWith("audio.delta") -> {
                val delta = message.optString("delta")
                if (delta.isNotEmpty() && !dropAudio) {
                    awaitingSince = 0
                    speaker.play(Base64.decode(delta, Base64.NO_WRAP))
                    refresh()
                }
            }

            type.endsWith("audio_transcript.delta") -> {
                val delta = message.optString("delta")
                if (delta.isNotEmpty() && !dropAudio) {
                    synchronized(saidRecently) {
                        saidRecently.append(delta)
                        if (saidRecently.length > 400) {
                            saidRecently.delete(0, saidRecently.length - 400)
                        }
                    }
                    onLine(CallEngine.Said(delta))
                }
            }

            type.endsWith("input_audio_transcription.completed") -> {
                val heard = message.optString("transcript").trim()
                if (heard.isNotEmpty()) {
                    if (looksLikeEcho(heard)) {
                        Log.i(TAG, "call: heard its own voice, not showing it")
                    } else {
                        onLine(CallEngine.Heard(heard))
                    }
                }
            }

            type.endsWith("input_audio_buffer.speech_started") -> {
                personSpeaking = true
                lastVoiceAt = System.currentTimeMillis()
                refresh()
            }

            type.endsWith("input_audio_buffer.speech_stopped") -> {
                personSpeaking = false
                lastVoiceAt = System.currentTimeMillis()
                awaitingSince = lastVoiceAt
                refresh()
            }

            type == "response.created" -> {
                replying = true
                dropAudio = false
                if (awaitingSince == 0L) awaitingSince = System.currentTimeMillis()
                onLine(CallEngine.ReplyStarted)
                refresh()
            }

            // Generated, not spoken: the speaker may have most of it still to
            // play. Whether the device is talking is the speaker's to say.
            type == "response.done" -> {
                replying = false
                awaitingSince = 0
                consult(message.optJSONObject("response"))
                refresh()
            }

            // The session has said it exists. From here on an error is about
            // one request, not about the call.
            type == "session.created" -> live = true

            type == "error" -> {
                val error = message.optJSONObject("error")
                Log.w(TAG, "call error: $error")
                // Before the session exists, an error is the call being turned
                // away — a key OpenAI will not accept, most often. The socket
                // stays open for a while afterwards and says nothing more, so
                // waiting for it to drop left the screen on "connecting" for
                // twelve seconds before admitting what it already knew. Dealt
                // with at once instead; see [refused].
                //
                // After that, errors are ordinary: cancelling a reply that had
                // already finished is one, and it must not end a conversation.
                if (!live) refused(refusal(error))
            }

            else -> if (seen.add(type)) Log.i(TAG, "call event: $type")
        }
    }

    /**
     * What to show when the session is refused before it starts.
     *
     * The message is OpenAI's own and in English; the first words of it are
     * what tells a bad key from a model that has been renamed, so they are
     * shown rather than replaced with something that reads better and says
     * less. Short, because it shares a line with the state.
     */
    private fun refusal(error: JSONObject?): String {
        val said = error?.optString("message").orEmpty().trim()
        return if (said.isEmpty()) "OpenAI に断られました" else "OpenAI: " + said.take(40)
    }

    /**
     * Whether what the microphone heard is this device's own voice come back.
     *
     * Containment only, and short utterances taken at face value; the reasons
     * are on [NudgeSession]'s copy of this, which is where each of them was
     * learned.
     */
    private fun looksLikeEcho(heard: String): Boolean {
        val mine = synchronized(saidRecently) { saidRecently.toString().filter { it.isLetterOrDigit() } }
        val theirs = heard.filter { it.isLetterOrDigit() }
        if (mine.isEmpty() || theirs.length < 8) return false
        return mine.contains(theirs) || theirs.contains(mine)
    }

    // ------------------------------------------------------------- hermes ---

    /**
     * Looks through a finished reply for a call to `ask_hermes`, and makes it.
     *
     * Read from `response.done` rather than from the events that stream the
     * arguments in: the finished reply lists everything it produced, whole, and
     * the OpenAI reference documents that list (`response.output`, items of
     * type `function_call` carrying `call_id`, `name` and `arguments` as a JSON
     * string). Whatever the model said aloud first — "確認しますね" — is in the
     * same reply and is already on its way to the speaker.
     *
     * Every call found is answered, including the ones turned down. A call
     * left without an output is a session waiting on it.
     */
    private fun consult(response: JSONObject?) {
        if (response == null || response.optString("status") == "cancelled") return
        val output = response.optJSONArray("output") ?: return

        for (i in 0 until output.length()) {
            val item = output.optJSONObject(i) ?: continue
            if (item.optString("type") != "function_call") continue
            val callId = item.optString("call_id")
            if (callId.isEmpty()) continue

            val bridge = hermes
            val question = runCatching { JSONObject(item.optString("arguments")).optString("question") }
                .getOrDefault("").trim()

            when {
                bridge == null || !toolGranted || item.optString("name") != ASK_HERMES ->
                    answer(callId, "この道具は使えません。", speak = !asking)
                asking -> answer(callId, "いまは別の問い合わせの途中です。", speak = false)
                question.isEmpty() -> answer(callId, "質問が空でした。", speak = true)
                else -> {
                    Log.i(TAG, "call: asking hermes (${question.length} chars)")
                    asking = true
                    askId = callId
                    lastVoiceAt = System.currentTimeMillis()
                    // HermesAsk lives on the main thread; this is the socket's.
                    main.post {
                        bridge.ask(question) { result ->
                            if (!running.get() || askId != callId) return@ask
                            Log.i(TAG, "call: hermes answered (${result.length} chars)")
                            asking = false
                            askId = null
                            answer(callId, result, speak = true)
                        }
                    }
                }
            }
        }
    }

    /**
     * Hands a tool's result back, and — when [speak] — asks for it to be said.
     *
     * Two messages, as the OpenAI guide has it: the output is an item added to
     * the conversation (`function_call_output`, matched to the call by
     * `call_id`, its `output` a plain string), and adding it does not by itself
     * make the model respond. `response.create` does.
     */
    private fun answer(callId: String, text: String, speak: Boolean) {
        runCatching {
            socket?.send(
                JSONObject().apply {
                    put("type", "conversation.item.create")
                    put(
                        "item",
                        JSONObject()
                            .put("type", "function_call_output")
                            .put("call_id", callId)
                            .put("output", text),
                    )
                }.toString(),
            )
            if (speak) {
                awaitingSince = System.currentTimeMillis()
                socket?.send(JSONObject().put("type", "response.create").toString())
            }
        }
        refresh()
    }

    // ------------------------------------------------------------ control ---

    override fun setVolume(level: Int) = speaker.setLevel(level)

    override fun interrupt() {
        if (!running.get()) return

        // A tap while Hermes is being asked calls the question off. The call
        // is still answered — with the fact that nobody waited — and nothing
        // is said about it: the person tapped because they had something to
        // say, and the microphone is the thing to give them.
        val pending = askId
        if (asking && pending != null) {
            asking = false
            askId = null
            main.post { hermes?.cancel() }
            answer(pending, HermesAsk.CANCELLED, speak = false)
            lastVoiceAt = System.currentTimeMillis()
            refresh()
            return
        }

        if (!replying && !speaker.speaking()) return

        dropAudio = true
        if (replying) {
            runCatching { socket?.send(JSONObject().put("type", "response.cancel").toString()) }
        }
        speaker.flush()
        awaitingSince = 0
        lastVoiceAt = System.currentTimeMillis()
        refresh()
    }

    private fun armTimers(maxSeconds: Int) {
        runCatching {
            // The ceiling. Nothing is said about it: at the limit the thing to
            // do is stop.
            clock.schedule({ stop() }, maxSeconds.toLong(), TimeUnit.SECONDS)
            clock.scheduleWithFixedDelay({ tick() }, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Keeps the screen honest, and notices when nobody is there.
     *
     * A timer rather than events alone because the end of the device speaking
     * is not an event: the last audio arrives seconds before it has finished
     * playing, and nothing is sent when it has.
     */
    private fun tick() {
        if (!running.get()) return
        val now = System.currentTimeMillis()

        // Waiting on Hermes is not silence: nobody has gone away.
        if (speaker.speaking() || personSpeaking || asking) lastVoiceAt = now
        if (awaitingSince != 0L && now - awaitingSince > REPLY_WAIT_MS) awaitingSince = 0

        refresh()

        if (!replying && now - lastVoiceAt > idleMs) {
            Log.i(TAG, "call: nobody has spoken for ${idleMs / 1000}s, ending")
            stop()
        }
    }

    /** Works out which state this is from what is actually happening. */
    private fun refresh() {
        if (!running.get()) return
        move(
            when {
                socket == null -> CallEngine.State.CONNECTING
                speaker.speaking() -> CallEngine.State.SPEAKING
                asking -> CallEngine.State.CONSULTING
                awaitingSince != 0L && !personSpeaking -> CallEngine.State.THINKING
                else -> CallEngine.State.LISTENING
            },
        )
    }

    private fun move(next: CallEngine.State, detail: String? = null) {
        if (state == next) return
        state = next
        onState(next, detail)
    }

    // -------------------------------------------------------------- audio ---

    /**
     * Called on the capture thread with interleaved 48 kHz stereo. While the
     * speaker has anything to play, silence of the same length goes up instead;
     * see the class doc.
     */
    private fun feed(buffer: ShortArray, count: Int) {
        if (!running.get()) return
        // Shut while Hermes is being asked, too. Open, it would let somebody
        // tired of waiting start a second reply, and the answer would then
        // arrive in the middle of a conversation that had moved on.
        if (asking || speaker.speaking(ECHO_TAIL_MS)) {
            if (!muted) {
                muted = true
                downmix.reset()
            }
            downmix.feedSilence(count)
            return
        }
        muted = false
        downmix.feed(buffer, count)
    }

    private fun send(samples: ShortArray) {
        runCatching {
            socket?.send(
                JSONObject().apply {
                    put("type", "input_audio_buffer.append")
                    put("audio", Base64.encodeToString(samples.toPcm16(), Base64.NO_WRAP))
                }.toString(),
            )
        }
    }
}
