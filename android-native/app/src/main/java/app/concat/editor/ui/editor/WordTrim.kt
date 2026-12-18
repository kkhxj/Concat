// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import app.concat.editor.R
import app.concat.editor.api.Clip
import app.concat.editor.api.ProjectView
import app.concat.editor.api.ZxAuth
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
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

/** One tapped-able block of the transcript, with both rulers the platform keeps: seconds and frames. */
data class WordChip(val index: Int, val text: String, val from: Double, val to: Double)

data class WordTrimUi(
    val signedIn: Boolean = false,
    /** Looking for this clip's transcript on the platform. */
    val hunting: Boolean = false,
    /**
     * `done` / `none` (never transcribed) / `running` / `failed` / `missing` (the platform
     * does not hold this file) / `gone` (a link clip whose row vanished) / `silent`
     * (transcribed, nothing spoken) / `local` (no file to ask about) / `signedout`.
     */
    val status: String = "",
    val chips: List<WordChip> = emptyList(),
    val fps: Double = 0.0,
    val length: Double = 0.0,
    val error: String? = null,
    /** The bytes on their way up to the platform: done and total. */
    val uploaded: Pair<Long, Long>? = null,
    /** The picked window: two of the transcript's blocks, or none. */
    val first: WordChip? = null,
    val last: WordChip? = null,
) {
    val ready: Boolean get() = status == "done" && chips.isNotEmpty()
    val busy: Boolean get() = hunting || status == "running" || status == "uploading"
    val picked: Boolean get() = first != null && last != null
}

/**
 * Cutting a clip by its own words (12-18): the platform's word-level transcript is
 * pulled for this clip's file, a person taps the first and the last word they want to
 * keep, and the timeline's window moves there.
 *
 * Why words at all, when the timeline already drags: on a spoken clip the rough cut is
 * a decision about *what is said*, and dragging to it means watching the clip and
 * remembering. The words carry the meaning; the drag stays for the last few frames.
 * This panel only ever moves the clip's window, never its place on the lane, so a sound
 * track aligned by hand is not shoved about.
 *
 * Which file it is, the platform decides, not a name: the file's own SHA-256. A clip
 * fetched from a link also keeps `link-<videos.id>-…` in its name, which is the cheapest
 * answer and is tried first, but anything renamed or re-copied falls back to the digest,
 * and only the digest says "the same bytes the library holds".
 */
class WordTrimViewModel(application: Application) : AndroidViewModel(application) {
    private val _ui = MutableStateFlow(WordTrimUi(signedIn = ZxAuth.token().isNotBlank()))
    val ui: StateFlow<WordTrimUi> = _ui
    private var poll: Job? = null

    /** What the panel found, so a follow-up ask is about the same material. */
    private var platformId: Long = 0
    private var fileSha: String = ""

