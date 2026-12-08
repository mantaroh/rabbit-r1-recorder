package com.r1.hermes

import android.content.Context
import android.util.Log
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * Connection settings for the Hermes gateway.
 *
 * Two credentials are stored because they authenticate different hops: the
 * Cloudflare Access service token gets past the edge, the Hermes session token
 * gets past the gateway's own gate. See PROTOCOL.md.
 *
 * CarrotOS exposes a root shell to every installed app, so these are readable
 * by any other APK on the device. That is a property of the platform, not of
 * this storage choice — but it means the Access token should be scoped to this
 * one application and rotated if the device leaves your hands.
 */
class Settings(context: Context) {

    companion object {
        private const val PREFS = "hermes"

        /**
         * The gateway hard-wraps its output to this. 11sp monospace across a
         * 480px panel less 8dp padding a side is ~34 columns; sending the
         * default 80 makes every reply wrap twice. See UI-SPEC.md.
         */
        const val COLS = 34

        private const val KEY_BASE_URL = "base_url"
        private const val KEY_ACCESS_ID = "access_client_id"
        private const val KEY_ACCESS_SECRET = "access_client_secret"
        private const val KEY_SESSION_TOKEN = "session_token"
        private const val KEY_PROFILE = "profile"

        private const val DEFAULT_BASE_URL = "https://hermes-api.mantaroh.org"
        private const val DEFAULT_PROFILE = "r1"

        private const val TAG = "R1Hermes"

        /**
         * Dropped into the app's private `files/` by
         * `adb shell run-as <pkg> sh -c 'cat > files/hermes-import.json'`,
         * read once and deleted. See README "Hermes credentials".
         */
        const val IMPORT_FILE = "hermes-import.json"
        private const val REJECTED_FILE = "hermes-import.rejected"

        private val IMPORT_KEYS = listOf(
            KEY_BASE_URL, KEY_ACCESS_ID, KEY_ACCESS_SECRET, KEY_SESSION_TOKEN, KEY_PROFILE,
        )
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    init {
        importPending(context.filesDir)
    }

    /**
     * Applies a pending import file, then removes it.
     *
     * The device has no keyboard and a 240x320 dp panel, so credentials arrive
     * from a laptop. Launch extras would have been the usual door, but they put
     * the secret on two command lines, and an exported Activity that accepts a
     * new base URL would let any app point the next connection — credentials
     * and all — at a host of its choosing. `run-as` writes straight into this
     * app's private directory from stdin, so the values touch neither.
     *
     * Only keys present in the file are written. Nothing about the values is
     * logged — only which keys arrived.
     */
    private fun importPending(dir: File) {
        val file = File(dir, IMPORT_FILE)
        if (!file.exists()) return
        try {
            val json = JSONObject(file.readText())
            val editor = prefs.edit()
            val applied = IMPORT_KEYS.filter { json.has(it) }
            applied.forEach { key ->
                val raw = json.optString(key).trim()
                editor.putString(key, if (key == KEY_BASE_URL) raw.trimEnd('/') else raw)
            }
            editor.commit()
            file.delete()
            Log.i(TAG, "imported settings: ${applied.joinToString()}")
        } catch (t: Throwable) {
            // Keep it for a person to look at, but out of the way of the next start.
            file.renameTo(File(dir, REJECTED_FILE))
            Log.w(TAG, "settings import rejected: ${t.javaClass.simpleName}")
        }
    }

    var baseUrl: String
        get() = prefs.getString(KEY_BASE_URL, DEFAULT_BASE_URL).orEmpty().trimEnd('/')
        set(value) = prefs.edit().putString(KEY_BASE_URL, value.trim().trimEnd('/')).apply()

    var accessClientId: String
        get() = prefs.getString(KEY_ACCESS_ID, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_ACCESS_ID, value.trim()).apply()

    var accessClientSecret: String
        get() = prefs.getString(KEY_ACCESS_SECRET, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_ACCESS_SECRET, value.trim()).apply()

    var sessionToken: String
        get() = prefs.getString(KEY_SESSION_TOKEN, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_SESSION_TOKEN, value.trim()).apply()

    /** Hermes profile; `r1` carries the gpt-transcribe STT config. */
    var profile: String
        get() = prefs.getString(KEY_PROFILE, DEFAULT_PROFILE).orEmpty()
        set(value) = prefs.edit().putString(KEY_PROFILE, value.trim()).apply()

    val isConfigured: Boolean
        get() = baseUrl.isNotEmpty() && sessionToken.isNotEmpty()

    /** Host part of [baseUrl], for showing on screen instead of anything secret. */
    val host: String
        get() = runCatching { java.net.URI(baseUrl).host }.getOrNull().orEmpty()

    fun httpUrl(path: String, query: String? = null): String =
        baseUrl + path + (query?.let { "?$it" } ?: "")

    /**
     * The session token rides in the query string because browsers cannot set
     * headers on a WS upgrade and the gateway reads it there for every client.
     */
    fun webSocketUrl(): String {
        val ws = baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        return "$ws/api/ws?token=" + enc(sessionToken) + "&profile=" + enc(profile)
    }

    private fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8")

    /**
     * Both credentials on one request: Access for the edge, the session token
     * for Hermes. Every REST call goes through here so none of them forgets
     * one — public routes ignore the token, which costs nothing.
     */
    fun applyAuth(builder: Request.Builder): Request.Builder {
        accessHeaders().forEach { (k, v) -> builder.header(k, v) }
        if (sessionToken.isNotEmpty()) builder.header("X-Hermes-Session-Token", sessionToken)
        return builder
    }

    /** Replaces any credential value that ended up in [text] — exception messages quote URLs. */
    fun mask(text: String): String {
        var out = text
        listOf(sessionToken, enc(sessionToken), accessClientSecret, accessClientId)
            .filter { it.length >= 4 }
            .forEach { out = out.replace(it, "***") }
        return out
    }

    /** Cloudflare Access service-token headers, empty when not configured. */
    fun accessHeaders(): Map<String, String> {
        if (accessClientId.isEmpty() || accessClientSecret.isEmpty()) return emptyMap()
        return mapOf(
            "CF-Access-Client-Id" to accessClientId,
            "CF-Access-Client-Secret" to accessClientSecret,
        )
    }
}
