// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.R
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.api.ZxAuth
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import java.io.File
import java.net.HttpURLConnection
import java.security.MessageDigest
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
import org.json.JSONObject

/** One picture the platform's material library holds: a character's sheet, a room, a scene it made. */
data class ScenePic(val id: Long, val name: String)

/**
 * The sheet's own state. The picks stay with it (one per open project), so a person who
 * closes the sheet to keep editing and comes back finds the same character and the same
 * room still chosen - and a scene that finished generating while they were gone.
 */
data class SwapSceneUi(
    val signedIn: Boolean = false,
    val loading: Boolean = false,
    val roles: List<ScenePic> = emptyList(),
    val boards: List<ScenePic> = emptyList(),
    /** Scenes generated for this clip's material before: same room, no new money. */
    val made: List<ScenePic> = emptyList(),
    val canGenerate: Boolean = false,
    val error: String? = null,
    /** `running` / `done` / `failed` while a scene picture is on its way, else empty. */
    val genStatus: String = "",
    val genProgress: Int = 0,
    val genError: String? = null,
    /** The scene just generated, so the tile can be picked without another ask. */
    val fresh: Long = 0,
    /** Longest span the platform takes for one shot, seconds; 0 while unknown. */
    val maxSec: Double = 0.0,
    val pics: Map<Long, ImageBitmap> = emptyMap(),
    val sending: Boolean = false,
    /**
     * 「无缝衔接」的上一段（12-20 深夜人令）：这条时间轴往前数、平台上**已出片且产物还在**的
     * 那一枪 job id；0＝找不到（开关就开不动，旁边那句实话会解释为什么）。
     */
    val prevJob: Long = 0,
    /** 这一格自己就是无缝衔接跑出来的产物时的那一枪（0＝不是）：给「下载拼接样片」用。 */
    val seamSelf: Long = 0,
    /** 拼接样片正在下载（0 元、几条现成产物接起来），按钮别让人连点。 */
    val seamBusy: Boolean = false,
) {
    val generating: Boolean get() = genStatus == "running"
}

/**
 * 换人换背景 (12-19): this clip's picture goes to the platform, which cuts that span and
 * regenerates it - another person in it, another room behind them - and the phone puts the
 * result back on the same clip.
 *
 * Two decisions here are the person's, not the app's: *which* character (the four-view
 * sheet the library holds) and *which* room - a ready board, one generated from a sentence,
 * or the room the clip already shows. The sentence is never sent as typed: the platform
 * rewrites it against the clip's first frame first (`/scene`, polished server-side), because
 * a hand-written requirement is not what a generator wants (12-18 人令).
 *
 * The generation itself belongs to [EditorViewModel], not to this sheet: pressing 执行 closes
 * the sheet, the job keeps running with the person editing other clips, and its progress is
 * drawn on the clip in the timeline. A shot is minutes long - a sheet that waited on it would
 * hold the whole editor still (12-18 人令:「一直卡在那个窗口，体验不好」).
 */
class SwapSceneViewModel(application: Application) : AndroidViewModel(application) {
    private val _ui = MutableStateFlow(SwapSceneUi(signedIn = ZxAuth.token().isNotBlank()))
    val ui: StateFlow<SwapSceneUi> = _ui
    private var gen: Job? = null

    /** Which material the last ask was about, so a second ask is cheap. */
    private var video: Long = 0
    private var sha: String = ""

    /** The file whose identity is cached, and its SHA-256. */
    private var hashed: Pair<String, String>? = null

