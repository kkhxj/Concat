// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.api

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

private const val DEFAULT_BASE = "https://runningcomfy.com/zxapi"
private const val PREFS = "zxauth"
private const val KEY_TOKEN = "token"
private const val KEY_BASE = "base"
private const val KEY_PHONE = "phone"
private const val KEY_NAME = "name"

data class ZxSession(
    val base: String = DEFAULT_BASE,
    val signedIn: Boolean = false,
    val phone: String = "",
    val name: String = "",
)

/**
 * The app's one session (12-18). Before this the AI dubbing panel kept a token
 * of its own, so the app had no login of its own - the boss was asked for an
 * account the moment a voice was wanted, and a wrong code or an expired token
 * was a panel problem instead of an app problem.
 *
 * The server side is the platform's own: `POST /api/auth/sms/send` then
 * `POST /api/auth/sms/login` (a phone and a 4 digit code, no password), and the
 * session behind it is renewed for three more days on every call, so "no login
 * for three days" is the server's rule, not something the phone remembers.
 *
 * The token rides as `Authorization: Bearer` - deliberately, not `zx_token`:
 * nginx drops any header whose name has an underscore unless
 * `underscores_in_headers` is on, which is exactly how the app would have been
 * bricked on the public domain while every local test stayed green.
 *
 * Everything here is blocking HTTP; callers wrap it the way the dubbing panel
 * already does (`withContext(Dispatchers.IO)`).
 */
object ZxAuth {
    private lateinit var prefs: SharedPreferences
    private val _session = MutableStateFlow(ZxSession())

    /** What the gate in `MainActivity` watches. */
    val session: StateFlow<ZxSession> = _session

    /** Which channel answered the last `sendCode`: `aliyun` (a real SMS) or `dev`
     * (the code went to the server's own log and no phone will ring). */
    var lastChannel: String = ""
        private set

    /** How long the server says to wait before the next send can go out. */
    var lastInterval: Int = 60
        private set

    fun init(app: Application) {
        if (::prefs.isInitialized) return
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _session.update {
            ZxSession(
                base = prefs.getString(KEY_BASE, DEFAULT_BASE) ?: DEFAULT_BASE,
                signedIn = !token().isBlank(),
                phone = prefs.getString(KEY_PHONE, "").orEmpty(),
                name = prefs.getString(KEY_NAME, "").orEmpty(),
            )
        }
    }

    fun token(): String = if (::prefs.isInitialized) prefs.getString(KEY_TOKEN, "").orEmpty() else ""

    /** Where the platform answers, without the `/api` the wire needs. */
    val base: String get() = _session.value.base

    /** Where the platform answers; a panel can still point it at a test box. */
    fun baseUrl(): String = base.trimEnd('/') + "/api"

    /** What a panel says who is using the app: the name if it has one, the phone cut down. */
    fun account(): String = _session.value.let { if (it.name.isNotBlank()) it.name else maskPhone(it.phone) }

    /** 197****3456 - the shape the server itself prints in its log. The full number
     * never leaves this screen, and never goes in a log. */
    fun maskPhone(phone: String): String =
        if (phone.length != 11) phone else phone.take(3) + "****" + phone.takeLast(4)

    fun setBase(base: String) {
        val clean = base.trimEnd('/')
        if (::prefs.isInitialized) prefs.edit().putString(KEY_BASE, clean).apply()
        _session.update { it.copy(base = clean) }
    }

    /** A request that came back 401 was made with a session the server no longer
     * has: drop it here so the app shows the login screen again, and only here -
     * the wrong-code answer from the login endpoints is a 401 too, and that one
     * must leave a half-typed phone number alone. */
    fun drop() {
        if (!::prefs.isInitialized) return
        prefs.edit().remove(KEY_TOKEN).apply()
        _session.update { it.copy(signedIn = false) }
    }

    fun signOut() {
        runCatching { post("/auth/logout", JSONObject()) }
        if (::prefs.isInitialized) prefs.edit().remove(KEY_TOKEN).apply()
        _session.update { ZxSession(base = it.base, signedIn = false) }
    }

