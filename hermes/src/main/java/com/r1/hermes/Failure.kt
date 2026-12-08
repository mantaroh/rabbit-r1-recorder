package com.r1.hermes

import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Why a call to the gateway failed, named by the hop that refused it.
 *
 * Every hop in this deployment fails with its own status — Cloudflare Access
 * 403, the Hermes session gate 401, the loopback Host guard 400, a dropped
 * tunnel 530 — and "cannot connect" hides which one. REST, the WebSocket
 * upgrade and transcription all go through here so the screen says the same
 * thing for the same cause.
 *
 * [retry] separates the causes that fix themselves (tunnel, network) from the
 * ones that need a person to change a credential: retrying a rejected secret
 * every 30 seconds only fills the log.
 */
data class Failure(val message: String, val retry: Boolean) {

    companion object {

        /** An HTTP status from REST or from a refused WebSocket upgrade. */
        fun fromHttp(code: Int, body: String = ""): Failure {
            val detail = runCatching { JSONObject(body).optString("detail") }.getOrNull().orEmpty()
            return when (code) {
                403 -> Failure("403 Access: service token rejected (CF-Access-Client-Id/Secret)", retry = false)
                302 -> Failure("302 Access: redirected to login — the policy must be Service Auth", retry = false)
                401 -> Failure("401 Hermes: session token rejected", retry = false)
                400 -> if (detail.contains("host", ignoreCase = true) || body.contains("Invalid Host", ignoreCase = true)) {
                    Failure("400 Host header rejected — the tunnel must rewrite Host to localhost", retry = false)
                } else {
                    Failure("400 ${detail.ifEmpty { body.take(120) }}", retry = false)
                }
                404 -> Failure("404 no route for this hostname at Cloudflare", retry = false)
                413 -> Failure("413 upload over the 25 MiB limit", retry = false)
                502 -> Failure("502 tunnel up, but hermes serve is not running", retry = true)
                530, 1033 -> Failure("$code tunnel down (cloudflared not connected)", retry = true)
                else -> Failure("$code ${detail.ifEmpty { body.take(120) }}".trim(), retry = code >= 500)
            }
        }

        /** A WebSocket close code the gateway sent after accepting the upgrade. */
        fun fromClose(code: Int, reason: String): Failure? = when (code) {
            4401 -> Failure("4401 Hermes: session token rejected on the socket", retry = false)
            4403 -> Failure("4403 Hermes: origin/host guard, or embedded chat disabled", retry = false)
            4404 -> Failure("4404 Hermes: embedded chat disabled", retry = false)
            4408 -> Failure("4408 Hermes: client guard", retry = false)
            else -> null
        }

        /** No HTTP status at all: the request never got an answer. */
        fun fromThrowable(t: Throwable): Failure = when (t) {
            is UnknownHostException -> Failure("offline: DNS lookup failed (no network?)", retry = true)
            is ConnectException, is NoRouteToHostException ->
                Failure("offline: could not reach the host", retry = true)
            is SocketTimeoutException -> Failure("offline: timed out", retry = true)
            is SSLException -> Failure("TLS failed: ${t.message ?: t.javaClass.simpleName}", retry = true)
            is InterruptedIOException -> Failure("offline: interrupted", retry = true)
            // "Software caused connection abort" / "Connection reset": the
            // interface went away under an open socket (airplane mode, Wi-Fi drop).
            is SocketException -> Failure("offline: connection dropped", retry = true)
            else -> Failure(t.message ?: t.javaClass.simpleName, retry = true)
        }
    }
}

/** Thrown from REST helpers so the caller gets the classified message. */
class FailureException(val failure: Failure) : Exception(failure.message)