    private companion object {
        const val POLL_MS = 2_000L
        /** A scene picture that has not answered in this long is not coming. */
        const val MAX_WAIT_SECONDS = 420.0
    }

    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    /** The sheet opened (or came back to): what the library holds, and what this clip used before. */
    fun load(view: ProjectView, clip: Clip) {
        val token = ZxAuth.token()
        _ui.update { it.copy(signedIn = token.isNotBlank(), loading = token.isNotBlank(), error = null) }
        if (token.isBlank()) return
        viewModelScope.launch {
            val catalog = runCatching { io { get("/scene/chars") } }.getOrElse { why ->
                if (why is CancellationException) throw why
                _ui.update { it.copy(loading = false, error = show(why)) }
                return@launch
            }
            val roles = pics(catalog.optJSONArray("roles"))
            val boards = pics(catalog.optJSONArray("boards"))
            val free = catalog.optBoolean("canGenerate")
            _ui.update { it.copy(loading = false, roles = roles, boards = boards, canGenerate = free) }
            val who = identify(view, clip)
            if (who.first <= 0 && who.second.isBlank()) {
                _ui.update { it.copy(error = text(R.string.swap_missing)) }
                return@launch
            }
            val mine = runCatching { io { get("/scene?${query(who.first, who.second)}") } }.getOrNull()
            val wire = runCatching { io { get("/swap?${query(who.first, who.second)}") } }.getOrNull()
            val made = pics(mine?.optJSONArray("recent"))
            _ui.update {
                it.copy(
                    made = made,
                    maxSec = wire?.optDouble("maxSec", 0.0) ?: it.maxSec,
                    // 通道没接的时候要说实话，⛔把按钮灰掉不吭声
                    error = if (wire != null && !wire.optBoolean("canRun", true)) text(R.string.swap_noChannel) else it.error,
                )
            }
            // 无缝衔接的两颗（12-20 深夜人令）都**问服务端**：本机那份牌子贴完就撕，
            // ⛔拿"这次进程记过什么"当真相（接回进度的同一条教训）。
            val prev = runCatching { io { findPrevJob(view, clip) } }.getOrDefault(0L)
            val self = runCatching { io { seamSelfJob(view, clip) } }.getOrDefault(0L)
            _ui.update { it.copy(prevJob = prev, seamSelf = self) }
        }
    }

