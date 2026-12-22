// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.api

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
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
    /** Where downloaded pictures are kept, so a drawer's thumbnails are fetched once. */
    private lateinit var images: File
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
        images = File(app.cacheDir, "zximg").apply { mkdirs() }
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
        // 12-22 场景图走对象存储：绝对地址＝平台给的限时链，**签名就是鉴权**。⛔拼 baseUrl，也
        // ⛔带 Authorization——跟随重定向会把我们的令牌递到别人的域名上，而对象存储见到 Bearer
        // 头会与链上的签名打架直接拒收。
        val external = path.startsWith("http://") || path.startsWith("https://")
        val link = (if (external) URL(path) else URL(baseUrl() + path)).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 60_000
        link.instanceFollowRedirects = true
        if (!external) token().takeIf { it.isNotBlank() }?.let { link.setRequestProperty("Authorization", "Bearer $it") }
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

    /**
     * A file the platform holds, down to [dest] - with byte progress. Used by
     * 换人换背景 (12-19): the generated clip is fetched and put on the timeline in place of
     * the clip it was made from, so the download is a step of a job the person can walk
     * away from, not something a sheet waits on.
     *
     * Written beside its `.part` twin and moved at the end, so a line that dies halfway
     * cannot leave a truncated clip that looks like a finished one. A 401 drops the
     * session the same way the JSON calls do.
     */
    fun download(path: String, dest: File, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }): Long {
        val link = open("GET", path)
        link.readTimeout = 120_000
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            val code = link.responseCode
            if (code == 401 && !path.startsWith("/auth/")) drop()
            if (code !in 200..299) {
                val body = runCatching { read(link, code) }.getOrDefault("")
                throw IllegalStateException(said(code, body))
            }
            val total = maxOf(0L, link.contentLength.toLong())
            var done = 0L
            var mark = 0L
            part.outputStream().use { out ->
                link.inputStream.use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - mark >= 512 * 1024) {
                            mark = done
                            onProgress(done, total)
                        }
                    }
                }
            }
            if (!part.renameTo(dest)) {
                dest.delete()
                if (!part.renameTo(dest)) throw IllegalStateException("could not put the file at ${dest.name}")
            }
            onProgress(done, if (total > 0) total else done)
            return done
        } catch (error: Exception) {
            part.delete()
            throw error
        } finally {
            link.disconnect()
        }
    }

    /**
     * Hand the platform a video the phone itself holds (12-20 夜: a clip 替换'd or imported
     * from the gallery has no row there, and 换人换背景 refuses what it cannot name). The
     * same door 按词裁剪 already uses - `/videos/upload`, streamed with byte progress, so a
     * walk-away job can show how far the upload got. The server dedups by SHA-256: bytes it
     * already holds cost no new disk and come back as that row.
     */
    fun uploadVideo(src: File, onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }): JSONObject {
        val bound = "zxswap" + System.currentTimeMillis()
        val safe = src.name.filter { it.isLetterOrDigit() || it == '.' || it == '-' }.take(60).ifBlank { "clip.mp4" }
        val head = ("--$bound\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safe\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").toByteArray()
        val tail = "\r\n--$bound--\r\n".toByteArray()
        val total = head.size + src.length() + tail.size
        val link = open("POST", "/videos/upload")
        link.readTimeout = 120_000
        try {
            link.doOutput = true
            link.setRequestProperty("Content-Type", "multipart/form-data; boundary=$bound")
            link.setFixedLengthStreamingMode(total)
            var sent = 0L
            var mark = 0L
            link.outputStream.use { out ->
                out.write(head)
                sent += head.size
                src.inputStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        sent += n
                        if (sent - mark >= 512 * 1024) {
                            mark = sent
                            onProgress(sent, total)
                        }
                    }
                }
                out.write(tail)
            }
            val code = link.responseCode
            val body = read(link, code)
            if (code == 401) drop()
            if (code !in 200..299) throw IllegalStateException(said(code, body))
            return JSONObject(body.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    /**
     * A picture the platform holds (a role's sheet, a scene it generated), decoded small:
     * a drawer shows thumbnails, and a 2000px PNG a screen 120dp wide does not need.
     * Null when it cannot be had - a tile then simply stays empty.
     */
    fun picture(path: String, side: Int = 240, cacheKey: String): Bitmap? {
        if (!::images.isInitialized) return null
        val file = File(images, "${cacheKey.hashCode().toString(16)}.png")
        if (!file.isFile) {
            runCatching { download(path, file) }.getOrDefault(0L)
            if (!file.isFile) return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / side)
        }
        return BitmapFactory.decodeFile(file.absolutePath, options)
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
