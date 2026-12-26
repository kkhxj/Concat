// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import app.concat.editor.R
import app.concat.editor.api.ZxAuth
import app.concat.editor.concat
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A link the platform fetched, as the phone lists it. */
data class GrabRow(
    val id: Long,
    val url: String,
    val channel: String,
    val status: String,
    val stage: String,
    val pct: Int,
)

data class GrabUi(
    val signedIn: Boolean = false,
    val account: String = "",
    val url: String = "",
    val title: String = "",
    /** A job is being followed on the platform. */
    val waiting: Boolean = false,
    /** Its bytes are coming to the phone. */
    val saving: Boolean = false,
    val stage: String = "",
    val fraction: Float = 0f,
    val error: String? = null,
    val said: String = "",
    val rows: List<GrabRow> = emptyList(),
) {
    val busy: Boolean get() = waiting || saving
}

/**
 * Paste a link, the platform fetches it, the clip lands in the project (12-18).
 *
 * The phone does not talk to TikTok or Bilibili itself: the platform's own
 * `POST /api/grab` does the fetching (it has yt-dlp, the merges of picture and
 * sound tracks, and the size/disk/queue gates), the job is polled the same way
 * the dubbing panel polls its takes, and only when the platform says `ready`
 * does the phone pull the bytes through `/api/media/{id}`.
 *
 * Two things this sheet insists on:
 *  - a rejection is shown as the platform's own sentence, never as a code -
 *    "小红书要登录 Cookie" tells a person what to do, "HTTP 400" does not;
 *  - the bytes that land are checked against what the platform recorded for
 *    them, because material that silently is not what the library says it is
 *    would go onto the timeline and be cut as if it were.
 */
class ZxGrabViewModel(application: Application) : AndroidViewModel(application) {
    private val _ui = MutableStateFlow(GrabUi(signedIn = ZxAuth.token().isNotBlank(), account = ZxAuth.account()))
    val ui: StateFlow<GrabUi> = _ui
    private var poll: Job? = null

    /** What the panel asks the platform for: 8 s apart would leave a person staring at a still screen. */
    private companion object {
        /** A fetch that has not answered in this long is not coming (a 20 MB clip takes seconds). */
        const val MAX_WAIT_SECONDS = 900.0
        const val POLL_MS = 1_500L
        /** Byte progress moves the bar this much between one figure and the next. */
        const val STEP = 1_000_000L
    }

    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    fun restore() {
        _ui.update { it.copy(signedIn = ZxAuth.token().isNotBlank(), account = ZxAuth.account()) }
        refresh()
    }

    fun setUrl(value: String) = _ui.update { it.copy(url = value, error = null) }
    fun setTitle(value: String) = _ui.update { it.copy(title = value) }

    /** The links this device sent, newest first - the failed ones stay visible with their reason. */
    fun refresh() {
        if (poll != null) return
        viewModelScope.launch {
            runCatching { io { array("/grab?limit=6") } }.onSuccess { rows ->
                val list = mutableListOf<GrabRow>()
                for (i in 0 until rows.length()) {
                    val o = rows.optJSONObject(i) ?: continue
                    list += GrabRow(
                        o.optLong("id"),
                        o.optString("url"),
                        o.optString("channelName").ifBlank { o.optString("channel") },
                        o.optString("status"),
                        o.optString("stage"),
                        o.optInt("pct"),
                    )
                }
                _ui.update { it.copy(rows = list) }
            }
        }
    }

