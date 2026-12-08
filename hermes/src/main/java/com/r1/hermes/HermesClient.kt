package com.r1.hermes

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * JSON-RPC client for the Hermes gateway over `/api/ws`.
 *
 * The wire protocol is newline-delimited JSON — identical to the stdio
 * transport the Ink TUI uses. Three consequences shape this class:
 *
 * - **One WS frame can hold several messages.** The server coalesces
 *   high-frequency `*.delta` events into ~33 ms batches, so every inbound
 *   payload is split on newlines before parsing.
 * - **Events are notifications**, shaped
 *   `{"method":"event","params":{"type":…,"payload":…}}`; replies carry an
 *   `id` with `result` or `error`.
 * - **The socket will drop** — this is a handheld on Wi-Fi — so reconnect is
 *   built in, and the owner re-issues `session.resume` from [Listener.onReady].
 */
class HermesClient(private val settings: Settings, context: Context? = null) {

    companion object {
        private const val TAG = "R1Hermes"
        private const val BACKOFF_MIN_MS = 1_000L
        private const val BACKOFF_MAX_MS = 30_000L
        private const val CALL_TIMEOUT_MS = 60_000L
    }

    enum class State { IDLE, CONNECTING, CONNECTED, RECONNECTING, FAILED }

    interface Listener {
        fun onState(state: State, detail: String?)
        /** Fired once per successful `gateway.ready`; re-issue session.resume here. */
        fun onReady(payload: JSONObject)
        fun onEvent(type: String, payload: JSONObject)
        fun onLog(line: String)
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // a WS read blocks indefinitely by design
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val main = Handler(Looper.getMainLooper())
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, (JSONObject?, String?) -> Unit>()

    private var socket: WebSocket? = null
    private var listener: Listener? = null

    @Volatile private var state = State.IDLE
    @Volatile private var wantConnection = false
    @Volatile private var backoffMs = BACKOFF_MIN_MS

    /** Why the last attempt failed, for a screen that opens after the fact. */
    @Volatile var lastFailure: Failure? = null
        private set

    private val connectivity =
        context?.applicationContext?.getSystemService(ConnectivityManager::class.java)

    /**
     * Coming back from airplane mode or a dead Wi-Fi, the backoff may be
     * sitting on a 30 second wait. A network that validates is the best
     * signal there is that the next attempt will work, so take it now.
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            main.post {
                // socket == null: waiting out a backoff. An attempt already in
                // flight is left alone — a returning network fires this more
                // than once, and each call would restart the handshake.
                if (wantConnection && state == State.RECONNECTING && socket == null) {
                    log("network available — reconnecting now")
                    main.removeCallbacksAndMessages(RETRY_TOKEN)
                    backoffMs = BACKOFF_MIN_MS
                    openSocket()
                }
            }
        }
    }
    private var watchingNetwork = false
    private val RETRY_TOKEN = Any()

    fun setListener(l: Listener?) { listener = l }

    fun currentState(): State = state

    fun connect() {
        wantConnection = true
        backoffMs = BACKOFF_MIN_MS
        watchNetwork(true)
        openSocket()
    }

    private fun watchNetwork(on: Boolean) {
        val cm = connectivity ?: return
        if (on == watchingNetwork) return
        watchingNetwork = on
        runCatching {
            if (on) {
                cm.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    networkCallback,
                )
            } else {
                cm.unregisterNetworkCallback(networkCallback)
            }
        }
    }

    fun disconnect() {
        wantConnection = false
        watchNetwork(false)
        main.removeCallbacksAndMessages(RETRY_TOKEN)
        socket?.close(1000, "client closing")
        socket = null
        failAllPending("disconnected")
        setState(State.IDLE, null)
    }

    private fun openSocket() {
        if (!settings.isConfigured) {
            setState(State.FAILED, "not configured — import hermes-import.json (see README)")
            return
        }
        // A socket replaced mid-backoff (network callback) must not report on its way out.
        socket?.let { old -> socket = null; old.cancel() }

        setState(if (state == State.IDLE) State.CONNECTING else State.RECONNECTING, null)

        val builder = Request.Builder().url(settings.webSocketUrl())
        // Native clients can set headers on the upgrade, which is how the
        // Cloudflare Access service token reaches the edge.
        settings.accessHeaders().forEach { (k, v) -> builder.header(k, v) }

        val self = http.newWebSocket(builder.build(), object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== socket) return
                backoffMs = BACKOFF_MIN_MS
                lastFailure = null
                setState(State.CONNECTED, null)
                log("ws open (${response.code})")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== socket) return
                // A single frame may carry a coalesced batch.
                text.split('\n').forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) dispatch(trimmed)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                log("ws closing $code ${reason.ifEmpty { "-" }}")
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== socket) return
                handleDrop(
                    Failure.fromClose(code, reason)
                        ?: Failure("closed ($code${if (reason.isNotEmpty()) " $reason" else ""})", retry = true)
                )
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== socket) return
                // A refused upgrade arrives here with the HTTP response: that
                // status names the hop (403 Access, 401 Hermes, 530 tunnel).
                val failure = if (response != null) {
                    if (response.code == 403) {
                        diagnoseUpgrade403()
                    } else {
                        val body = runCatching { response.peekBody(2048).string() }.getOrDefault("")
                        Failure.fromHttp(response.code, body)
                    }
                } else {
                    Failure.fromThrowable(t)
                }
                handleDrop(failure)
            }
        })
        socket = self
    }

    /**
     * A 403 on the upgrade has two authors. Cloudflare Access sends it for a
     * bad service token; Hermes sends it, with an empty body, for a bad
     * `?token=` — measured 2026-12-08: it refuses before accepting, so the
     * 4401 close code never happens for a wrong token. The same credentials
     * on a REST route split them: Access still says 403, Hermes says 401.
     * Runs on OkHttp's thread, which is already off the main one.
     */
    private fun diagnoseUpgrade403(): Failure {
        val code = runCatching {
            val request = settings.applyAuth(
                Request.Builder().url(settings.httpUrl("/api/sessions")).get()
            ).build()
            http.newCall(request).execute().use { it.code }
        }.getOrElse { return Failure.fromHttp(403) }
        return when (code) {
            403 -> Failure.fromHttp(403)
            401 -> Failure.fromHttp(401)
            else -> Failure("403 Hermes: socket refused although REST answers $code — origin/host guard?", retry = false)
        }
    }