    private companion object {
        const val POLL_MS = 2_000L
        /** A transcription that has not answered in this long is not coming. */
        const val MAX_WAIT_SECONDS = 420.0
        const val STEP = 1_000_000L
        /** Uploading a bigger file than this over a phone line would outlast the person's patience. */
        const val MAX_UPLOAD_BYTES = 300L * 1048576
    }

    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    /** The panel opened on [clip]: ask the platform what it knows about this file. */
    fun load(view: ProjectView, clip: Clip) {
        _ui.update { WordTrimUi(signedIn = ZxAuth.token().isNotBlank(), hunting = true) }
        platformId = 0
        fileSha = ""
        poll?.cancel()
        if (ZxAuth.token().isBlank()) {
            _ui.update { it.copy(hunting = false, status = "signedout") }
            return
        }
        val file = view.media.firstOrNull { it.id == clip.mediaId }?.path?.let(::File)
        if (file == null || !file.isFile) {
            _ui.update { it.copy(hunting = false, status = "local") }
            return
        }
        poll = viewModelScope.launch {
            val quick = Regex("link-(\\d+)-").find(file.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (quick > 0L) {
                platformId = quick
                if (ask("video=$quick")) return@launch
            }
            val sha = runCatching { io { sha256(file) } }.getOrElse {
                if (it is CancellationException) throw it
                ""
            }
            if (sha.isNotBlank()) {
                fileSha = sha
                if (ask("sha=$sha")) return@launch
            }
            _ui.update { it.copy(hunting = false, status = if (quick > 0L) "gone" else "missing") }
        }
    }

    /** One GET on the platform; true when it answered with a window this clip can be cut to. */
    private suspend fun ask(query: String): Boolean {
        val answer = runCatching { io { get("/words?$query") } }.getOrElse { why ->
            if (why is CancellationException) throw why
            _ui.update { it.copy(hunting = false, status = "failed", error = show(why)) }
            return false
        }
        if (answer.optLong("videoId", 0L) > 0) platformId = answer.optLong("videoId")
        val chips = chipsOf(answer.optJSONArray("words"))
        if (answer.optBoolean("ready")) {
            _ui.update {
                it.copy(
                    hunting = false,
                    status = if (chips.isEmpty()) "silent" else "done",
                    chips = chips,
                    fps = answer.optDouble("fps", 0.0).takeIf { f -> f > 0 } ?: it.fps,
                    length = answer.optDouble("duration", 0.0).takeIf { d -> d > 0 } ?: it.length,
                    error = null,
                )
            }
            return true
        }
        val status = answer.optString("status").ifBlank { "none" }
        _ui.update {
            it.copy(
                hunting = false,
                status = status,
                error = answer.optString("err").takeIf { e -> e.isNotBlank() },
            )
        }
        // Material that came in through a link is being read automatically (the platform
        // kicks ASR at ingest), so "running" means: watch, do not ask the person to do it.
        if (status == "running") follow()
        return false
    }

    /** Ask the platform to read this clip's sound and write the words back. */
    fun transcribe() {
        if (platformId <= 0 && fileSha.isBlank()) return
        _ui.update { it.copy(status = "running", error = null) }
        viewModelScope.launch {
            val body = JSONObject().apply {
                if (platformId > 0) put("video", platformId) else put("sha", fileSha)
            }
            runCatching { io { post("/words", body) } }
                .onSuccess { follow() }
                .onFailure { why ->
                    if (why is CancellationException) throw why
                    _ui.update { it.copy(status = "failed", error = show(why)) }
                }
        }
    }

    /**
     * This clip's file onto the platform, so its words can be read: the same bytes the
     * phone holds. Material a person shot on the phone has a transcript nowhere else,
     * and a rough cut by words needs one.
     */
    fun uploadAndRead(file: File) {
        if (!file.isFile) {
            _ui.update { it.copy(status = "local") }
            return
        }
        if (file.length() > MAX_UPLOAD_BYTES) {
            _ui.update { it.copy(status = "failed", error = text(R.string.wordTrim_tooBig)) }
            return
        }
        _ui.update { it.copy(status = "uploading", uploaded = 0L to file.length(), error = null) }
        viewModelScope.launch {
            val answer = runCatching { io { upload(file) } }.getOrElse { why ->
                if (why is CancellationException) throw why
                _ui.update { it.copy(uploaded = null, status = "failed", error = show(why)) }
                return@launch
            }
            val video = answer.optJSONObject("video") ?: JSONObject()
            if (video.optLong("id", 0L) > 0) platformId = video.optLong("id")
            val sha = video.optString("file_sha256").takeIf { it.matches(Regex("[0-9a-f]{64}")) }.orEmpty()
            if (sha.isNotBlank()) fileSha = sha
            _ui.update { it.copy(uploaded = null, status = "running") }
            follow()
        }
    }

    /** The platform is working on it: ask again every couple of seconds until it is not. */
    private fun follow() {
        poll?.cancel()
        val query = when {
            platformId > 0 -> "video=$platformId"
            fileSha.isNotBlank() -> "sha=$fileSha"
            else -> return
        }
        val began = System.currentTimeMillis()
        poll = viewModelScope.launch {
            while (true) {
                delay(POLL_MS)
                val answer = runCatching { io { get("/words?$query") } }.getOrNull() ?: continue
                val chips = chipsOf(answer.optJSONArray("words"))
                if (answer.optBoolean("ready")) {
                    _ui.update {
                        it.copy(
                            status = if (chips.isEmpty()) "silent" else "done",
                            chips = chips,
                            fps = answer.optDouble("fps", 0.0).takeIf { f -> f > 0 } ?: it.fps,
                            length = answer.optDouble("duration", 0.0).takeIf { d -> d > 0 } ?: it.length,
                        )
                    }
                    return@launch
                }
                if (answer.optString("status") == "failed") {
                    _ui.update {
                        it.copy(status = "failed", error = answer.optString("err").ifBlank { null })
                    }
                    return@launch
                }
                if ((System.currentTimeMillis() - began) / 1000.0 > MAX_WAIT_SECONDS) {
                    _ui.update { it.copy(status = "failed", error = text(R.string.wordTrim_tooSlow)) }
                    return@launch
                }
            }
        }
    }

    /** Tap a block: the first tap is where the cut starts, the second where it ends, the third starts again. */
    fun tap(chip: WordChip) = _ui.update {
        val a = it.first
        val b = it.last
        when {
            a == null -> it.copy(first = chip)
            b == null -> if (chip.index == a.index) it.copy(first = null) else it.copy(last = chip)
            else -> it.copy(first = chip, last = null)
        }
    }

    fun clear() = _ui.update { it.copy(first = null, last = null) }

    /** The picked window in seconds along the file: what [EditorViewModel.trimWindow] takes. */
    fun window(): Pair<Double, Double>? {
        val s = _ui.value
        val a = s.first ?: return null
        val b = s.last ?: return null
        val low = if (a.index <= b.index) a else b
        val high = if (a.index <= b.index) b else a
        val from = low.from.coerceAtLeast(0.0)
        val to = (if (high.to > high.from) high.to else high.from).coerceAtLeast(from + 0.05)
        return from to to
    }

    /** What the pick would do to this clip, said back before it is done. */
    fun describe(clip: Clip): String {
        val w = window() ?: return ""
        val rate = clip.speed.coerceAtLeast(1e-6)
        val fps = _ui.value.fps
        val frames = if (fps > 0) "%d-%d".format(Math.round(w.first * fps), Math.round(w.second * fps)) else "-"
        return text(R.string.wordTrim_window, "%.2f".format(w.first), "%.2f".format(w.second), "%.2f".format((w.second - w.first) / rate), frames)
    }

    /** What this clip reads now, in the file's own seconds, so a pick can be seen against it. */
    fun currentWindow(clip: Clip): String {
        val rate = clip.speed.coerceAtLeast(1e-6)
        val to = clip.sourceStart + clip.duration * rate
        val all = if (_ui.value.length > 0) "%.2f".format(_ui.value.length) else "-"
        return text(R.string.wordTrim_current, "%.2f".format(clip.sourceStart), "%.2f".format(to), all)
    }

    fun stop() {
        poll?.cancel()
        poll = null
    }

    fun detach() = stop()

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    // -- the wire, the shape the link panel uses --

    private fun chipsOf(array: JSONArray?): List<WordChip> {
        if (array == null) return emptyList()
        val out = ArrayList<WordChip>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val said = o.optString("t")
            if (said.isBlank()) continue
            out += WordChip(
                index = o.optInt("i", i),
                text = said,
                from = o.optDouble("a", 0.0).coerceAtLeast(0.0),
                to = o.optDouble("b", 0.0).coerceAtLeast(0.0),
            )
        }
        return out
    }

