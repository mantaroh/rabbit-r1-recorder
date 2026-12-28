package com.r1.audioprobe

import android.util.Base64
import android.util.Log
import com.r1.hermes.Failure
import com.r1.hermes.Settings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * The two halves of a spoken turn that are not the conversation itself: turning
 * what was heard into text, and turning the reply into sound.
 *
 * Interfaces, because where each of them is done is a decision that has already
 * changed once and may change again. Today both go to the Hermes host, which
 * owns the provider keys and the choice of voice. The Worker can transcribe as
 * well — it does, for the double-press question — and if the host's side of
 * this proves too slow or too fragile, swapping one of these for a Worker-backed
 * one should not mean rewriting the call around it.
 */
interface SpeechToText {
    /**
     * Blocks until the recording is text. An empty string is silence, which is
     * an answer and not a failure. Throws with a message short enough to show.
     *
     * [wav] is a whole RIFF file: 16-bit mono at [Realtime.WIRE_RATE].
     */
    fun transcribe(wav: ByteArray): String
}

interface TextToSpeech {
    /**
     * Opens one reply's worth of speech. Text goes in as it is written and
     * audio comes out as it is ready, so the first sentence can be playing
     * while the last one is still being composed.
     */
    fun begin(sink: Sink): Utterance

    interface Utterance {
        /** The next fragment of the reply. Fragments need not be sentences. */
        fun feed(text: String)

        /** No more text is coming; say what is left and then report done. */
        fun finish()

        /** Stop now. Nothing further reaches the sink, including done. */
        fun stop()
    }

    interface Sink {
        /** 16-bit mono PCM at [Realtime.WIRE_RATE]. Called off the main thread. */
        fun onAudio(pcm: ByteArray)

        /**
         * Exactly once per utterance that was not stopped. [problem] is set when
         * some or all of the reply could not be spoken; the text has still been
         * shown, so this is a note for the log rather than a reason to end.
         */
        fun onDone(problem: String?)
    }
}

/** Wraps mono 16-bit samples in the 44-byte header that makes them a file. */
fun ShortArray.toWav(count: Int, sampleRate: Int): ByteArray {
    val dataBytes = count * 2
    val out = ByteArray(44 + dataBytes)
    fun ascii(at: Int, text: String) = text.forEachIndexed { i, c -> out[at + i] = c.code.toByte() }
    fun le32(at: Int, v: Int) { for (i in 0..3) out[at + i] = ((v shr (8 * i)) and 0xFF).toByte() }
    fun le16(at: Int, v: Int) { for (i in 0..1) out[at + i] = ((v shr (8 * i)) and 0xFF).toByte() }

    ascii(0, "RIFF"); le32(4, 36 + dataBytes); ascii(8, "WAVE")
    ascii(12, "fmt "); le32(16, 16); le16(20, 1); le16(22, 1)
    le32(24, sampleRate); le32(28, sampleRate * 2); le16(32, 2); le16(34, 16)
    ascii(36, "data"); le32(40, dataBytes)
    for (i in 0 until count) le16(44 + i * 2, this[i].toInt())
    return out
}

/**
 * Transcription on the Hermes host: `POST /api/audio/transcribe`.
 *
 * The same endpoint the chat's push-to-talk uses, called directly rather than
 * through the chat's own client because that one reads a file and answers on
 * the main thread, and this wants neither.
 *
 * Which model does the work is the host's configuration — the `r1` profile's
 * `stt` section — and a host with no key for the provider it names answers 400
 * with a sentence saying so. That sentence is passed up as it is.
 */
class HermesStt(private val settings: Settings) : SpeechToText {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // Long, because a provider woken from cold is slow, and short of the
        // chat's three minutes because nobody waits that long mid-conversation.
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    override fun transcribe(wav: ByteArray): String {
        val body = JSONObject()
            .put("data_url", "data:audio/wav;base64," + Base64.encodeToString(wav, Base64.NO_WRAP))
            .put("mime_type", "audio/wav")
            .toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val builder = Request.Builder()
            .url(settings.httpUrl("/api/audio/transcribe", "profile=" + enc(settings.profile)))
            .post(body)
        settings.applyAuth(builder)

        try {
            http.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException(Failure.fromHttp(response.code, text).message)
                }
                val json = JSONObject(text)
                if (!json.optBoolean("ok")) {
                    throw IllegalStateException(json.optString("detail", "transcription failed"))
                }
                return json.optString("transcript", "").trim()
            }
        } catch (e: IllegalStateException) {
            throw IllegalStateException(settings.mask(e.message.orEmpty()))
        } catch (t: Throwable) {
            throw IllegalStateException(settings.mask(Failure.fromThrowable(t).message))
        }
    }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
}