    /**
     * 上一段是哪一枪（12-20）：同轨上往前数最多四格——认两样现成的名字：
     * 贴过 swap 产物的格子叫 `swap-<job>…`（job 直接在名字里，⛔再猜），
     * link 抓下来的格子拿它的行去问历史。都问一句明细，**done 且产物还在、且是换人枪**才算。
     * 相册直接导入又没跑过换人的：没有行也没有名字可对，就找不到——开关开不动，旁边实话一句。
     */
    private fun findPrevJob(view: ProjectView, clip: Clip): Long {
        val earlier = view.clips
            .filter { it.trackId == clip.trackId && it.kind == ClipKind.Video && it.id != clip.id && it.start < clip.start }
            .sortedByDescending { it.start }
        for (c in earlier.take(4)) {
            val f = file(view, c) ?: continue
            val landed = Regex("swap-(\\d+)").find(f.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (landed > 0L && swapJobUsable(landed)) return landed
            val quick = Regex("link-(\\d+)-").find(f.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (quick > 0L) {
                val rows = runCatching { get("/swap?video=$quick") }.getOrNull()?.optJSONArray("recent")
                if (rows != null) for (i in 0 until rows.length()) {
                    val r = rows.optJSONObject(i) ?: continue
                    if (r.optString("status") != "done") continue
                    val j = r.optLong("job", 0L)
                    if (j > 0L && swapJobUsable(j)) return j
                }
            }
        }
        return 0L
    }

    /** 那一枪现在到底行不行：done、ready（产物字节还在平台上）、且是换人枪（去字幕的产物接不进链）。 */
    private fun swapJobUsable(job: Long): Boolean {
        val d = runCatching { get("/swap?job=$job") }.getOrNull() ?: return false
        return d.optString("status") == "done" && d.optBoolean("ready") &&
            d.optString("mode", "swap").ifBlank { "swap" } == "swap"
    }

    /** 这一格自己是不是无缝衔接跑出来的产物：名字里有 job，台账里 seam 开着、产物还 ready。 */
    private fun seamSelfJob(view: ProjectView, clip: Clip): Long {
        val f = file(view, clip) ?: return 0L
        val job = Regex("swap-(\\d+)").find(f.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        if (job <= 0L) return 0L
        val d = runCatching { get("/swap?job=$job") }.getOrNull() ?: return 0L
        return if (d.optString("status") == "done" && d.optBoolean("ready") && d.optInt("seam", 0) > 0) job else 0L
    }

    /**
     * 「下载拼接样片」（12-20 深夜人令「跑完以后可以直接下载，看效果是不是拼接好了」）：
     * 平台把上一段+这一段的现成产物无损接成一条回给你（0 元，⛔再烧一枪生成）。
     * 下完直接拉系统播放器看接缝；文件落缓存的 seam/ 目录（FileProvider 已放开）。
     */
    fun downloadStitch(job: Long) {
        if (job <= 0L) return
        val app = getApplication<Application>()
        val dir = File(app.cacheDir, "seam").apply { mkdirs() }
        val dst = File(dir, "seam-$job.mp4")
        if (dst.isFile && dst.length() > 2048L) { play(dst); return }
        _ui.update { it.copy(seamBusy = true, error = null) }
        viewModelScope.launch {
            val bytes = runCatching {
                io { ZxAuth.download("/swap/stitch?job=$job", dst) }
            }.getOrElse { why ->
                if (why is CancellationException) throw why
                dst.delete()
                _ui.update { it.copy(seamBusy = false, error = why.message ?: text(R.string.swap_didNotWork)) }
                return@launch
            }
            if (bytes <= 0L || !dst.isFile || dst.length() < 2048L) {
                dst.delete()
                _ui.update { it.copy(seamBusy = false, error = text(R.string.swap_seam_nostitch)) }
            } else {
                _ui.update { it.copy(seamBusy = false) }
                play(dst)
            }
        }
    }

    /** 交系统播放器放这条样片（缓存目录经 FileProvider 授权，⛔"把文件发给你"那种事）。 */
    private fun play(f: File) {
        val app = getApplication<Application>()
        val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", f)
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/mp4")
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(intent) }
            .onFailure { _ui.update { it.copy(error = text(R.string.swap_seam_noplay)) } }
    }

    /** The clip's file, as the project knows it. */
    private fun file(view: ProjectView, clip: Clip): File? =
        view.media.firstOrNull { it.id == clip.mediaId }?.path?.let(::File)?.takeIf { it.isFile }

    /** The platform's row when the name carries one (a link fetch), the file's own digest otherwise. */
    private suspend fun identify(view: ProjectView, clip: Clip): Pair<Long, String> {
        val f = file(view, clip) ?: return 0L to ""
        val quick = Regex("link-(\\d+)-").find(f.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        if (quick > 0L) {
            video = quick
            sha = ""
            return quick to ""
        }
        val hit = hashed
        if (hit != null && hit.first == f.absolutePath) {
            sha = hit.second
            return 0L to hit.second
        }
        val digest = runCatching { io { sha256(f) } }.getOrDefault("")
        if (digest.isBlank()) return 0L to ""
        hashed = f.absolutePath to digest
        video = 0L
        sha = digest
        return 0L to digest
    }

    private fun query(id: Long, digest: String): String = if (id > 0) "video=$id" else "sha=$digest"

    /** The span this clip reads of its file, in the file's own seconds: what the platform cuts. */
    fun window(clip: Clip): Pair<Double, Double> {
        val rate = clip.speed.coerceAtLeast(1e-6)
        val from = clip.sourceStart.coerceAtLeast(0.0)
        return from to (from + clip.duration * rate).coerceAtLeast(from + 0.2)
    }

    /** One scene picture from a sentence: the platform rewrites the sentence first, then draws. */
    fun generate(want: String) {
        val clean = want.trim()
        if (clean.isBlank() || (video <= 0 && sha.isBlank())) return
        gen?.cancel()
        _ui.update { it.copy(genStatus = "running", genProgress = 0, genError = null) }
        val body = JSONObject()
        if (video > 0) body.put("video", video) else body.put("sha", sha)
        body.put("requirement", clean)
        gen = viewModelScope.launch {
            val started = runCatching { io { post("/scene", body) } }.getOrElse { why ->
                if (why is CancellationException) throw why
                _ui.update { it.copy(genStatus = "failed", genError = show(why)) }
                return@launch
            }
            val job = started.optLong("job", 0L)
            if (!started.optBoolean("started") || job <= 0L) {
                // A ready board answers here with the picture already chosen: nothing to wait for.
                val asset = started.optJSONObject("asset")
                if (started.optString("status") == "done" && asset != null) {
                    val id = asset.optLong("id", 0L)
                    _ui.update { it.copy(genStatus = "done", fresh = id) }
                } else {
                    _ui.update { it.copy(genStatus = "failed", genError = started.optString("err").ifBlank { text(R.string.swap_sceneNotStarted) }) }
                }
                return@launch
            }
            val began = System.currentTimeMillis()
            while (true) {
                delay(POLL_MS)
                val answer = runCatching { io { get("/scene?job=$job") } }.getOrNull() ?: continue
                when (answer.optString("status")) {
                    "done" -> {
                        val id = answer.optJSONObject("asset")?.optLong("id", 0L) ?: 0L
                        val pic = if (id > 0) ScenePic(id, text(R.string.swap_madeNow)) else null
                        _ui.update {
                            it.copy(
                                genStatus = "done",
                                fresh = id,
                                made = if (pic == null) it.made else listOf(pic) + it.made.filter { p -> p.id != id },
                            )
                        }
                        if (id > 0) thumb(id)
                        return@launch
                    }
                    "failed", "missing" -> {
                        _ui.update { it.copy(genStatus = "failed", genError = answer.optString("err").ifBlank { text(R.string.swap_sceneNotStarted) }) }
                        return@launch
                    }
                    else -> _ui.update { it.copy(genProgress = maxOf(it.genProgress, answer.optInt("progress", 0))) }
                }
                if ((System.currentTimeMillis() - began) / 1000.0 > MAX_WAIT_SECONDS) {
                    _ui.update { it.copy(genStatus = "failed", genError = text(R.string.swap_sceneTooSlow)) }
                    return@launch
                }
            }
        }
    }

    /** A picture's thumbnail: fetched once, kept while the project is open. */
    fun thumb(id: Long) {
        if (id <= 0 || _ui.value.pics.containsKey(id)) return
        viewModelScope.launch {
            // 12-22 人令「场景图加载很慢……改成走对象存储」：先问平台要限时链（图在桶那边，
            // CDN 口秒开）；旧服务器答不上这个口、或链取不到字节 ⇒ 回老的直发字节口，功能不塌。
            val painted = io {
                val viaLink = runCatching {
                    val url = ZxAuth.get("/scene/link?id=$id").optString("url")
                    if (url.isNotBlank()) ZxAuth.picture(url, cacheKey = "scene-$id") else null
                }.getOrNull()
                viaLink ?: ZxAuth.picture("/scene/img?id=$id", cacheKey = "scene-$id")
            } ?: return@launch
            _ui.update { if (it.pics.containsKey(id)) it else it.copy(pics = it.pics + (id to painted.asImageBitmap())) }
        }
    }

    /**
     * 执行: the ask goes to the project's model, and the sheet is done with it.
     *
     * [audio] is `orig`, `none`, or `clip:<id>` for another clip on the timeline whose sound
     * is wanted: the platform takes sound from a material of its own, so that clip's file is
     * named the same two ways - its link row, or its digest. A sound only this phone holds
     * has no row to name, and the platform says so in its own words.
     */
    fun send(model: EditorViewModel, view: ProjectView, clip: Clip, char: Long, scene: Long, audio: String,
             seam: Boolean = false, prev: Long = 0L) {
        val f = file(view, clip) ?: run {
            _ui.update { it.copy(error = text(R.string.swap_noLocalFile)) }
            return
        }
        val span = window(clip)
        _ui.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            val who = identify(view, clip)
            if (who.first <= 0L && who.second.isBlank()) {
                _ui.update { it.copy(sending = false, error = text(R.string.swap_missing)) }
                return@launch
            }
            val digest = who.second.ifBlank {
                // A link clip names its own row; the platform needs nothing else.
                if (who.first > 0) "" else runCatching { io { sha256(f) } }.getOrDefault("")
            }
            var borrowed = ""
            // 12-22 修「裁剪是无效的，选的还是原始的」：借哪一格，就把它**自己的源秒窗**一起交
            //（window 是现成口径：sourceStart → sourceStart + duration×speed）。平台拿它剪声，
            // ⛔再拿视频段的窗口去顶。不借音＝这两颗不填，报文一字不增。
            var winFrom = 0.0
            var winTo = 0.0
            val sound = if (!audio.startsWith("clip:")) audio else {
                val other = view.clip(audio.removePrefix("clip:"))
                val of = other?.let { file(view, it) }
                borrowed = of?.absolutePath ?: ""
                other?.let { winFrom = window(it).first; winTo = window(it).second }
                val quick = of?.name?.let { Regex("link-(\\d+)-").find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0L
                if (quick > 0L) quick.toString() else of?.let { runCatching { io { sha256(it) } }.getOrDefault("orig") }.orEmpty()
            }
            model.saveSwapPick(clip.id, char, scene, audio)   // 这一格最后一次挑选，重开抽屉回这里拿
            model.swap(
                SwapRequest(
                    clipId = clip.id,
                    video = who.first,
                    sha = digest,
                    from = span.first,
                    to = span.second,
                    char = char,
                    scene = scene,
                    audio = sound.ifBlank { "orig" },
                    // 相册替换/导入的字节平台没见过：开枪前拿这两个路径先补行（12-20 夜）
                    path = f.absolutePath,
                    audioPath = borrowed,
                    audioFrom = winFrom,
                    audioTo = winTo,
                    // 无缝衔接＝开关＋上一段那枪的 id，平台拿 id 自己去取尾巴（12-20 人令）
                    seam = seam && prev > 0L,
                    prev = prev,
                ),
            )
            _ui.update { it.copy(sending = false, genStatus = "") }
        }
    }

    /**
     * AI去字幕（12-20 人令）：同一枪、同一条队，平台那头走火山引擎的去字幕。
     * 12-20 晚人令「两个口子都开」：mode＝"detext"（默认，只擦下半屏居中白字）
     * 或 "detext-text"（整幅全去，含标题人名条）——档位由确认页的开关定，⛔界面替人选死。
     * ⛔台词表、⛔挑人挑房：这一档唯一的决定就是「选中那一格」+「擦哪一片」。
     */
    fun detext(model: EditorViewModel, view: ProjectView, clip: Clip, mode: String = "detext") {
        val f = file(view, clip) ?: run {
            _ui.update { it.copy(error = text(R.string.swap_noLocalFile)) }
            return
        }
        val span = window(clip)
        _ui.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            val who = identify(view, clip)
            if (who.first <= 0L && who.second.isBlank()) {
                _ui.update { it.copy(sending = false, error = text(R.string.swap_missing)) }
                return@launch
            }
            val digest = who.second.ifBlank {
                if (who.first > 0) "" else runCatching { io { sha256(f) } }.getOrDefault("")
            }
            model.swap(
                SwapRequest(
                    clipId = clip.id,
                    video = who.first,
                    sha = digest,
                    from = span.first,
                    to = span.second,
                    path = f.absolutePath,
                    mode = mode,
                ),
            )
            _ui.update { it.copy(sending = false, genStatus = "") }
        }
    }

    /** Back to a blank slate for the next clip: only the picks that would mislead. */
    fun stop() {
        gen?.cancel()
        gen = null
    }

    fun detach() = stop()

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    private fun pics(array: org.json.JSONArray?): List<ScenePic> {
        if (array == null) return emptyList()
        val out = ArrayList<ScenePic>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            if (id <= 0) continue
            out += ScenePic(id, o.optString("name").ifBlank { "#$id" })
        }
        return out
    }

    // -- the wire, the shape the other platform panels use --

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

    private fun reject(body: String): String = runCatching { JSONObject(body).optString("err") }.getOrNull().orEmpty()

    private fun show(error: Throwable): String {
        val said = error.message.orEmpty()
        val why = said.substringAfter(' ').trim()
        return if (why.isNotBlank() && !why.startsWith("<")) why else text(R.string.swap_didNotWork)
    }

    private fun signedOut() {
        ZxAuth.drop()
        _ui.update { it.copy(signedIn = false, loading = false, sending = false) }
    }

    private fun text(id: Int): String = getApplication<Application>().getString(id)
    private fun text(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)
}

/**
 * The sheet: character, room, whose sound, 执行. Tiles rather than names, because a person
 * picks a face and a room by looking at them; a sentence rather than a menu for the room
 * when nothing ready will do.
 */
@Composable
fun SwapSceneSheet(vm: SwapSceneViewModel, model: EditorViewModel, view: ProjectView, clip: Clip, job: SwapJob?, onDismiss: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    LaunchedEffect(clip.id, clip.mediaId) { vm.load(view, clip) }
    val close = {
        vm.detach()
        onDismiss()
    }
    val span = vm.window(clip)
    // 重开抽屉⛔把人上一枪挑好的清零（12-20 真错：795 失败后重开重试，人重新点了沐遥、
    // 房间忘了点 ⇒ scene=0 走了 L 档，钱花了背景还是原片）。这一格在平台还有枪就按台账回，
    // 没有就按本机记的「这一格最后一次挑选」回。
    val lastPick = job?.request?.let { Triple(it.char, it.scene, null) } ?: model.lastSwapPick(clip.id)
    var char by remember { mutableLongStateOf(lastPick?.first ?: 0L) }
    var scene by remember { mutableLongStateOf(lastPick?.second ?: 0L) }
    var audio by remember { mutableStateOf(model.lastSwapPick(clip.id)?.third ?: "orig") }
    var typed by remember { mutableStateOf("") }
    // 开关默认不开（12-20 人令）；这一格在平台还压着一枪时，按那一枪台账的原样回显
    var seam by remember(clip.id) { mutableStateOf(job?.request?.seam ?: false) }
    ToolPanel(stringResource(R.string.swap_title), onClose = close, scroll = false, padding = PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(stringResource(R.string.swap_hint, "%.2f".format(span.first), "%.2f".format(span.second)), color = Palette.muted, fontSize = 11.sp)
            when {
                !ui.signedIn -> Text(stringResource(R.string.swap_signedOut), color = ConcatColors.warn, fontSize = 12.sp)
                ui.loading -> JobProgress(stringResource(R.string.swap_loading), 0f)
            }
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            job?.let { running ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (running.status) {
                        "failed" -> {
                            Text(running.error ?: stringResource(R.string.swap_didNotWork), color = ConcatColors.warn, fontSize = 12.sp)
                            OutlinedButton(
                                onClick = {
                                    model.dropSwap(clip.id)
                                    // 重试＝原样重开这一枪：按台账原参，⛔按屏幕上此刻的状态
                                    // （重开抽屉时人可能只补点了其中一个）。
                                    // 台账那一枪是去字幕就在⛔把它重开成换人枪（档位跟着台账走，12-20）
                                    if (running.request.mode.startsWith("detext")) vm.detext(model, view, clip, running.request.mode)
                                    else vm.send(model, view, clip, running.request.char, running.request.scene, running.request.audio,
                                        running.request.seam, running.request.prev)   // 无缝衔接照台账原样再来
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.swap_retry)) }
                            // 失败态⛔把抽屉锁死（12-20 深夜真错：人挑的配音短了那一格，
                            // 报错只给「重试＝原样再来」，改不了条件＝死路）。清掉这一枪的台账，
                            // 下面挑人/挑景/挑音的格子立刻恢复可选，【执行】重新亮——重开一枪。
                            OutlinedButton(
                                onClick = { model.dropSwap(clip.id) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.swap_changeRun)) }
                        }
                        // 钱已经花了、片子在平台上是好的，只是最后一步没贴上这一格。
                        // 这里⛔"重新生成"：只许补贴（retryLand 先问平台，不再开枪）。
                        "landfailed" -> {
                            Text(stringResource(R.string.swap_landFailHint), color = ConcatColors.warn, fontSize = 12.sp)
                            running.error?.takeIf { it.isNotBlank() }?.let { Text(it, color = Palette.muted, fontSize = 11.sp) }
                            Button(
                                onClick = { model.retryLand(clip.id) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.swap_retryLand)) }
                            OutlinedButton(
                                onClick = { model.dropSwap(clip.id) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.swap_landDrop)) }
                        }
                        "pulling" -> JobProgress(stringResource(R.string.swap_pulling), 0.95f)
                        else -> JobProgress(
                            if (running.status == "queued" && running.ahead > 0) {
                                stringResource(R.string.swap_queued, running.ahead)
                            } else {
                                running.stage.ifBlank { stringResource(R.string.swap_working) }
                            },
                            running.progress / 100f,
                        )
                    }
                }
            }
            if (ui.signedIn) {
                SectionLabel(stringResource(R.string.swap_char))
                PicRow(
                    pics = listOf(ScenePic(0, stringResource(R.string.swap_charNone))) + ui.roles,
                    selected = char,
                    thumbs = ui.pics,
                    onLoad = vm::thumb,
                    onPick = { char = it },
                )
                if (ui.roles.isEmpty() && !ui.loading) {
                    Text(stringResource(R.string.swap_noRoles), color = Palette.muted, fontSize = 11.sp)
                }
                SectionLabel(stringResource(R.string.swap_scene))
                PicRow(
                    pics = listOf(ScenePic(0, stringResource(R.string.swap_sceneNone))) + ui.boards + ui.made,
                    selected = scene,
                    thumbs = ui.pics,
                    onLoad = vm::thumb,
                    onPick = { scene = it },
                )
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it },
                    label = { Text(stringResource(R.string.swap_requirement)) },
                    placeholder = { Text(stringResource(R.string.swap_requirementHint), color = Palette.muted, fontSize = 11.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                    enabled = ui.canGenerate && !ui.generating,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { vm.generate(typed) },
                        enabled = ui.canGenerate && !ui.generating && typed.isNotBlank(),
                    ) { Text(stringResource(if (scene > 0 && ui.fresh > 0) R.string.swap_again else R.string.swap_make)) }
                    if (ui.generating) {
                        Text(stringResource(R.string.swap_making, ui.genProgress), color = Palette.accent, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    } else if (!ui.canGenerate && !ui.loading && ui.signedIn) {
                        Text(stringResource(R.string.swap_noChannel), color = Palette.muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                }
                ui.genError?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                SectionLabel(stringResource(R.string.swap_audio))
                // Another lane's sound over this clip's own span on the timeline (人令 12-18：
                // 「如果有双音频的话，肯定还是要选一下的」)——⛔替人挑一条。
                val others = view.clips.filter {
                    it.id != clip.id && it.kind == ClipKind.Audio && it.start < clip.end && it.end > clip.start
                }
                ChoiceChips(
                    options = listOf("orig", "none"),
                    selected = audio,
                    label = { stringResource(if (it == "orig") R.string.swap_audioOrig else R.string.swap_audioNone) },
                    onSelect = { audio = it },
                )
                if (others.isNotEmpty()) {
                    // 双音轨时必须让人挑一条（12-18 人令）：⛔替人选
                    SectionLabel(stringResource(R.string.swap_audioOther))
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (other in others.take(4)) {
                            val chosen = audio == "clip:" + other.id
                            FilterChip(selected = chosen, onClick = { audio = if (chosen) "orig" else "clip:" + other.id }, label = {
                                Text(
                                    other.name.ifBlank { stringResource(R.string.swap_audioClip) },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontSize = 12.sp,
                                )
                            })
                        }
                    }
                }
                val ready = char > 0L || scene > 0L
                // 执行前把这一枪到底干什么写明白（12-20：scene 掉 0 静默走 L 档，钱花了背景没换）
                if (ready) Text(
                    stringResource(when {
                        char > 0L && scene > 0L -> R.string.swap_willBoth
                        char > 0L -> R.string.swap_willPersonOnly
                        else -> R.string.swap_willRoomOnly
                    }),
                    color = if (char <= 0L) ConcatColors.warn else Palette.muted,
                    fontSize = 11.sp,
                )
                // 无缝衔接上一段（12-20 人令：抽屉里的开关，**默认不开**）。开了＝这一枪接在上一段
                // 产物后面跑：手机只报上一段那枪的 id，尾巴由平台自己截了自己喂（⛔手机传两遍字节）。
                val prevJob = if (ui.prevJob > 0L) ui.prevJob else model.prevDoneSwapJob(view, clip)
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.surface)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            stringResource(R.string.swap_seam_title), fontSize = 12.sp,
                            color = if (seam && prevJob > 0L) ConcatColors.accent else Palette.text,
                        )
                        Text(
                            stringResource(if (prevJob > 0L) R.string.swap_seam_note else R.string.swap_seam_noprev),
                            fontSize = 10.sp, color = Palette.muted,
                        )
                    }
                    Switch(
                        checked = seam && prevJob > 0L,
                        onCheckedChange = { seam = it && prevJob > 0L },
                        enabled = prevJob > 0L && job == null,
                    )
                }
                // 这一格已经是无缝衔接跑出来的？给一条**完整的拼接样片**（上一段+这一段，0 元现接），
                // 点开就放——接缝好不好，一条文件看到底（12-20 深夜人令）。
                if (ui.seamSelf > 0L && job == null) {
                    OutlinedButton(
                        onClick = { vm.downloadStitch(ui.seamSelf) },
                        enabled = !ui.seamBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(if (ui.seamBusy) R.string.swap_seam_sampleBusy else R.string.swap_seam_sample)) }
                }
                Button(
                    onClick = { vm.send(model, view, clip, char, scene, audio, seam, prevJob); close() },
                    enabled = ui.signedIn && ready && !ui.sending && job == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (ui.sending) R.string.swap_sending else R.string.swap_run))
                }
                if (!ready) Text(stringResource(R.string.swap_pickFirst), color = Palette.muted, fontSize = 11.sp)
                if (ui.maxSec > 0 && span.second - span.first > ui.maxSec) {
                    Text(stringResource(R.string.swap_tooLong, "%.0f".format(ui.maxSec)), color = ConcatColors.warn, fontSize = 12.sp)
                }
            }
        }
    }
}