    private fun handleDrop(failure: Failure) {
        failAllPending("connection lost")
        socket = null
        val detail = settings.mask(failure.message)
        lastFailure = failure.copy(message = detail)
        log("ws down — $detail")

        if (!wantConnection) {
            setState(State.IDLE, detail)
            return
        }
        if (!failure.retry) {
            // A rejected credential does not heal itself; retrying only fills the log.
            setState(State.FAILED, detail)
            return
        }

        setState(State.RECONNECTING, detail)
        val delay = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)
        main.postAtTime(
            { if (wantConnection && socket == null) openSocket() },
            RETRY_TOKEN,
            android.os.SystemClock.uptimeMillis() + delay,
        )
    }

    private fun dispatch(line: String) {
        val obj = try {
            JSONObject(line)
        } catch (e: Exception) {
            log("unparseable frame: ${line.take(120)}")
            return
        }

        if (obj.has("id") && !obj.isNull("id") && !obj.has("method")) {
            val id = obj.optInt("id", -1)
            val cb = pending.remove(id) ?: return
            val error = obj.optJSONObject("error")
            if (error != null) {
                cb(null, error.optString("message", "rpc error ${error.optInt("code")}"))
            } else {
                cb(obj.optJSONObject("result") ?: JSONObject(), null)
            }
            return
        }

        if (obj.optString("method") == "event") {
            val params = obj.optJSONObject("params") ?: return
            val type = params.optString("type")
            val payload = params.optJSONObject("payload") ?: JSONObject()
            if (type == "gateway.ready") {
                log("gateway.ready")
                main.post { listener?.onReady(payload) }
            }
            main.post { listener?.onEvent(type, payload) }
        }
    }

    /**
     * Issues a JSON-RPC request. [callback] runs on the main thread with either
     * a result object or an error string, exactly once.
     */
    fun call(
        method: String,
        params: JSONObject = JSONObject(),
        callback: (JSONObject?, String?) -> Unit,
    ) {
        val ws = socket
        if (ws == null || state != State.CONNECTED) {
            main.post { callback(null, "not connected") }
            return
        }

        val id = nextId.getAndIncrement()
        val request = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)

        var settled = false
        val once: (JSONObject?, String?) -> Unit = { result, error ->
            if (!settled) {
                settled = true
                main.post { callback(result, error) }
            }
        }
        pending[id] = once
        main.postDelayed({
            if (pending.remove(id) != null) once(null, "timed out after ${CALL_TIMEOUT_MS / 1000}s")
        }, CALL_TIMEOUT_MS)

        if (!ws.send(request.toString() + "\n")) {
            pending.remove(id)
            once(null, "send failed (socket full or closed)")
        }
    }

    private fun failAllPending(reason: String) {
        val snapshot = pending.keys.toList()
        snapshot.forEach { id -> pending.remove(id)?.invoke(null, reason) }
    }

    private fun setState(next: State, detail: String?) {
        state = next
        main.post { listener?.onState(next, detail) }
    }

    private fun log(line: String) {
        val safe = settings.mask(line)
        Log.i(TAG, safe)
        main.post { listener?.onLog(safe) }
    }
}