/**
 * Speech on the Hermes host: the `/api/audio/speak-stream` socket.
 *
 * Text in, PCM out, one socket per reply. The host cuts the text into sentences
 * and strips the markdown itself, which is why nothing here does either: it has
 * the same cutter its own speaker uses, and a second opinion on where a
 * sentence ends would only disagree with it.
 *
 * Measured against the live host on 2026-12-28: the socket opens on the same
 * `?token=` the chat uses, and audio comes back as 24 kHz mono — the rate the
 * speaker on this device already runs at, so it is played as it arrives. A rate
 * other than that is refused rather than played at the wrong speed.
 *
 * `{"type":"fallback"}` means the host could not make sound out of the text at
 * all. With the stock English voice that is what Japanese gets, so on a host
 * that has not been given a Japanese voice every reply ends here: shown, and
 * silent.
 */
class HermesTts(private val settings: Settings) : TextToSpeech {

    private companion object {
        const val TAG = "R1AudioProbe"
    }

    private val http = Realtime.http()

    override fun begin(sink: TextToSpeech.Sink): TextToSpeech.Utterance = Stream(sink).also { it.open() }

    private inner class Stream(private val sink: TextToSpeech.Sink) : TextToSpeech.Utterance {

        private val lock = Any()
        private var socket: WebSocket? = null
        private var open = false
        private var stopped = false
        private var reported = false
        private var rateOk = false

        /** Frames written before the socket was up, in order. */
        private val backlog = ArrayList<String>()

        fun open() {
            val base = settings.baseUrl
                .replaceFirst("https://", "wss://")
                .replaceFirst("http://", "ws://")
            val request = Request.Builder()
                .url(
                    base + "/api/audio/speak-stream?token=" + enc(settings.sessionToken) +
                        "&profile=" + enc(settings.profile),
                )
                .apply { settings.accessHeaders().forEach { (k, v) -> header(k, v) } }
                .build()

            socket = http.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    val waiting = synchronized(lock) {
                        open = true
                        ArrayList(backlog).also { backlog.clear() }
                    }
                    waiting.forEach { ws.send(it) }
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (frame.optString("type")) {
                        "start" -> {
                            val rate = frame.optInt("sample_rate")
                            val channels = frame.optInt("channels", 1)
                            rateOk = rate == Realtime.WIRE_RATE && channels == 1
                            if (!rateOk) {
                                Log.w(TAG, "speak-stream sent ${rate}Hz x$channels, cannot play it")
                                done("音声の形式が合いません (${rate}Hz)")
                                ws.close(1000, "done")
                            }
                        }
                        "end" -> { done(null); ws.close(1000, "done") }
                        "fallback" -> { done("音声を作れませんでした"); ws.close(1000, "done") }
                        "error" -> {
                            done(settings.mask(frame.optString("message", "音声合成の失敗")))
                            ws.close(1000, "done")
                        }
                    }
                }

                override fun onMessage(ws: WebSocket, bytes: ByteString) {
                    if (synchronized(lock) { stopped } || !rateOk) return
                    sink.onAudio(bytes.toByteArray())
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    val why = if (response != null) Failure.fromHttp(response.code).message
                    else Failure.fromThrowable(t).message
                    Log.w(TAG, "speak-stream failed: " + settings.mask(why))
                    done(settings.mask(why))
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    // Closed without saying it had finished. Reported, so the
                    // call is not left waiting for a sentence that is not coming.
                    done(if (code == 1000) null else "音声の接続が閉じました ($code)")
                }
            })
        }

        override fun feed(text: String) {
            if (text.isEmpty()) return
            write(JSONObject().put("text", text).toString())
        }

        override fun finish() = write(JSONObject().put("done", true).toString())

        override fun stop() {
            val ws = synchronized(lock) {
                if (stopped) return
                stopped = true
                reported = true
                backlog.clear()
                socket
            }
            // The documented barge-in, then the close. Either alone would do;
            // the first stops synthesis a little sooner.
            runCatching { ws?.send(JSONObject().put("stop", true).toString()) }
            runCatching { ws?.close(1000, "stopped") }
        }

        private fun write(frame: String) {
            val ws = synchronized(lock) {
                if (stopped) return
                if (!open) {
                    backlog.add(frame)
                    return
                }
                socket
            }
            runCatching { ws?.send(frame) }
        }

        private fun done(problem: String?) {
            synchronized(lock) {
                if (reported) return
                reported = true
            }
            sink.onDone(problem)
        }
    }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
}