/**
 * AI去字幕的确认页（原型 ②，12-20）：就一屏、没得挑——说清这一段、要花多少钱等多久、
 * 实话一句，然后【执行】。点执行抽屉立刻收，进度长在这一格上（同换人换背景那一套）。
 */
@Composable
fun DetextSheet(vm: SwapSceneViewModel, model: EditorViewModel, view: ProjectView, clip: Clip, job: SwapJob?, onDismiss: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val close = {
        vm.detach()
        onDismiss()
    }
    val span = vm.window(clip)
    ToolPanel(stringResource(R.string.detext_title), onClose = close, scroll = false, padding = PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.detext_hint, "%.2f".format(span.first), "%.2f".format(span.second)),
                color = Palette.muted, fontSize = 11.sp,
            )
            // 12-20 人令"两个口子都开、⛔二选一"：默认下半屏白字（Subtitle 自动），整幅全去（Text）随时可切
            var dtMode by remember { mutableStateOf("detext") }
            Text(stringResource(R.string.detext_mode_title), fontSize = 12.sp, color = Palette.text)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                listOf(
                    "detext" to R.string.detext_mode_sub,
                    "detext-text" to R.string.detext_mode_text,
                ).forEach { (key, res) ->
                    val picked = dtMode == key
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Palette.surface)
                            .border(if (picked) 2.dp else 1.dp, if (picked) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(10.dp))
                            .clickable { dtMode = key }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(stringResource(res), fontSize = 12.sp, color = if (picked) ConcatColors.accent else Palette.text)
                        Text(
                            stringResource(if (key == "detext") R.string.detext_mode_sub_note else R.string.detext_mode_text_note),
                            fontSize = 10.sp, color = Palette.muted,
                        )
                    }
                }
            }
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            job?.let { running ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (running.status) {
                        "failed" -> {
                            Text(running.error ?: stringResource(R.string.swap_didNotWork), color = ConcatColors.warn, fontSize = 12.sp)
                            OutlinedButton(
                                onClick = {
                                    model.dropSwap(clip.id)
                                    vm.detext(model, view, clip, running.request.mode)   // 重试＝同一档原样再来，⛔悄悄变回换人枪
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.swap_retry)) }
                        }
                        // 片子在平台上是好的、钱已花，只是最后没贴上：只许补贴⛔重新开枪（同换人那档的口径）
                        "landfailed" -> {
                            Text(stringResource(R.string.swap_landFailHint), color = ConcatColors.warn, fontSize = 12.sp)
                            Button(onClick = { model.retryLand(clip.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.swap_retryLand))
                            }
                            OutlinedButton(onClick = { model.dropSwap(clip.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.swap_landDrop))
                            }
                        }
                        "pulling" -> JobProgress(stringResource(R.string.swap_pulling), 0.95f)
                        else -> JobProgress(
                            if (running.status == "queued" && running.ahead > 0) {
                                stringResource(R.string.swap_queued, running.ahead)
                            } else {
                                running.stage.ifBlank { stringResource(R.string.detext_working) }
                            },
                            running.progress / 100f,
                        )
                    }
                }
            }
            if (ui.signedIn) {
                Text(stringResource(R.string.detext_what), fontSize = 12.sp)
                Text(stringResource(R.string.detext_cost), color = Palette.muted, fontSize = 11.sp)
                Button(
                    onClick = { vm.detext(model, view, clip, dtMode); close() },
                    enabled = !ui.sending && job == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (ui.sending) R.string.swap_sending else R.string.swap_run))
                }
                if (ui.maxSec > 0 && span.second - span.first > ui.maxSec) {
                    Text(stringResource(R.string.swap_tooLong, "%.0f".format(ui.maxSec)), color = ConcatColors.warn, fontSize = 12.sp)
                }
            } else {
                Text(stringResource(R.string.swap_signedOut), color = ConcatColors.warn, fontSize = 12.sp)
            }
        }
    }
}

