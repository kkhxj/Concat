// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import app.concat.editor.R
import app.concat.editor.concat
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val DEFAULT_BASE = "https://runningcomfy.com/zxapi"
private const val PREFS = "aidub"
private const val KEY_BASE = "base"
private const val KEY_TOKEN = "token"

/** A take that has not come in this long is not coming (Bailian answers in seconds). */
private const val MAX_WAIT_SECONDS = 180.0

/** 4 s apart, so a little over two minutes of waiting on a newly cloned voice. */
private const val CLONE_POLLS = 32

/** How much of an upload goes by between one progress figure and the next. */
private const val STEP = 400_000

/**
 * A voice as the phone sees it. `kind` splits the picker into two rows:
 * voices the platform ships (`system`) and voices cloned from a clip the
 * boss uploaded himself (`mine`). `status` is only interesting for clones -
 * one that is still `building` cannot speak yet.
 */
data class AiVoice(
    val id: Long,
    val name: String,
    val note: String,
    val kind: String = "system",
    val status: String = "approved",
    val preview: String = "",
)

data class AiDubUi(
    val base: String = DEFAULT_BASE,
    val signedIn: Boolean = false,
    val username: String = "",
    val password: String = "",
    val busy: Boolean = false,
    val system: List<AiVoice> = emptyList(),
    val mine: List<AiVoice> = emptyList(),
    val voice: Long = 0,
    val text: String = "",
    val running: Boolean = false,
    val stage: String = "",
    val fraction: Float = 0f,
    val playing: Boolean = false,
    val auditioning: Boolean = false,
    val said: String = "",
    val error: String? = null,
    val refPath: String = "",
    val refName: String = "",
    val cloneName: String = "",
    val cloning: Boolean = false,
    val uploaded: Int = 0,
    val uploadTotal: Int = 0,
) {
    val voices: List<AiVoice> get() = system + mine
}

/**
 * Text typed here, a voice picked there, and the server speaks it: the take
 * is placed at the playhead exactly like a recording or a read-aloud is.
 *
 * Three things this panel is responsible for (12-17, when the dubbing moved
 * from a GPU worker to Bailian and the wait fell from minutes to seconds):
 * auditioning a voice before committing to it, cloning a new one from a clip
 * the boss supplies, and never placing a file whose bytes differ from what
 * the server recorded for it.
 */
class AiDubViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(AiDubUi(signedIn = !token().isBlank()))
    val ui: StateFlow<AiDubUi> = _ui
    private var poll: kotlinx.coroutines.Job? = null
    private var player: MediaPlayer? = null

    private fun token(): String = prefs.getString(KEY_TOKEN, "").orEmpty()
    private fun baseUrl(): String =
        (prefs.getString(KEY_BASE, DEFAULT_BASE) ?: DEFAULT_BASE).trimEnd('/') + "/api"

    /** Everything on the wire is blocking HTTP, and `viewModelScope` runs on the main thread:
     * wrap it or Android throws NetworkOnMainThreadException the first time the sheet is used. */
    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    private fun handle(error: Exception): String {
        val said = error.message ?: ""
        return said.ifBlank { error.javaClass.simpleName }
    }

    private fun text(id: Int): String = getApplication<Application>().getString(id)
    private fun text(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    /** The sheet opened: pick up where the last one left off. */
    fun restore() {
        val base = prefs.getString(KEY_BASE, DEFAULT_BASE) ?: DEFAULT_BASE
        val signed = token().isNotBlank()
        _ui.update { it.copy(base = base, signedIn = signed) }
        if (signed) loadVoices()
    }

    fun setBase(base: String) {
        _ui.update { it.copy(base = base) }
        prefs.edit().putString(KEY_BASE, base.trimEnd('/')).apply()
    }

    fun setUser(name: String) = _ui.update { it.copy(username = name) }
    fun setPass(pass: String) = _ui.update { it.copy(password = pass) }
    fun setText(text: String) = _ui.update { it.copy(text = text) }
    fun setCloneName(name: String) = _ui.update { it.copy(cloneName = name) }
    fun chooseVoice(id: Long) {
        _ui.update { it.copy(voice = id) }
        stop()
    }

    /** The reviewer's own account, same as the web: the token is only kept on this device. */
    fun signIn() {
        val now = _ui.value
        if (now.username.isBlank() || now.password.isBlank() || now.busy) return
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val body = io { post("/auth/login", JSONObject().put("username", now.username).put("password", now.password)) }
                val jwt = body.optString("token")
                if (jwt.isBlank()) throw IllegalStateException(text(R.string.aiDub_badLogin))
                prefs.edit().putString(KEY_TOKEN, jwt).apply()
                _ui.update { it.copy(signedIn = true, busy = false, password = "") }
                loadVoices()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(busy = false, error = handle(error)) }
            }
        }
    }

    fun signOut() {
        stop()
        prefs.edit().remove(KEY_TOKEN).apply()
        poll?.cancel()
        poll = null
        _ui.update { AiDubUi(base = it.base) }
    }

    fun loadVoices() {
        viewModelScope.launch { refreshVoices() }
    }

    /** The suspending half, so a caller that is already in a coroutine can wait for the list. */
    private suspend fun refreshVoices(): Boolean {
        return try {
            val got = io { get("/voices") }
            val sys = parse(got.optJSONArray("system"))
            val mine = parse(got.optJSONArray("mine"))
            val keep = _ui.value.voice
            val all = sys + mine
            _ui.update {
                it.copy(
                    system = sys,
                    mine = mine,
                    // the picked voice survives a refresh unless it is still building or has gone;
                    // a building one must not stay selected, since it cannot speak yet.
                    voice = if (all.any { v -> v.id == keep && v.status != "building" }) keep
                        else all.firstOrNull { v -> v.status != "building" }?.id ?: 0,
                    error = if (all.isEmpty()) text(R.string.aiDub_noVoices) else null,
                )
            }
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            _ui.update { it.copy(error = handle(error)) }
            false
        }
    }

    private fun parse(rows: JSONArray?): List<AiVoice> {
        val list = ArrayList<AiVoice>()
        for (i in 0 until (rows?.length() ?: 0)) {
            val row = rows?.optJSONObject(i) ?: continue
            list += AiVoice(
                row.optLong("id"), row.optString("name"), row.optString("note"),
                row.optString("kind", "system"), row.optString("status", "approved"),
                row.optString("previewUrl"),
            )
        }
        return list
    }

    // -- audition --

    /** The selected voice, saying either the line typed above or the platform's stock sample. */
    fun audition(useLine: Boolean) {
        val now = _ui.value
        val voice = now.voices.firstOrNull { it.id == now.voice } ?: return
        if (now.auditioning || now.playing) {
            stop()
            return
        }
        _ui.update { it.copy(auditioning = true, error = null, said = "") }
        viewModelScope.launch {
            try {
                val line = if (useLine) now.text.trim() else ""
                val path = if (line.isBlank()) voice.preview
                else voice.preview + "?text=" + java.net.URLEncoder.encode(line, "UTF-8")
                val file = io { fetch(path, "audition-${voice.id}-${line.hashCode()}.mp3") }
                play(file)
                _ui.update { it.copy(auditioning = false, playing = true) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(auditioning = false, playing = false, error = handle(error)) }
            }
        }
    }

    private fun play(file: File) {
        stop()
        player = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            setOnErrorListener { _, _, _ -> true }
            setOnCompletionListener { _ -> _ui.update { it.copy(playing = false) } }
            setDataSource(file.absolutePath)
            prepare()
            start()
        }
    }

    fun stop() {
        player?.let {
            runCatching {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        player = null
        _ui.update { it.copy(playing = false, auditioning = false) }
    }

    // -- clone a voice from a clip --

    /** The file the boss picked (audio or a video - the server takes the voice out of it). */
    fun setRef(uri: android.net.Uri) {
        viewModelScope.launch {
            try {
                val copied = io {
                    val app = getApplication<Application>()
                    val named = queryName(uri) ?: "reference.mp3"
                    val target = File(app.cacheDir, "ref-${System.currentTimeMillis()}-$named")
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { input.copyTo(it, 1 shl 20) }
                    } ?: throw IllegalStateException(text(R.string.aiDub_empty))
                    if (target.length() <= 0L) throw IllegalStateException(text(R.string.aiDub_empty))
                    target to named
                }
                _ui.update { it.copy(refPath = copied.first.absolutePath, refName = copied.second) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(error = handle(error)) }
            }
        }
    }

    private fun queryName(uri: android.net.Uri): String? {
        val app = getApplication<Application>()
        app.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i)
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    /** Send the clip, then keep refreshing: the take is ready when it stops saying `building`. */
    fun clone() {
        val now = _ui.value
        if (now.cloning || now.refPath.isBlank()) return
        _ui.update { it.copy(cloning = true, uploaded = 0, uploadTotal = 0, error = null, said = "") }
        viewModelScope.launch {
            try {
                val body = io { uploadRef(File(now.refPath), now.cloneName.trim()) }
                val id = body.optLong("id")
                if (id <= 0) throw IllegalStateException(body.optString("err").ifBlank { text(R.string.aiDub_didNotStart) })
                _ui.update { it.copy(cloning = false, said = text(R.string.aiDub_cloneDone), refPath = "", refName = "", cloneName = "") }
                // A clone takes ~20 s on Bailian; wait on the list until it is pickable.
                // (loadVoices() would only fire a second coroutine and return at once, so this
                //  awaits the refresh itself — otherwise the check below reads a stale list.)
                var waits = 0
                while (waits++ < CLONE_POLLS) {
                    delay(4_000)
                    refreshVoices()
                    val made = _ui.value.mine.firstOrNull { v -> v.id == id }
                    if (made == null) {
                        // a rejected clone drops out of the library altogether, so the row
                        // going missing is itself the answer.
                        _ui.update { it.copy(said = text(R.string.aiDub_rejected)) }
                        break
                    }
                    if (made.status != "building") {
                        _ui.update {
                            it.copy(
                                said = if (made.status == "approved") text(R.string.aiDub_ready, made.name)
                                else made.note.ifBlank { text(R.string.aiDub_failed, made.name) },
                            )
                        }
                        break
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(cloning = false, error = handle(error)) }
            }
        }
    }

    /** Pull in the clones that already exist on the account (made elsewhere, never deleted). */
    fun importAccount() {
        viewModelScope.launch {
            try {
                val out = io {
                    val list = get("/voices/account").optJSONArray("voices") ?: JSONArray()
                    val ids = JSONArray()
                    for (i in 0 until list.length()) {
                        val v = list.optJSONObject(i) ?: continue
                        if (!v.optBoolean("imported")) ids.put(v.optString("voice_id"))
                    }
                    if (ids.length() == 0) JSONObject().put("imported", 0) else post("/voices/import", JSONObject().put("voiceIds", ids))
                }
                _ui.update { it.copy(said = text(R.string.aiDub_imported, out.optInt("imported"))) }
                loadVoices()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(error = handle(error)) }
            }
        }
    }

    // -- take --

    /** Submit the script, wait for the take, drop it on the track at the playhead. */
    fun generate(editor: EditorViewModel) {
        val now = _ui.value
        if (now.running || now.text.isBlank() || now.voice == 0L) return
        stop()
        val at = editor.ui.value.position
        _ui.update { it.copy(running = true, stage = text(R.string.aiDub_queued), fraction = 0f, error = null, said = "") }
        poll = viewModelScope.launch {
            val began = System.currentTimeMillis()
            try {
                val made = io {
                    post("/voicejobs", JSONObject().put("voiceId", now.voice).put("text", now.text.trim()))
                }
                val id = made.optLong("id")
                if (id <= 0) throw IllegalStateException(made.optString("err").ifBlank { text(R.string.aiDub_didNotStart) })
                while (true) {
                    delay(1_000)
                    val job = io { get("/voicejobs/$id") }
                    when (job.optString("status")) {
                        "ready" -> {
                            val file = io { download(job, id, job.optString("sha256")) }
                            val secs = (System.currentTimeMillis() - began) / 1000.0
                            _ui.update {
                                it.copy(
                                    running = false, text = "", stage = "", fraction = 0f,
                                    said = text(R.string.aiDub_done, "%.1f".format(secs), job.optInt("chars"), job.optString("model")),
                                )
                            }
                            editor.placeSound(
                                file.absolutePath, at,
                                text(R.string.aiDub_title),
                            )
                            return@launch
                        }
                        "failed" -> throw IllegalStateException(
                            job.optString("err").ifBlank { text(R.string.phoneJobs_didNotWork) },
                        )
                        else -> {
                            if ((System.currentTimeMillis() - began) / 1000.0 > MAX_WAIT_SECONDS)
                                throw IllegalStateException(text(R.string.aiDub_tooSlow))
                            _ui.update { it.copy(stage = job.optString("stage").ifBlank { job.optString("status") }, fraction = job.optDouble("fraction", 0.0).toFloat()) }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(running = false, stage = "", fraction = 0f, error = handle(error)) }
            } finally {
                poll = null
            }
        }
    }

    fun cancel() {
        poll?.cancel()
        poll = null
        _ui.update { it.copy(running = false, stage = "", fraction = 0f) }
    }

    /** The sheet closed: the take still lands, the sheet is just not there to watch. */
    fun detach() = stop()

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    // -- the wire --

    private fun open(method: String, path: String): HttpURLConnection {
        val link = URL(if (path.startsWith("http")) path else baseUrl() + path).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 120_000
        link.instanceFollowRedirects = true
        if (!path.startsWith("http")) token().takeIf { it.isNotBlank() }?.let { link.setRequestProperty("Authorization", "Bearer $it") }
        return link
    }

    private fun get(path: String): JSONObject {
        val link = open("GET", path)
        try {
            val code = link.responseCode
            val body = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${body.take(160)}")
            return JSONObject(body)
        } finally {
            link.disconnect()
        }
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val link = open("POST", path)
        try {
            link.doOutput = true
            link.setRequestProperty("Content-Type", "application/json")
            link.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = link.responseCode
            val body2 = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401 && path != "/auth/login") signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${body2.take(160)}")
            return JSONObject(body2.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    /** Multipart upload of a reference clip, with byte progress the sheet can show. */
    private fun uploadRef(src: File, label: String): JSONObject {
        val bound = "zxdub" + System.currentTimeMillis()
        // The file's own name goes to the server as a header value, so only a plain
        // ASCII extension survives: what the person called it stays in the sheet.
        val safe = "reference." + src.extension.lowercase().filter { it.isLetterOrDigit() }.take(4).ifBlank { "mp3" }
        val head = ("--$bound\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\n$label\r\n" +
            "--$bound\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safe\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").toByteArray()
        val tail = "\r\n--$bound--\r\n".toByteArray()
        val total = head.size + src.length() + tail.size
        val link = open("POST", "/voices/clone")
        try {
            link.doOutput = true
            link.setRequestProperty("Content-Type", "multipart/form-data; boundary=$bound")
            link.setFixedLengthStreamingMode(total)
            var sent = 0
            link.outputStream.use { out ->
                out.write(head); sent += head.size
                _ui.update { it.copy(uploadTotal = total.toInt(), uploaded = sent) }
                src.inputStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    var mark = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        sent += n
                        if (sent / STEP > mark / STEP) {                       // a few updates a second, not one per chunk
                            mark = sent
                            _ui.update { it.copy(uploaded = sent) }
                        }
                    }
                }
                out.write(tail)
                _ui.update { it.copy(uploaded = total.toInt()) }
            }
            val code = link.responseCode
            val body = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${body.take(160)}")
            return JSONObject(body.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    /** A small file into the cache (auditions never join the project's media bin). */
    private fun fetch(path: String, named: String): File {
        val app = getApplication<Application>()
        val target = File(app.cacheDir, named)
        if (target.isFile && target.length() > 0L) target.delete()
        val link = open("GET", path)
        try {
            val code = link.responseCode
            if (code == 401) signedOut()
            if (code !in 200..299) {
                val why = link.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("$code ${why.take(140)}")
            }
            link.inputStream.use { input -> target.outputStream().use { input.copyTo(it, 1 shl 16) } }
        } finally {
            link.disconnect()
        }
        if (target.length() <= 0L) {
            target.delete()
            throw IllegalStateException(text(R.string.aiDub_empty))
        }
        return target
    }

    /** Where the take lives: a name in the media bin, since it becomes project material. */
    private fun download(job: JSONObject, id: Long, wantSha: String): File {
        val app = getApplication<Application>().concat
        val named = job.optString("name").ifBlank { "aidub-$id.mp3" }
        val target = File(app.mediaDir, "${System.currentTimeMillis()}-${named.replace('/', '_')}")
        val link = open("GET", job.optString("url").ifBlank { "/voicejobs/$id/file" })
        try {
            val code = link.responseCode
            if (code !in 200..299) throw IllegalStateException("$code $named")
            link.inputStream.use { input -> target.outputStream().use { input.copyTo(it, 1 shl 20) } }
        } finally {
            link.disconnect()
        }
        if (target.length() <= 0L) {
            target.delete()
            throw IllegalStateException(text(R.string.aiDub_empty))
        }
        // Bytes the phone holds must be the bytes the server recorded - a silent mismatch
        // here would put someone else's take on the timeline.
        if (wantSha.isNotBlank() && !wantSha.equals(sha256(target), ignoreCase = true)) {
            target.delete()
            throw IllegalStateException(text(R.string.aiDub_badSha))
        }
        return target
    }

    private fun sha256(f: File): String {
        val d = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                d.update(buf, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    private fun signedOut() {
        prefs.edit().remove(KEY_TOKEN).apply()
        _ui.update { it.copy(signedIn = false) }
    }

}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiDubSheet(dub: AiDubViewModel, editor: EditorViewModel, onDismiss: () -> Unit) {
    val ui by dub.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { dub.restore() }
    val pickRef = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { dub.setRef(it) }
    }
    val close = {
        dub.detach()
        onDismiss()
    }

    ToolPanel(stringResource(R.string.aiDub_title), onClose = close, scroll = false, padding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).imePadding().heightIn(max = 620.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }

            if (!ui.signedIn) {
                SectionLabel(stringResource(R.string.aiDub_server))
                OutlinedTextField(
                    value = ui.base,
                    onValueChange = dub::setBase,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !ui.busy,
                )
                OutlinedTextField(
                    value = ui.username,
                    onValueChange = dub::setUser,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.aiDub_username)) },
                    singleLine = true,
                    enabled = !ui.busy,
                )
                OutlinedTextField(
                    value = ui.password,
                    onValueChange = dub::setPass,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.aiDub_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                    singleLine = true,
                    enabled = !ui.busy,
                )
                Button(onClick = dub::signIn, enabled = !ui.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.aiDub_signIn))
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionLabel(stringResource(R.string.aiDub_voice))
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(onClick = dub::loadVoices, enabled = !ui.running) {
                        Text(stringResource(R.string.aiDub_refresh))
                    }
                }
                if (ui.system.isNotEmpty()) {
                    SectionLabel(stringResource(R.string.aiDub_system))
                    VoiceChips(ui.system, ui.voice, dub::chooseVoice)
                }
                if (ui.mine.isNotEmpty()) {
                    SectionLabel(stringResource(R.string.aiDub_mine))
                    VoiceChips(ui.mine, ui.voice, dub::chooseVoice)
                }
                val chosen = ui.voices.firstOrNull { it.id == ui.voice }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { dub.audition(false) },
                        enabled = chosen != null && !ui.running && !ui.auditioning,
                    ) { Text(stringResource(if (ui.playing) R.string.aiDub_stop else R.string.aiDub_audition)) }
                    OutlinedButton(
                        onClick = { dub.audition(true) },
                        enabled = chosen != null && !ui.running && !ui.auditioning && ui.text.isNotBlank(),
                    ) { Text(stringResource(R.string.aiDub_auditionLine)) }
                    if (ui.auditioning) Text(stringResource(R.string.aiDub_making), color = Palette.muted, fontSize = 11.sp)
                }

                OutlinedTextField(
                    value = ui.text,
                    onValueChange = dub::setText,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.aiDub_hint)) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    minLines = 3,
                    maxLines = 8,
                    enabled = !ui.running,
                )
                chosen?.note?.takeIf { it.isNotBlank() }?.let { Text(it, color = Palette.muted, fontSize = 11.sp) }

                if (ui.running) {
                    JobProgress(ui.stage, ui.fraction)
                    OutlinedButton(onClick = dub::cancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.common_cancel)) }
                } else {
                    Button(
                        onClick = { dub.generate(editor) },
                        enabled = ui.text.isNotBlank() && ui.voice != 0L,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.aiDub_submit)) }
                }
                ui.said.takeIf { it.isNotBlank() }?.let { Text(it, color = ConcatColors.green, fontSize = 11.sp) }

                Spacer(Modifier.heightIn(min = 0.dp))
                SectionLabel(stringResource(R.string.aiDub_newVoice))
                Text(stringResource(R.string.aiDub_refHint), color = Palette.muted, fontSize = 11.sp)
                OutlinedTextField(
                    value = ui.cloneName,
                    onValueChange = dub::setCloneName,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.aiDub_nameHint)) },
                    singleLine = true,
                    enabled = !ui.cloning,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { pickRef.launch(arrayOf("audio/*", "video/*")) },
                        enabled = !ui.cloning,
                    ) { Text(stringResource(R.string.aiDub_pickRef)) }
                    Text(
                        ui.refName.ifBlank { stringResource(R.string.aiDub_noRef) },
                        color = if (ui.refPath.isBlank()) Palette.muted else Palette.text,
                        fontSize = 11.sp,
                    )
                }
                if (ui.cloning) {
                    val f = if (ui.uploadTotal > 0) ui.uploaded.toFloat() / ui.uploadTotal else 0f
                    JobProgress(stringResource(R.string.aiDub_uploading, (f * 100).toInt()), f)
                } else {
                    Button(onClick = dub::clone, enabled = ui.refPath.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.aiDub_cloneSubmit))
                    }
                }
                OutlinedButton(onClick = dub::importAccount, enabled = !ui.running, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.aiDub_import))
                }
                Text(stringResource(R.string.aiDub_takesAWhile), color = Palette.muted, fontSize = 11.sp)
                OutlinedButton(onClick = dub::signOut, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.aiDub_signOut)) }
            }
            Spacer(Modifier.navigationBarsPadding().padding(bottom = 8.dp))
        }
    }
}

/** One row of voices; a clone that is still building reads as unfinished rather than being hidden. */
@Composable
private fun VoiceChips(voices: List<AiVoice>, selected: Long, onSelect: (Long) -> Unit) {
    ChoiceChips(voices.map { it.id }, selected, { id ->
        val v = voices.firstOrNull { it.id == id }
        (v?.name ?: id.toString()) + if (v?.status == "building") " …" else ""
    }, onSelect)
}
