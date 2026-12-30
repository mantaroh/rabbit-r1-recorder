package com.r1.audioprobe

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.r1.hermes.HermesClient
import com.r1.hermes.Settings
import org.json.JSONObject

/**
 * A question put to Hermes on behalf of somebody else's conversation.
 *
 * The live OpenAI session is quick and knows nothing; Hermes is slow and has
 * the owner's records and its tools. This is the wire between them. The session
 * calls `ask_hermes`, the device carries the question here, and what comes back
 * is handed to the session to be said aloud in its own voice.
 *
 * Not [HermesCall]. That one is a conversation with a person — it listens,
 * transcribes and speaks. This neither hears nor speaks: text in, text out, one
 * question at a time, with a limit on how long anybody waits.
 *
 * One Hermes session for the whole call, opened the first time something is
 * asked rather than when the call begins. Most calls never ask, and a socket to
 * a second host held open for small talk is a thing to go wrong for nothing.
 * Within the call it is kept, so "and the day after?" means something.
 *
 * Everything here runs on the main thread; [HermesClient] already delivers
 * there.
 */
class HermesAsk(context: Context, private val settings: Settings) {

    companion object {
        private const val TAG = "R1AudioProbe"

        /**
         * How long one question may take.
         *
         * A plain answer is back in five seconds. One that makes the agent run a
         * tool or two is not, and those are the questions worth asking it, so
         * this is sized for them. Past it the person is told, rather than left
         * listening to a device that has stopped talking.
         */
        const val TIMEOUT_MS = 45_000L

        /**
         * How much of an answer is passed on.
         *
         * The session is going to turn it into two or three spoken sentences
         * whatever its length, and it is billed for reading all of it first.
         */
        const val MAX_CHARS = 1_500

        /**
         * Rides in front of the first question, once.
         *
         * The agent writes for a terminal unless told otherwise, and here its
         * reader is another model that will read the answer out.
         */
        private const val NOTE =
            "（音声通話の裏での問い合わせです。あなたの答えは別のモデルが読み上げます。" +
                "要点だけを短く、記号や箇条書きや URL を使わずに答えてください。）\n"

        const val FAILED = "Hermes に問い合わせできませんでした。"
        const val TIMED_OUT = "Hermes から時間内に答えが返りませんでした。"
        const val CANCELLED = "問い合わせは取りやめました。"
        private const val NEEDS_APPROVAL =
            "承認が必要な操作だったので、Hermes は実行していません。チャットの画面で続けるよう伝えてください。"
        private const val NEEDS_TYPING =
            "入力が必要な操作だったので、通話では続けられません。チャットの画面で続けるよう伝えてください。"

        /**
         * An answer, made fit to hand to something that will speak it.
         *
         * Only the marks that are noise when read aloud: fences and the code in
         * them, heading and list markers, emphasis, and the address half of a
         * link. The words are left alone — rephrasing is the session's job, and
         * it does that better with the original than with a guess at it.
         */
        fun plain(text: String, max: Int = MAX_CHARS): String {
            val cleaned = text
                .replace(Regex("```[\\s\\S]*?```"), " ")
                .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
                .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
                .replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
                .replace(Regex("(?m)^\\s*\\|?[-:| ]{3,}\\|?\\s*$"), "")
                .replace(Regex("[*_`]{1,3}"), "")
                .replace(Regex("[ \\t]+"), " ")
                .replace(Regex("\\n{2,}"), "\n")
                .trim()
            if (cleaned.length <= max) return cleaned
            return cleaned.take(max) + "\n（答えが長いので、ここで切りました。）"
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val client = HermesClient(settings, context)

    private var started = false
    private var closed = false
    private var sessionId: String? = null
    private var noted = false

    /** The question in flight, if there is one. */
    private var onAnswer: ((String) -> Unit)? = null
    private var question: String? = null
    private var submitted = false
    private val reply = StringBuilder()

    /** Said in front of the answer: what the agent was refused along the way. */
    private var caveat: String? = null

    private val timeout = Runnable {
        Log.w(TAG, "ask: no answer in ${TIMEOUT_MS / 1000}s")
        stopTurn()
        finish(TIMED_OUT)
    }

    /**
     * Asks, and calls back exactly once — with an answer, or with a sentence
     * saying why there is none. Never with nothing: the session is waiting on
     * this, and a tool call that is not answered leaves it silent for good.
     *
     * A second question while one is in flight is refused at once rather than
     * queued. The session is told, and can ask again.
     */
    fun ask(text: String, callback: (String) -> Unit) {
        // Refused outright when the client has already given up for good — a
        // rejected credential, say. It will not try again, and waiting out the
        // full limit to say so would be forty-five seconds of nothing.
        if (closed || onAnswer != null ||
            (started && client.currentState() == HermesClient.State.FAILED)
        ) {
            callback(FAILED)
            return
        }
        onAnswer = callback
        question = text
        submitted = false
        reply.setLength(0)
        caveat = null
        main.postDelayed(timeout, TIMEOUT_MS)

        if (!started) {
            started = true
            client.setListener(listener)
            client.connect()
        } else if (sessionId != null && client.currentState() == HermesClient.State.CONNECTED) {
            submit()
        }
        // Otherwise the socket is on its way up or back, and onReady submits.
    }

    /** Gives up on the question in flight. The callback is not called. */
    fun cancel() {
        if (onAnswer == null) return
        stopTurn()
        clear()
    }

    fun close() {
        if (closed) return
        closed = true
        clear()
        client.setListener(null)
        if (started) client.disconnect()
    }

    private val listener = object : HermesClient.Listener {
        override fun onState(state: HermesClient.State, detail: String?) {
            when (state) {
                HermesClient.State.FAILED -> {
                    Log.w(TAG, "ask: hermes unreachable — " + settings.mask(detail.orEmpty()))
                    finish(FAILED)
                }
                // Dropped with a question out. Whether it was received is not
                // knowable from here, and asking twice could do a thing twice.
                HermesClient.State.RECONNECTING -> if (submitted) finish(FAILED)
                else -> Unit
            }
        }

        override fun onReady(payload: JSONObject) = openSession()

        override fun onEvent(type: String, payload: JSONObject) = handle(type, payload)

        override fun onLog(line: String) = Unit
    }

    private fun openSession() {
        if (closed) return
        val existing = sessionId
        if (existing == null) {
            attach("session.create", JSONObject().put("cols", Settings.COLS).put("profile", settings.profile), null)
        } else {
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
            if (closed) return@call
            if (error != null || result == null) {
                if (resumeParams != null) attach("session.resume", resumeParams, null)
                else {
                    Log.w(TAG, "ask: $method failed — " + settings.mask(error ?: "no result"))
                    finish(FAILED)
                }
                return@call
            }
            sessionId = result.optString("session_id").ifEmpty { sessionId }
            if (sessionId == null) finish(FAILED) else if (onAnswer != null && !submitted) submit()
        }
    }

    private fun submit() {
        val sid = sessionId ?: return
        val text = question ?: return
        submitted = true
        val body = if (noted) text else NOTE + text
        noted = true
        client.call("prompt.submit", JSONObject().put("session_id", sid).put("text", body)) { _, error ->
            if (error != null && onAnswer != null) {
                Log.w(TAG, "ask: prompt.submit failed — " + settings.mask(error))
                finish(FAILED)
            }
        }
    }

    private fun handle(type: String, payload: JSONObject) {
        if (onAnswer == null || !submitted) return

        when (type) {
            "message.delta" -> reply.append(payload.optString("text"))

            "message.complete" -> {
                val full = payload.optString("text").ifBlank { reply.toString() }
                finish(listOfNotNull(caveat, plain(full).ifEmpty { null }).joinToString("\n").ifEmpty { FAILED })
            }

            // Refused, as it is in the other kind of call, and for the same
            // reason: mishearing "no" is not a risk worth a hands-free screen.
            // The turn goes on; the agent usually says what it could not do.
            "approval.request" -> {
                sessionId?.let { sid ->
                    client.call(
                        "approval.respond",
                        JSONObject().put("session_id", sid).put("choice", "deny"),
                    ) { _, _ -> }
                }
                caveat = NEEDS_APPROVAL
            }

            // A question back. The agent is stopped rather than left waiting:
            // the answer has to come from a person, by way of the session, and
            // it comes as a new question into the same Hermes session — which
            // still has this one in it.
            "clarify.request" -> {
                val asked = payload.optString("question").trim()
                stopTurn()
                finish(
                    if (asked.isEmpty()) FAILED
                    else "Hermes から質問がありました:「" + plain(asked, 300) + "」" +
                        "持ち主に尋ねて、その答えを含めてもう一度問い合わせてください。",
                )
            }

            "sudo.request", "secret.request" -> {
                stopTurn()
                finish(NEEDS_TYPING)
            }
        }
    }

    /** Tells Hermes to stop working on a question nobody is waiting for. */
    private fun stopTurn() {
        if (!submitted) return
        val sid = sessionId ?: return
        client.call("session.interrupt", JSONObject().put("session_id", sid)) { _, _ -> }
    }

    private fun finish(answer: String) {
        val callback = onAnswer ?: return
        clear()
        callback(answer)
    }

    private fun clear() {
        main.removeCallbacks(timeout)
        onAnswer = null
        question = null
        submitted = false
        reply.setLength(0)
    }
}