/** A row of picture tiles; the first entry (id 0) is a word, not a picture: 不换人 / 原片房间. */
@Composable
private fun PicRow(pics: List<ScenePic>, selected: Long, thumbs: Map<Long, ImageBitmap>, onLoad: (Long) -> Unit, onPick: (Long) -> Unit) {
    LaunchedEffect(pics.map { it.id }) { pics.forEach { if (it.id > 0) onLoad(it.id) } }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (pic in pics) {
            val picked = pic.id == selected
            val word = pic.id == 0L
            Column(horizontalAlignment = Alignment.Start, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Box(
                    Modifier
                        .size(if (word) 64.dp else 74.dp, 64.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (word) Palette.raised else Palette.surface)
                        .border(if (picked) 2.dp else 1.dp, if (picked) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(10.dp))
                        .clickable { onPick(pic.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    val painted = thumbs[pic.id]
                    when {
                        painted != null -> Image(
                            painted,
                            contentDescription = pic.name,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                        word -> Text(pic.name, fontSize = 10.sp, color = Palette.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        else -> Text("…", color = Palette.muted, fontSize = 14.sp)
                    }
                }
                if (!word) {
                    Text(
                        pic.name,
                        fontSize = 9.sp,
                        color = if (picked) ConcatColors.accent else Palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(74.dp),
                    )
                }
            }
        }
    }
}
