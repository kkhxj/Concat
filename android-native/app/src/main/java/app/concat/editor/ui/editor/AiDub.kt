// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
import app.concat.editor.R
import app.concat.editor.concat
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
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

/** The voice library as the phone sees it: a name to pick and one line about it. */
data class AiVoice(val id: Long, val name: String, val note: String)

/**
 * Where AI dubbing comes from. The server is the platform's own `/zxapi`, so
 * signing in is the same account the reviewers already use in a browser - no
 * second set of credentials to keep, and nothing secret baked into the build.
 */
private const val DEFAULT_BASE = "https://runningcomfy.com/zxapi"
private const val PREFS = "aidub"
private const val KEY_BASE = "base"
private const val KEY_TOKEN = "token"

data class AiDubUi(
    val base: String = DEFAULT_BASE,
    val signedIn: Boolean = false,
    val username: String = "",
    val password: String = "",
    val busy: Boolean = false,
    val voices: List<AiVoice> = emptyList(),
    val voice: Long = 0,
    val text: String = "",
    val running: Boolean = false,
    val stage: String = "",
    val fraction: Float = 0f,
    val error: String? = null,
)

/**
 * Text typed here, a voice from the library chosen there, and the server
 * reads it: a job is submitted, polled until it is ready, the audio pulled
 * down, and placed at the playhead exactly as a recording or a read-aloud is.
 *
 * The clip is not instant - the voice is a cloned model that may be waking a
 * machine up - so the panel says what phase it is in and keeps going when the
 * sheet closes. What was submitted still lands.
 */
class AiDubViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(AiDubUi(signedIn = !token().isBlank()))
    val ui: StateFlow<AiDubUi> = _ui
    private var editor: EditorViewModel? = null
    private var at = 0.0
    private var poll: kotlinx.coroutines.Job? = null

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
    fun chooseVoice(id: Long) = _ui.update { it.copy(voice = id) }

    /** The reviewer's own account, same as the web: the token is only kept on this device. */
    fun signIn() {
        val now = _ui.value
        if (now.username.isBlank() || now.password.isBlank() || now.busy) return
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val body = io { post("/auth/login", JSONObject().put("username", now.username).put("password", now.password)) }
                val jwt = body.optString("token")
                if (jwt.isBlank()) throw IllegalStateException(getApplication<Application>().getString(R.string.aiDub_badLogin))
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
        prefs.edit().remove(KEY_TOKEN).apply()
        poll?.cancel()
        poll = null
        _ui.update { AiDubUi(base = it.base) }
    }

    fun loadVoices() {
        viewModelScope.launch {
            try {
                val got = io { get("/voices") }
                val rows = got.optJSONArray("voices") ?: JSONArray()
                val list = ArrayList<AiVoice>(rows.length())
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    list += AiVoice(row.optLong("id"), row.optString("name"), row.optString("note"))
                }
                _ui.update {
                    it.copy(
                        voices = list,
                        voice = if (list.any { v -> v.id == it.voice }) it.voice else list.firstOrNull()?.id ?: 0,
                        error = if (list.isEmpty()) getApplication<Application>().getString(R.string.aiDub_noVoices) else null,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(error = handle(error)) }
            }
        }
    }

    /** Submit the script, wait for the take, drop it on the track at the playhead. */
    fun generate(editor: EditorViewModel) {
        val now = _ui.value
        if (now.running || now.text.isBlank() || now.voice == 0L) return
        this.editor = editor
        at = editor.ui.value.position
        _ui.update { it.copy(running = true, stage = getApplication<Application>().getString(R.string.aiDub_queued), fraction = 0f, error = null) }
        poll = viewModelScope.launch {
            try {
                val made = io {
                    post(
                        "/voicejobs",
                        JSONObject().put("voiceId", now.voice).put("text", now.text.trim()),
                    )
                }
                val id = made.optLong("id")
                if (id <= 0) throw IllegalStateException(getApplication<Application>().getString(R.string.aiDub_didNotStart))
                var seen = 0.0
                while (true) {
                    delay(3_000)
                    val job = io { get("/voicejobs/$id") }
                    when (job.optString("status")) {
                        "ready" -> {
                            val file = io { download(job, id) }
                            _ui.update { it.copy(running = false, text = "", stage = "", fraction = 0f) }
                            editor.placeSound(
                                file.absolutePath, at,
                                getApplication<Application>().getString(R.string.aiDub_title),
                            )
                            return@launch
                        }
                        "failed" -> throw IllegalStateException(
                            job.optString("err").ifBlank { getApplication<Application>().getString(R.string.phoneJobs_didNotWork) },
                        )
                        else -> {
                            seen += 3.0
                            if (seen > MAX_WAIT_SECONDS) throw IllegalStateException(getApplication<Application>().getString(R.string.aiDub_tooSlow))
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
    fun detach() = Unit

    // -- the wire --

    private fun open(method: String, path: String): HttpURLConnection {
        val link = URL(if (path.startsWith("http")) path else baseUrl() + path).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 60_000
        link.instanceFollowRedirects = true
        if (!path.startsWith("http")) token().takeIf { it.isNotBlank() }?.let { link.setRequestProperty("Authorization", "Bearer $it") }
        return link
    }

    private fun get(path: String): JSONObject {
        val link = open("GET", path)
        try {
            val code = link.responseCode
            val text = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${text.take(160)}")
            return JSONObject(text)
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
            val text = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401 && path != "/auth/login") signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${text.take(160)}")
            return JSONObject(text.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    /** Where the take lives: a link straight to storage is the server not being a file pipe. */
    private fun download(job: JSONObject, id: Long): File {
        val app = getApplication<Application>().concat
        val named = job.optString("name").ifBlank { "aidub-$id.wav" }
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
            throw IllegalStateException(app.getString(R.string.aiDub_empty))
        }
        return target
    }

    private fun signedOut() {
        prefs.edit().remove(KEY_TOKEN).apply()
        _ui.update { it.copy(signedIn = false) }
    }

    companion object {
        /** A generation that has not moved in this long is not coming. */
        private const val MAX_WAIT_SECONDS = 40 * 60.0
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiDubSheet(dub: AiDubViewModel, editor: EditorViewModel, onDismiss: () -> Unit) {
    val ui by dub.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { dub.restore() }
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionLabel(stringResource(R.string.aiDub_voice))
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(onClick = dub::loadVoices, enabled = !ui.running) { Text(stringResource(R.string.aiDub_refresh)) }
                }
                ChoiceChips(ui.voices.map { voice -> voice.id }, ui.voice,
                    { id -> ui.voices.firstOrNull { voice -> voice.id == id }?.name ?: id.toString() }, dub::chooseVoice)
                ui.voices.firstOrNull { it.id == ui.voice }?.note?.takeIf { it.isNotBlank() }
                    ?.let { Text(it, color = Palette.muted, fontSize = 11.sp) }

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
                Text(stringResource(R.string.aiDub_takesAWhile), color = Palette.muted, fontSize = 11.sp)
                OutlinedButton(onClick = dub::signOut, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.aiDub_signOut)) }
            }
            Spacer(Modifier.navigationBarsPadding().padding(bottom = 8.dp))
        }
    }
}