    /** Ask for a code. Returns null on success, or the sentence to show. */
    fun sendCode(phone: String): String? {
        val body = JSONObject()
        return try {
            val got = post("/auth/sms/send", body.put("phone", phone))
            lastChannel = got.optString("channel")
            lastInterval = got.optInt("interval", 60).coerceAtLeast(1)
            if (got.optBoolean("ok")) null else fail(got)
        } catch (error: Exception) {
            plain(error)
        }
    }

    /** The old door, kept only while the SMS channel is the development one: without
     * it the accounts that already have a password could not get in at all. Returns
     * null on success, or the sentence to show. */
    fun passwordSignIn(username: String, password: String): String? {
        val body = JSONObject()
        return try {
            val got = post("/auth/login", body.put("username", username).put("password", password))
            val token = got.optString("token")
            if (token.isBlank()) return fail(got)
            val user = got.optJSONObject("user")
            prefs.edit()
                .putString(KEY_TOKEN, token)
                .putString(KEY_PHONE, "")
                .putString(KEY_NAME, user?.optString("displayName").orEmpty())
                .apply()
            _session.update {
                it.copy(
                    signedIn = true,
                    phone = "",
                    name = user?.optString("displayName").orEmpty().ifBlank { user?.optString("username").orEmpty() },
                )
            }
            null
        } catch (error: Exception) {
            plain(error)
        }
    }

    /** The code the person just typed. Returns null on success, or the sentence to show. */
    fun submitCode(phone: String, code: String): String? {
        val body = JSONObject()
        return try {
            val got = post("/auth/sms/login", body.put("phone", phone).put("code", code))
            val token = got.optString("token")
            if (token.isBlank()) return fail(got)
            val user = got.optJSONObject("user")
            prefs.edit()
                .putString(KEY_TOKEN, token)
                .putString(KEY_PHONE, got.optString("phone").ifBlank { phone })
                .putString(KEY_NAME, user?.optString("displayName").orEmpty())
                .apply()
            _session.update {
                it.copy(
                    signedIn = true,
                    phone = got.optString("phone").ifBlank { phone },
                    name = user?.optString("displayName").orEmpty(),
                )
            }
            null
        } catch (error: Exception) {
            plain(error)
        }
    }

    // -- the wire --

    private fun open(method: String, path: String): HttpURLConnection {
        val link = URL(baseUrl() + path).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 60_000
        link.instanceFollowRedirects = true
        token().takeIf { it.isNotBlank() }?.let { link.setRequestProperty("Authorization", "Bearer $it") }
        return link
    }

    fun get(path: String): JSONObject {
        val link = open("GET", path)
        try {
            val code = link.responseCode
            val body = read(link, code)
            if (code == 401 && path != "/auth/sms/login") drop()
            if (code !in 200..299) throw IllegalStateException(said(code, body))
            return JSONObject(body.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    fun post(path: String, body: JSONObject): JSONObject {
        val link = open("POST", path)
        try {
            link.doOutput = true
            link.setRequestProperty("Content-Type", "application/json")
            link.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = link.responseCode
            val text = read(link, code)
            // The login endpoints answer 401 for a wrong code; that is an answer, not a lost session.
            if (code == 401 && path != "/auth/sms/login" && path != "/auth/login") drop()
            if (code !in 200..299) throw IllegalStateException(said(code, text))
            return JSONObject(text.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    private fun read(link: HttpURLConnection, code: Int): String =
        (if (code in 200..299) link.inputStream else link.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()

    /** A rejected request carries a sentence meant for the person (rate limit, a phone
     * number that is not on the allow list yet). Show that sentence; the bare status is
     * only a fallback for a body that says nothing. Before this the person saw
     * `403 {"err":"..."}` — raw JSON on a login screen. (12-18) */
    private fun said(code: Int, body: String): String {
        val line = runCatching {
            val o = JSONObject(body.ifBlank { "{}" })
            o.optString("err").ifBlank { o.optString("error") }
        }.getOrDefault("")
        return line.ifBlank { "$code ${body.take(160)}" }
    }

    /** What the server said in its own words, or the bare status when it said nothing. */
    private fun fail(json: JSONObject): String {
        val said = json.optString("err").ifBlank { json.optString("error") }
        return said.ifBlank { "HTTP ${json.optInt("status", 0)}" }
    }

    private fun plain(error: Exception): String {
        val said = error.message ?: ""
        return said.ifBlank { error.javaClass.simpleName }
    }
}