    /** Send the link, follow the job, and when the platform has it, bring it in. */
    fun start(editor: EditorViewModel) {
        val now = _ui.value
        if (now.busy) return
        val link = now.url.trim()
        if (link.isEmpty()) return
        val label = now.title.trim()
        _ui.update { it.copy(waiting = true, stage = text(R.string.grab_queued), fraction = 0f, error = null, said = "") }
        poll = viewModelScope.launch {
            val began = System.currentTimeMillis()
            var id = 0L
            try {
                val body = JSONObject().put("url", link).put("title", label)
                val made = io { post("/grab", body) }
                id = made.optLong("id")
                if (id <= 0) throw IllegalStateException(made.optString("err").ifBlank { text(R.string.grab_didNotStart) })
                while (true) {
                    delay(POLL_MS)
                    val job = io { get("/grab/$id") }
                    when (job.optString("status")) {
                        "ready", "existing" -> {
                            val video = job.optLong("videoId")
                            if (video <= 0) throw IllegalStateException(text(R.string.grab_noFile))
                            _ui.update { it.copy(waiting = false, saving = true, stage = text(R.string.grab_saving), fraction = 0f) }
                            val file = io { pull(video, job.optString("sha256"), job.optLong("sizeBytes")) }
                            val secs = (System.currentTimeMillis() - began) / 1000.0
                            editor.placeFetched(file.absolutePath, label.ifBlank { text(R.string.grab_title) })
                            _ui.update {
                                it.copy(
                                    saving = false, waiting = false, stage = "", fraction = 0f, url = "", title = "",
                                    said = text(R.string.grab_done, "%.1f".format(secs), file.length() / 1048576),
                                )
                            }
                            return@launch
                        }
                        "failed", "canceled" -> throw IllegalStateException(
                            job.optString("err").ifBlank {
                                text(if (job.optString("status") == "canceled") R.string.grab_canceled else R.string.grab_failed)
                            },
                        )
                        else -> {
                            if ((System.currentTimeMillis() - began) / 1000.0 > MAX_WAIT_SECONDS)
                                throw IllegalStateException(text(R.string.grab_tooSlow))
                            _ui.update {
                                it.copy(
                                    stage = job.optString("stage").ifBlank { job.optString("status") },
                                    fraction = job.optInt("pct") / 100f,
                                )
                            }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(waiting = false, saving = false, stage = "", fraction = 0f, error = show(error)) }
            } finally {
                poll = null
                refresh()
            }
        }
    }

    /** Stop following the job here. The platform's own fetch is stopped by [stopJob]. */
    fun cancel() {
        poll?.cancel()
        poll = null
        _ui.update { it.copy(waiting = false, saving = false, stage = "", fraction = 0f) }
    }

    /** Tell the platform to drop a job it is still working on, and delete what it had got. */
    fun stopJob(id: Long) {
        viewModelScope.launch {
            runCatching { io { post("/grab/$id/cancel", JSONObject()) } }
                .onFailure { why -> _ui.update { state -> state.copy(error = show(why)) } }
            refreshNow()
        }
    }

    private suspend fun refreshNow() {
        runCatching {
            val rows = io { array("/grab?limit=6") }
            val list = mutableListOf<GrabRow>()
            for (i in 0 until rows.length()) {
                val o = rows.optJSONObject(i) ?: continue
                list += GrabRow(
                    o.optLong("id"), o.optString("url"),
                    o.optString("channelName").ifBlank { o.optString("channel") },
                    o.optString("status"), o.optString("stage"), o.optInt("pct"),
                )
            }
            _ui.update { it.copy(rows = list) }
        }
    }

    /**
     * The clip's bytes, into the project's own media bin, with the shape the
     * engine expects: one file per import, named so two of them never collide.
     */
    private fun pull(video: Long, wantSha: String, wantSize: Long): File {
        val app = getApplication<Application>().concat
        val target = File(app.mediaDir, "link-$video-${System.currentTimeMillis()}.mp4")
        if (target.isFile) target.delete()
        val link = open("GET", "/media/$video")
        try {
            val code = link.responseCode
            if (code == 401) signedOut()
            if (code !in 200..299) {
                val why = link.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("$code ${why.take(140)}")
            }
            val total = if (wantSize > 0) wantSize else link.contentLengthLong
            var got = 0L
            var mark = 0L
            link.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        got += n
                        if (total > 0 && got - mark >= STEP) {
                            mark = got
                            val done = got
                            _ui.update { it.copy(fraction = (done.toDouble() / total).toFloat().coerceIn(0f, 1f)) }
                        }
                    }
                }
            }
        } finally {
            link.disconnect()
        }
        if (target.length() <= 0L) {
            target.delete()
            throw IllegalStateException(text(R.string.grab_empty))
        }
        if (wantSha.isNotBlank() && !wantSha.equals(sha256(target), ignoreCase = true)) {
            target.delete()
            throw IllegalStateException(text(R.string.grab_badSha))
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

    fun detach() = Unit

    // -- the wire, the same shape the dubbing panel uses --

    private fun open(method: String, path: String): HttpURLConnection {
        val link = URL(ZxAuth.baseUrl() + path).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 120_000
        link.instanceFollowRedirects = true
        ZxAuth.token().takeIf { it.isNotBlank() }?.let { link.setRequestProperty("Authorization", "Bearer $it") }
        return link
    }

    private fun get(path: String): JSONObject {
        val link = open("GET", path)
        try {
            val code = link.responseCode
            val body = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${reject(body)}")
            return JSONObject(body)
        } finally {
            link.disconnect()
        }
    }

    /** The array `/grab` answers with; every other call answers with an object. */
    private fun array(path: String): JSONArray {
        val link = open("GET", path)
        try {
            val code = link.responseCode
            val body = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${reject(body)}")
            return JSONArray(body.ifBlank { "[]" })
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
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${reject(text)}")
            return JSONObject(text.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    /**
     * The platform's own sentence, or nothing. A body that is not the JSON error
     * the API promised (an nginx page, a proxy timeout) says nothing useful, so it
     * is dropped rather than shown as a wall of markup.
     */
    private fun reject(body: String): String = runCatching { JSONObject(body).optString("err") }.getOrNull().orEmpty()

    private fun show(error: Throwable): String {
        val said = error.message.orEmpty()
        val why = said.substringAfter(' ').trim()
        return if (why.isNotBlank() && !why.startsWith("<")) why else text(R.string.grab_failed)
    }

    private fun signedOut() {
        ZxAuth.drop()
        _ui.update { it.copy(signedIn = false) }
    }

    private fun text(id: Int): String = getApplication<Application>().getString(id)
    private fun text(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)
}

/** Which way the 媒体 tool goes: the phone's own files, or a link the platform fetches. */
@Composable
fun MediaChoiceSheet(
    onLocal: () -> Unit,
    onLink: () -> Unit,
    onClose: () -> Unit,
    // 12-26 人令：口播项目在**这个入口**就分成三条路（0=链接 1=手机视频 2=手写稿），
    // 选完进向导直接是该模式的界面——⛔统一「一键生成」进去再二级选。
    onWizMode: ((Int) -> Unit)? = null,
) {
    ToolPanel(stringResource(R.string.grab_choose), onClose = onClose, scroll = false) {
        if (onWizMode != null) {
            Text("数字人口播：先选稿子从哪来", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Button(onClick = { onWizMode(0) }, modifier = Modifier.fillMaxWidth()) { Text("贴抖音链接 · 下载并听写成稿") }
            Button(onClick = { onWizMode(1) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) { Text("从手机相册选视频 · 自动听写") }
            OutlinedButton(onClick = { onWizMode(2) }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) { Text("自己写口播稿") }
            Text("选一条路，进去就是干净的一屏；配音、场景、生成后面一步步来。", color = Palette.muted, fontSize = 11.sp)
        } else {
            Button(onClick = onLocal, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.grab_fromPhone)) }
            OutlinedButton(onClick = onLink, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.grab_fromLink)) }
            Text(stringResource(R.string.grab_chooseHint), color = Palette.muted, fontSize = 11.sp)
        }
    }
}

@Composable
fun LinkGrabSheet(grab: ZxGrabViewModel, editor: EditorViewModel, onDismiss: () -> Unit) {
    val ui by grab.ui.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { grab.restore() }
    val close = {
        grab.detach()
        onDismiss()
    }
    ToolPanel(stringResource(R.string.grab_title), onClose = close, scroll = false, padding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).imePadding().heightIn(max = 620.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.login_signedAs, ui.account.ifBlank { "—" }),
                color = Palette.muted,
                fontSize = 11.sp,
            )
            Text(stringResource(R.string.grab_hint), color = Palette.muted, fontSize = 11.sp)
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }

