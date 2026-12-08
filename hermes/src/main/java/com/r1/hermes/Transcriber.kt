package com.r1.hermes

import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Speech-to-text via the Hermes host, which holds the provider key and picks
 * the model from the profile's `stt` config (`r1` → OpenAI `gpt-transcribe`).
 *
 * The R1 never holds an OpenAI credential: on CarrotOS any installed app can
 * read another's files through the root shell on :1337, so a billable key on
 * the device would be readable by any other APK.
 */
class Transcriber(private val settings: Settings) {

    companion object {
        /** The endpoint rejects anything larger. */
        const val MAX_UPLOAD_BYTES = 25 * 1024 * 1024

        private val JSON = "application/json; charset=utf-8".toMediaType()
    }

    /** An empty transcript is success, not failure — it means silence. */
    data class Result(val transcript: String, val provider: String?)

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS) // a cold provider round-trip is slow
        .build()

    private val main = Handler(Looper.getMainLooper())

    fun transcribe(
        audio: File,
        mimeType: String = "audio/mp4",
        callback: (Result?, String?) -> Unit,
    ) {
        Thread({
            val outcome = runCatching { post(audio, mimeType) }
            main.post {
                outcome.fold(
                    onSuccess = { callback(it, null) },
                    onFailure = {
                        val failure = (it as? FailureException)?.failure
                            ?: if (it is IllegalArgumentException) Failure(it.message ?: "bad recording", false)
                            else Failure.fromThrowable(it)
                        callback(null, settings.mask(failure.message))
                    },
                )
            }
        }, "hermes-transcribe").start()
    }

    private fun post(audio: File, mimeType: String): Result {
        val bytes = audio.readBytes()
        if (bytes.isEmpty()) throw IllegalArgumentException("recording is empty")
        if (bytes.size > MAX_UPLOAD_BYTES) {
            throw IllegalArgumentException("recording is ${bytes.size / 1024 / 1024} MiB, limit is 25 MiB")
        }

        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val body = JSONObject()
            .put("data_url", "data:$mimeType;base64,$encoded")
            .put("mime_type", mimeType)
            .toString()
            .toRequestBody(JSON)

        // profile is what selects gpt-transcribe; omitting it silently falls
        // back to the launch profile, which still runs local whisper.
        val builder = Request.Builder()
            .url(settings.httpUrl("/api/audio/transcribe", "profile=" + settings.profile))
            .post(body)
        settings.applyAuth(builder)

        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw FailureException(Failure.fromHttp(response.code, text))
            }
            val json = JSONObject(text)
            if (!json.optBoolean("ok")) {
                throw IllegalStateException(json.optString("detail", "transcription failed"))
            }
            // Hermes reports no provider on the empty-transcript path. org.json
            // turns a JSON null into the literal string "null" via optString,
            // so check isNull first rather than shipping "null" to the UI.
            return Result(
                transcript = json.optString("transcript", ""),
                provider = if (json.isNull("provider")) null
                else json.optString("provider").ifEmpty { null },
            )
        }
    }
}
