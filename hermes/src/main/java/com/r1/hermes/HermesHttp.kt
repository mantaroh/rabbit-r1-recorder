package com.r1.hermes

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The small REST surface the client needs outside the WebSocket.
 *
 * `/api/health` is on the gateway's public allowlist, so it answers without a
 * session token. That makes it the one probe that can separate "the edge and
 * the tunnel are fine" from "the credentials are wrong" — every hop in this
 * deployment fails with its own status code.
 */
class HermesHttp(private val settings: Settings) {

    data class Health(val ok: Boolean, val version: String?, val authRequired: Boolean)

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val main = Handler(Looper.getMainLooper())

    fun health(callback: (Health?, String?) -> Unit) {
        Thread({
            val outcome = runCatching {
                val builder = settings.applyAuth(Request.Builder().url(settings.httpUrl("/api/health")).get())

                http.newCall(builder.build()).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw FailureException(Failure.fromHttp(response.code, text))
                    val json = JSONObject(text)
                    Health(
                        ok = json.optBoolean("ok"),
                        version = json.optString("version").ifEmpty { null },
                        authRequired = json.optBoolean("auth_required"),
                    )
                }
            }
            main.post {
                outcome.fold(
                    onSuccess = { callback(it, null) },
                    onFailure = { callback(null, settings.mask(describe(it))) },
                )
            }
        }, "hermes-health").start()
    }

    private fun describe(t: Throwable): String =
        (t as? FailureException)?.failure?.message ?: Failure.fromThrowable(t).message
}