            OutlinedTextField(
                value = ui.url,
                onValueChange = grab::setUrl,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.grab_urlHint)) },
                singleLine = true,
                enabled = !ui.busy,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Go,
                ),
            )
            OutlinedTextField(
                value = ui.title,
                onValueChange = grab::setTitle,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.grab_nameHint)) },
                singleLine = true,
                enabled = !ui.busy,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )

            if (ui.busy) {
                JobProgress(ui.stage, ui.fraction)
                OutlinedButton(onClick = grab::cancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.grab_stopWatch)) }
            } else {
                Button(onClick = { grab.start(editor) }, enabled = ui.url.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.grab_submit))
                }
            }
            ui.said.takeIf { it.isNotBlank() }?.let { Text(it, color = ConcatColors.green, fontSize = 11.sp) }

            if (ui.rows.isNotEmpty()) {
                SectionLabel(stringResource(R.string.grab_mine))
                ui.rows.forEach { row ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(rowLabel(row, ui), color = rowColor(row), fontSize = 11.sp, modifier = Modifier.width(86.dp))
                        Text(
                            "${row.channel} · ${row.url}",
                            color = Palette.muted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            modifier = Modifier.weight(1f),
                        )
                        if (row.status == "running" || row.status == "queued") {
                            OutlinedButton(onClick = { grab.stopJob(row.id) }) { Text(stringResource(R.string.common_cancel)) }
                        }
                    }
                }
            }
            Text(stringResource(R.string.grab_platforms), color = Palette.muted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun rowLabel(row: GrabRow, ui: GrabUi): String {
    val base = when (row.status) {
        "queued" -> stringResource(R.string.grab_queued)
        "running" -> stringResource(R.string.grab_working)
        "ready" -> stringResource(R.string.grab_ready)
        "existing" -> stringResource(R.string.grab_existing)
        "failed" -> stringResource(R.string.grab_failed)
        "canceled" -> stringResource(R.string.grab_canceled)
        else -> row.status
    }
    return if (row.status == "running" && row.pct > 0) "$base ${row.pct}%" else base
}

@Composable
private fun rowColor(row: GrabRow) = when (row.status) {
    "ready", "existing" -> ConcatColors.green
    "failed", "canceled" -> ConcatColors.warn
    else -> Palette.muted
}