    private fun open(method: String, path: String): HttpURLConnection {
        val link = URL(ZxAuth.baseUrl() + path).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 60_000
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

    /** The clip's bytes as the platform stores them: `/api/videos/upload`, with byte progress. */
    private fun upload(src: File): JSONObject {
        val bound = "zxword" + System.currentTimeMillis()
        val safe = src.name.filter { it.isLetterOrDigit() || it == '.' || it == '-' }.take(60).ifBlank { "clip.mp4" }
        val head = ("--$bound\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safe\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").toByteArray()
        val tail = "\r\n--$bound--\r\n".toByteArray()
        val total = head.size + src.length() + tail.size
        val link = open("POST", "/videos/upload")
        try {
            link.doOutput = true
            link.setRequestProperty("Content-Type", "multipart/form-data; boundary=$bound")
            link.setFixedLengthStreamingMode(total)
            var sent = 0L
            link.outputStream.use { out ->
                out.write(head)
                sent += head.size
                src.inputStream().use { input ->
                    val buf = ByteArray(1 shl 16)
                    var mark = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        sent += n
                        if (sent - mark >= STEP) {
                            mark = sent
                            val now = sent
                            _ui.update { it.copy(uploaded = now to total) }
                        }
                    }
                }
                out.write(tail)
            }
            val code = link.responseCode
            val body = (if (code in 200..299) link.inputStream else link.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${reject(body)}")
            return JSONObject(body)
        } finally {
            link.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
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

    /** The platform's own sentence, or nothing: an nginx page says nothing useful. */
    private fun reject(body: String): String = runCatching { JSONObject(body).optString("err") }.getOrNull().orEmpty()

    private fun show(error: Throwable): String {
        val said = error.message.orEmpty()
        val why = said.substringAfter(' ').trim()
        return if (why.isNotBlank() && !why.startsWith("<")) why else text(R.string.wordTrim_didNotWork)
    }

    private fun signedOut() {
        ZxAuth.drop()
        _ui.update { it.copy(signedIn = false, hunting = false, status = "signedout") }
    }

    private fun text(id: Int): String = getApplication<Application>().getString(id)
    private fun text(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)
}

/**
 * The sheet: the transcript as chips, two taps make the window, 确定 moves the clip's
 * window to it. Chips keep the platform's order, so reading them left to right is
 * reading the clip - and a cut that feels wrong is one more tap away.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WordTrimSheet(trim: WordTrimViewModel, model: EditorViewModel, view: ProjectView, clip: Clip, onDismiss: () -> Unit) {
    val ui by trim.ui.collectAsStateWithLifecycle()
    LaunchedEffect(clip.id, clip.mediaId) { trim.load(view, clip) }
    val close = {
        trim.detach()
        onDismiss()
    }
    val mediaPath = view.media.firstOrNull { it.id == clip.mediaId }?.path
    val file = mediaPath?.let(::File)
    ToolPanel(stringResource(R.string.wordTrim_title), onClose = close, scroll = false, padding = PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(trim.currentWindow(clip), color = Palette.muted, fontSize = 11.sp)
            Text(stringResource(R.string.wordTrim_hint), color = Palette.muted, fontSize = 11.sp)
            // 「获取台词」常驻在最上面（人令 12-18）：素材可能是本地拍的、链接抓的、别人给的，
            // ⛔假定每条都已经有词表——没词就得有颗能点的按钮，而不是让人对着空白猜。
            // 它按当前处境干该干的那件事：没词⇒起一次识别；平台没这条⇒先把文件传上去再起；
            // 已经有词⇒再读一次（force=false，服务端见有词表直接回 ready，⛔重复烧钱）。
            val canUpload = file != null && file.isFile
            val needsUpload = ui.status == "missing" || ui.status == "gone"
            Button(
                onClick = { if (needsUpload && canUpload) trim.uploadAndRead(file) else trim.transcribe() },
                enabled = ui.signedIn && !ui.busy && ui.status != "local" && ui.status != "signedout"
                    && (!needsUpload || canUpload),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        ui.busy -> stringResource(R.string.wordTrim_fetching)
                        needsUpload && canUpload -> stringResource(R.string.wordTrim_fetchUpload)
                        ui.ready -> stringResource(R.string.wordTrim_refetch)
                        else -> stringResource(R.string.wordTrim_fetch)
                    },
                )
            }
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            when (ui.status) {
                "signedout" -> Text(stringResource(R.string.wordTrim_signedOut), color = ConcatColors.warn, fontSize = 12.sp)
                "local" -> Text(stringResource(R.string.wordTrim_noFile), color = ConcatColors.warn, fontSize = 12.sp)
                "silent" -> Text(stringResource(R.string.wordTrim_silent), color = Palette.muted, fontSize = 12.sp)
                // 平台没这条：话说清楚，按钮就是上面那颗（⛔这里再放一颗，两颗按钮互相抢）
                "missing", "gone" -> Text(stringResource(R.string.wordTrim_missing), color = Palette.muted, fontSize = 12.sp)
                "none" -> Text(stringResource(R.string.wordTrim_noneYet), color = Palette.muted, fontSize = 12.sp)
                "uploading" -> JobProgress(stringResource(R.string.wordTrim_uploading), fraction(ui.uploaded))
                "running" -> {
                    JobProgress(stringResource(R.string.wordTrim_working), 0f)
                    OutlinedButton(onClick = trim::stop, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.wordTrim_stopWait))
                    }
                }
            }
            if (ui.ready) {
                SectionLabel(stringResource(R.string.wordTrim_words, ui.chips.size))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val low = ui.first?.let { f -> ui.last?.let { l -> minOf(f.index, l.index) } }
                    val high = ui.first?.let { f -> ui.last?.let { l -> maxOf(f.index, l.index) } }
                    for (chip in ui.chips) {
                        val edge = chip.index == ui.first?.index || chip.index == ui.last?.index
                        val inside = low != null && high != null && chip.index in low..high
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    when {
                                        edge -> ConcatColors.accent
                                        inside -> ConcatColors.accent.copy(alpha = 0.22f)
                                        else -> Palette.raised
                                    },
                                )
                                .border(
                                    if (edge) 0.dp else 1.dp,
                                    if (inside) ConcatColors.accent else Palette.surface,
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable { trim.tap(chip) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Text(chip.text, fontSize = 13.sp, color = if (edge) ConcatColors.onAccent else Palette.text)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (ui.picked) trim.describe(clip) else stringResource(R.string.wordTrim_pickNothing),
                        color = if (ui.picked) ConcatColors.green else Palette.muted,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (ui.first != null) OutlinedButton(onClick = trim::clear) { Text(stringResource(R.string.wordTrim_clear)) }
                    Button(
                        onClick = {
                            val w = trim.window()
                            if (w != null) {
                                model.trimWindow(clip.id, w.first, w.second)
                                close()
                            }
                        },
                        enabled = ui.picked,
                    ) { Text(stringResource(R.string.wordTrim_apply)) }
                }
            } else if (!ui.busy && ui.status != "signedout" && ui.status != "local" && ui.status != "silent") {
                Text(stringResource(R.string.wordTrim_waiting), color = Palette.muted, fontSize = 11.sp)
            }
        }
    }
}

private fun fraction(pair: Pair<Long, Long>?): Float {
    val (done, total) = pair ?: return 0f
    return if (total <= 0L) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
}

