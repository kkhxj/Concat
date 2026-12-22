// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.text.TextStyle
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
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 一条「台词-动作卡点」：说到这句，做这个动作（粗略级，细节由平台模板钉死）。 */
data class OralCard(val say: String, val act: String)

/** 音色库里一条能开口的嗓子（tts 档挑它）。 */
data class OralVoice(val id: Long, val name: String, val previewUrl: String)

/**
 * 抽屉自己的状态。挑的东西跟着它走（⛔关了就清）：跟换人换背景同一条规矩，
 * 重开抽屉回上一枪的原样（台账 + 本地各兜一层）。
 */
data class OralUi(
    val signedIn: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    /** 词表好了没（没好＝写卡点会粗，先给人一句实话，⛔拦着不让写）。 */
    val wordsReady: Boolean = false,
    /** 一枪最多几秒（平台 oral_max_sec）。 */
    val maxSec: Double = 0.0,
    // -- 块1 场景图 --
    val anchors: List<ScenePic> = emptyList(),
    val anchorDefault: Long = 0,
    val pics: Map<Long, ImageBitmap> = emptyMap(),
    val anchorBusy: Boolean = false,
    val anchorErr: String? = null,
    val anchorCanMake: Boolean = false,
    // -- 块2 提示词 --
    val promptBusy: Boolean = false,
    val promptText: String = "",
    val cards: List<OralCard> = emptyList(),
    val warnings: List<String> = emptyList(),
    val promptErr: String? = null,
    // -- 块3 声音 --
    val voices: List<OralVoice> = emptyList(),
    val playingVoice: Long = 0,
    val mineName: String = "",
    val minePath: String = "",
    val mineSha: String = "",
    // -- 门口四盏灯（health：通道没配要按之前就说实话，⛔按了才知道） --
    val canModel: Boolean = true,
    val canAud: Boolean = true,
    val canFlag: Boolean = true,
    val canPrompt: Boolean = true,
    val prevJob: Long = 0,
    val sending: Boolean = false,
)

/**
 * AI口播二创 (12-22): this clip's span goes to the platform as a **new take** -
 * the person writes what the character should now say, the platform watches the
 * span and writes the 台词-动作卡点 prompt (cards the person confirms, and the
 * whole text stays editable), then one shot regenerates the span: same room, new
 * person, new words, mouth driven by whichever of the three voices was picked
 * (model speaks it / library voice / the person's own take).
 *
 * The shot itself belongs to [EditorViewModel]'s job machine - the very one
 * 换人换背景 uses, with `mode = "oral"` (endpoints /oral*, files oral-<job>.mp4):
 * pressing 执行 closes the sheet and the progress lives on the clip. Nothing in
 * here names a model, a GPU or a vendor - that was the standing order.
 */
class OralSheetViewModel(application: Application) : AndroidViewModel(application) {
    private val _ui = MutableStateFlow(OralUi(signedIn = ZxAuth.token().isNotBlank()))
    val ui: StateFlow<OralUi> = _ui
    private var player: MediaPlayer? = null

    /** Which material the last ask was about, so a second ask is cheap. */
    private var video: Long = 0
    private var sha: String = ""
    private var hashed: Pair<String, String>? = null

    /** The new line the person typed, kept so a reopened sheet shows it back. */
    private var linePreset: String = ""
    fun preset(): String = linePreset
    fun rememberLine(line: String) {
        if (line.isNotBlank()) linePreset = line
    }

    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    /** 抽屉打开：段刻度、场景图清单、上一枪档位回显、四盏通道灯。 */
    fun load(view: ProjectView, clip: Clip, job: SwapJob?) {
        val token = ZxAuth.token()
        _ui.update { it.copy(signedIn = token.isNotBlank(), loading = token.isNotBlank(), error = null) }
        if (token.isBlank()) return
        viewModelScope.launch {
            val who = identify(view, clip)
            if (who.first <= 0 && who.second.isBlank()) {
                _ui.update { it.copy(loading = false, error = text(R.string.oral_missing)) }
                return@launch
            }
            val q = query(who.first, who.second)
            val seg = runCatching { io { get("/oral/segments?$q") } }.getOrNull()
            val hist = runCatching { io { get("/oral?$q") } }.getOrNull()
            val anc = runCatching { io { get("/oral/anchors") } }.getOrNull()
            val voi = runCatching { io { get("/voices") } }.getOrNull()
            // 重开抽屉先回上一枪的原样（台账兜着）：人和房那一课（12-20）不带第二遍。
            val back = job?.request
            if (back?.lineText?.isNotBlank() == true) linePreset = back.lineText
            _ui.update {
                it.copy(
                    loading = false,
                    wordsReady = seg?.optBoolean("ready", false) == true,
                    maxSec = seg?.optDouble("maxSec", 0.0) ?: 0.0,
                    anchors = pics(anc?.optJSONArray("items")),
                    anchorDefault = anc?.optLong("default", 0L) ?: 0L,
                    anchorCanMake = anc?.optBoolean("canMake", false) == true,
                    canModel = hist?.optBoolean("cmdConfigured", true) != false,
                    canAud = hist?.optBoolean("cmdAudConfigured", true) != false,
                    canFlag = hist?.optBoolean("cmdFlagConfigured", true) != false,
                    canPrompt = hist?.optBoolean("promptCmdConfigured", true) != false,
                    voices = voices(voi),
                    promptText = back?.promptText.orEmpty().ifBlank { it.promptText },
                    prevJob = runCatching { io { findPrevJob(view, clip) } }.getOrDefault(0L),
                )
            }
            _ui.value.anchors.forEach { if (it.id > 0) thumb(it.id) }
        }
    }

    /** VLM 写「台词-动作卡点」（几厘 token 级；fresh＝重写一遍，绕开平台的缓存稿）。 */
    fun writePrompt(view: ProjectView, clip: Clip, line: String, tier: String, anchor: Long, fresh: Boolean) {
        val words = line.trim()
        if (words.length < 2 || _ui.value.promptBusy) return
        rememberLine(words)
        val span = window(clip)
        _ui.update { it.copy(promptBusy = true, promptErr = null) }
        viewModelScope.launch {
            val who = identify(view, clip)
            if (who.first <= 0 && who.second.isBlank()) {
                _ui.update { it.copy(promptBusy = false, promptErr = text(R.string.oral_missing)) }
                return@launch
            }
            val body = JSONObject()
            if (who.first > 0) body.put("video", who.first) else body.put("sha", who.second)
            body.put("from", span.first).put("to", span.second)
                .put("line", words).put("tier", tier)
                .put("anchor", anchor)
                .put("retry", fresh)
            val got = runCatching { io { post("/oral/prompt", body) } }.getOrElse { why ->
                if (why is CancellationException) throw why
                JSONObject().put("err", show(why))
            }
            val cards = ArrayList<OralCard>()
            val warns = ArrayList<String>()
            got.optJSONObject("cardsOut")?.let { co ->
                co.optJSONArray("cards")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val c = arr.optJSONObject(i) ?: continue
                        cards += OralCard(c.optString("say"), c.optString("act"))
                    }
                }
                co.optJSONArray("warnings")?.let { arr ->
                    for (i in 0 until arr.length()) warns += arr.optString(i)
                }
            }
            val textOut = got.optString("promptText")
            _ui.update {
                it.copy(
                    promptBusy = false,
                    promptErr = if (got.optBoolean("ok", false)) null
                        else got.optString("err").ifBlank { text(R.string.oral_promptFail) },
                    promptText = textOut.ifBlank { it.promptText },
                    wordsReady = got.optBoolean("wordsReady", it.wordsReady),
                    cards = if (cards.isEmpty()) it.cards else cards,
                    warnings = warns,
                )
            }
        }
    }

    /** 「改一张」：写一句话让平台重画一张场景图（通道没配它自己会说，⛔静默回旧图）。 */
    fun regenAnchor(req: String, base: Long) {
        val clean = req.trim()
        if (clean.isBlank() || _ui.value.anchorBusy) return
        _ui.update { it.copy(anchorBusy = true, anchorErr = null) }
        viewModelScope.launch {
            val body = JSONObject().put("req", clean)
            if (base > 0) body.put("base", base)
            val got = runCatching { io { post("/oral/anchor", body) } }.getOrElse { why ->
                if (why is CancellationException) throw why
                JSONObject().put("err", show(why))
            }
            val id = got.optLong("asset", 0L)
            if (!got.optBoolean("ok", false)) {
                _ui.update { it.copy(anchorBusy = false, anchorErr = got.optString("err").ifBlank { text(R.string.oral_anchorFail) }) }
                return@launch
            }
            val fresh = ScenePic(id, text(R.string.oral_madeNow))
            _ui.update {
                it.copy(
                    anchorBusy = false,
                    anchors = if (id > 0) listOf(fresh) + it.anchors.filter { p -> p.id != id } else it.anchors,
                )
            }
            if (id > 0) thumb(id)
        }
    }

    /** 「我自己念」：从手机挑一条音频，落进缓存算好指纹（平台按内容认它）。 */
    fun pickMine(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val named = Uri.parse(uri.toString()).lastPathSegment
                ?.filter { it.isLetterOrDigit() || it == '.' || it == '-' }?.take(48)?.ifBlank { "audio" } ?: "audio"
            val target = File(app.cacheDir, "oral-voice-$named")
            val ok = runCatching {
                io {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { input.copyTo(it, 1 shl 20) }
                    } ?: error("open")
                    true
                }
            }.getOrDefault(false)
            if (!ok || !target.isFile || target.length() < 2048L) {
                target.delete()
                _ui.update { it.copy(error = text(R.string.oral_minePickFail)) }
                return@launch
            }
            val digest = runCatching { io { sha256(target) } }.getOrDefault("")
            _ui.update {
                it.copy(
                    mineName = named, minePath = target.absolutePath, mineSha = digest,
                    error = if (digest.isBlank()) text(R.string.oral_minePickFail) else null,
                )
            }
        }
    }

    /** 试听一条嗓子（跟 AI配音同一个放法；再点一次停，放完自己停）。 */
    fun audition(v: OralVoice) {
        val stopped = _ui.value.playingVoice == v.id
        player?.let { runCatching { if (it.isPlaying) it.stop() }; it.release() }
        player = null
        _ui.update { it.copy(playingVoice = 0) }
        if (stopped) return
        if (v.previewUrl.isBlank()) {
            _ui.update { it.copy(error = text(R.string.oral_voiceNoSample)) }
            return
        }
        val app = getApplication<Application>()
        _ui.update { it.copy(playingVoice = v.id, error = null) }
        viewModelScope.launch {
            val file = runCatching {
                io {
                    val dst = File(app.cacheDir, "oral-voice-${v.id}.m4a")
                    ZxAuth.download(v.previewUrl, dst)
                    dst
                }
            }.getOrElse {
                _ui.update { it.copy(playingVoice = 0, error = text(R.string.oral_voiceNoSample)) }
                return@launch
            }
            runCatching {
                MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    setOnCompletionListener { _ -> _ui.update { it.copy(playingVoice = 0) } }
                    setOnErrorListener { _, _, _ -> _ui.update { it.copy(playingVoice = 0) }; true }
                    setDataSource(file.absolutePath)
                    prepare()
                    start()
                }
            }.onSuccess { player = it }
                .onFailure { _ui.update { it.copy(playingVoice = 0, error = text(R.string.oral_voiceNoSample)) } }
        }
    }

    fun thumb(id: Long) {
        if (id <= 0 || _ui.value.pics.containsKey(id)) return
        viewModelScope.launch {
            // 12-22 人令「场景图加载很慢……改成走对象存储」：先问限时链（桶那边是 CDN 口），
            // 链口答不上/取不到字节才回老的直发字节口（缓存键不变，老缓存继续命中）。
            val painted = runCatching {
                io {
                    val viaLink = runCatching {
                        val url = ZxAuth.get("/scene/link?id=$id").optString("url")
                        if (url.isNotBlank()) ZxAuth.picture(url, cacheKey = "oral-anchor-$id") else null
                    }.getOrNull()
                    viaLink ?: ZxAuth.picture("/scene/img?id=$id", cacheKey = "oral-anchor-$id")
                }
            }.getOrNull() ?: return@launch
            _ui.update { if (it.pics.containsKey(id)) it else it.copy(pics = it.pics + (id to painted.asImageBitmap())) }
        }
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

    /** The span this clip reads of its file, in the file's own seconds. */
    fun window(clip: Clip): Pair<Double, Double> {
        val rate = clip.speed.coerceAtLeast(1e-6)
        val from = clip.sourceStart.coerceAtLeast(0.0)
        return from to (from + clip.duration * rate).coerceAtLeast(from + 0.2)
    }

    /** 上一段口播枪（无缝接的进料）：格名里带 oral-<job> 的先认名字，再问台账 done+ready。 */
    private fun findPrevJob(view: ProjectView, clip: Clip): Long {
        val earlier = view.clips
            .filter { it.trackId == clip.trackId && it.kind == ClipKind.Video && it.id != clip.id && it.start < clip.start }
            .sortedByDescending { it.start }
        for (c in earlier.take(4)) {
            val f = file(view, c) ?: continue
            val landed = Regex("oral-(\\d+)").find(f.name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (landed > 0L && oralJobUsable(landed)) return landed
        }
        return 0L
    }

    private fun oralJobUsable(job: Long): Boolean {
        // findPrevJob 只在 io{} 里跑（load 那一处），这里⛔再套一层 io（非 suspend 上下文）
        val d = runCatching { get("/oral?job=$job") }.getOrNull() ?: return false
        return d.optString("status") == "done" && d.optBoolean("ready")
    }

    /**
     * 执行：整张确认稿+三选装进 [SwapRequest]（mode=oral），交回项目的枪机器——
     * 抽屉即点即收，进度长在这一格上（同换人换背景那套）。稿子没块标签＝⛔起枪。
     */
    fun send(model: EditorViewModel, view: ProjectView, clip: Clip, tier: String, audioMode: String,
             res: String, seam: Boolean, prev: Long, anchor: Long, line: String, prompt: String, voice: Long,
             clipVoice: String = "") {
        val now = _ui.value
        val body = prompt.trim()
        if (body.length < 60 || !body.contains("【台词】") || !body.contains("【台词-动作卡点】")) {
            _ui.update { it.copy(error = text(R.string.oral_needCard)) }
            return
        }
        val sound0 = when (audioMode) {
            "tts" -> if (voice > 0) voice.toString() else ""
            "mine" -> now.mineSha
            "clip" -> if (clipVoice.isNotBlank()) "clip-pending" else ""   // 真身（sha）在协程里现算
            else -> ""
        }
        if (audioMode != "model" && sound0.isBlank()) {
            _ui.update { it.copy(error = text(R.string.oral_pickVoice)) }
            return
        }
        val f = file(view, clip) ?: run {
            _ui.update { it.copy(error = text(R.string.swap_noLocalFile)) }
            return
        }
        val span = window(clip)
        rememberLine(line)
        _ui.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            val who = identify(view, clip)
            if (who.first <= 0L && who.second.isBlank()) {
                _ui.update { it.copy(sending = false, error = text(R.string.oral_missing)) }
                return@launch
            }
            // 12-22「选已配音的素材，不是重新走 TTS」+「裁剪是无效的，选的还是原始的」的根治：
            // 选中那一格按**内容**交（sha——口播档数字 id 会撞别人的 voice_jobs 行，见 zx.15 注释），
            // 并把那一格**自己的源秒窗**一起交（audioFrom/audioTo）。字节没进过表照样走补行老路。
            var sound = sound0
            var soundPath = if (audioMode == "mine") now.minePath else ""
            var winFrom = 0.0
            var winTo = 0.0
            if (audioMode == "clip") {
                val other = view.clip(clipVoice)
                val of = other?.let { file(view, it) }
                if (of == null) {
                    _ui.update { it.copy(sending = false, error = text(R.string.oral_clipGone)) }
                    return@launch
                }
                val digest = runCatching { io { sha256(of) } }.getOrDefault("")
                if (digest.isBlank()) {
                    _ui.update { it.copy(sending = false, error = text(R.string.swap_missing)) }
                    return@launch
                }
                sound = digest
                soundPath = of.absolutePath
                other?.let { winFrom = window(it).first; winTo = window(it).second }
            }
            model.swap(
                SwapRequest(
                    clipId = clip.id,
                    video = who.first,
                    sha = who.second,
                    from = span.first,
                    to = span.second,
                    // 自己念：本机那条音频由 model.swap 按 sha 补行进表，抽屉⛔等它
                    audio = sound,
                    audioPath = soundPath,
                    audioFrom = winFrom,
                    audioTo = winTo,
                    audioClip = if (audioMode == "clip") clipVoice else "",
                    path = f.absolutePath,
                    mode = "oral",
                    tier = tier,
                    audioMode = audioMode,
                    promptText = body,
                    anchorId = anchor,
                    res = res,
                    lineText = line.trim(),
                    seam = seam && prev > 0L,
                    prev = prev,
                ),
            )
            _ui.update { it.copy(sending = false) }
        }
    }

    fun stop() {
        player?.let { runCatching { if (it.isPlaying) it.stop() }; it.release() }
        player = null
    }

    fun detach() = stop()

    override fun onCleared() {
        stop()
        super.onCleared()
    }

    private fun pics(array: JSONArray?): List<ScenePic> {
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

    private fun voices(o: JSONObject?): List<OralVoice> {
        if (o == null) return emptyList()
        val out = ArrayList<OralVoice>()
        for (arr in listOf(o.optJSONArray("system"), o.optJSONArray("mine"))) {
            if (arr == null) continue
            for (i in 0 until arr.length()) {
                val row = arr.optJSONObject(i) ?: continue
                if (row.optString("status", "approved") == "building") continue
                out += OralVoice(row.optLong("id"), row.optString("name"), row.optString("previewUrl"))
            }
        }
        return out
    }

    // -- the wire, the shape the other platform panels use --

    private fun open(method: String, path: String): HttpURLConnection {
        val link = URL(ZxAuth.baseUrl() + path).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 190_000      // /oral/prompt 是几十秒级的同步活（出卡确认建立在其上）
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
}

/**
 * 抽屉三块（原型 12-22 拍板）：场景图一张、提示词出卡确认、声音三选；
 * 底下档位两枚 + 分辨率（默认最低）+ 无缝开关（默认不开）。
 */
@Composable
fun OralSheet(vm: OralSheetViewModel, model: EditorViewModel, view: ProjectView, clip: Clip,
              job: SwapJob?, onDismiss: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    LaunchedEffect(clip.id, clip.mediaId) { vm.load(view, clip, job) }
    val close = {
        vm.detach()
        onDismiss()
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { vm.pickMine(it) }
    }
    val span = vm.window(clip)
    var line by remember(clip.id) { mutableStateOf(job?.request?.lineText.orEmpty().ifBlank { vm.preset() }) }
    var tier by remember(clip.id) { mutableStateOf(job?.request?.tier.orEmpty().ifBlank { "basic" }) }
    var audioMode by remember(clip.id) { mutableStateOf(job?.request?.audioMode.orEmpty().ifBlank { "model" }) }
    var res by remember(clip.id) { mutableStateOf(job?.request?.res.orEmpty().ifBlank { "480" }) }
    var anchor by remember(clip.id) { mutableLongStateOf(job?.request?.anchorId ?: 0L) }
    var seam by remember(clip.id) { mutableStateOf(job?.request?.seam ?: false) }
    var voice by remember(clip.id) { mutableLongStateOf(job?.request?.audio?.toLongOrNull() ?: 0L) }
    // 12-22「从时间轴选已配音的素材」：选中的那一格（重开抽屉回显 + 原样再打都拿它）
    var clipVoice by remember(clip.id) { mutableStateOf(job?.request?.audioClip.orEmpty()) }
    var req by remember { mutableStateOf("") }
    // 确认稿人改过就以改的为准（开枪传的就是这一份全文）
    var draft by remember { mutableStateOf(job?.request?.promptText.orEmpty()) }
    LaunchedEffect(ui.promptText) { if (ui.promptText.isNotBlank()) draft = ui.promptText }
    ToolPanel(stringResource(R.string.oral_title), onClose = close, scroll = false, padding = PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.oral_hint, "%.2f".format(span.first), "%.2f".format(span.second)),
                color = Palette.muted, fontSize = 11.sp,
            )
            when {
                !ui.signedIn -> Text(stringResource(R.string.swap_signedOut), color = ConcatColors.warn, fontSize = 12.sp)
                ui.loading -> JobProgress(stringResource(R.string.swap_loading), 0f)
            }
            if (ui.signedIn && !ui.loading && !ui.wordsReady) {
                Text(stringResource(R.string.oral_wordsWait), color = Palette.muted, fontSize = 11.sp)
            }
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            // ── 这一枪的进度（执行后抽屉重开时也长这样；红黄两张牌⛔混） ──
            job?.let { running ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (running.status) {
                        "failed" -> {
                            Text(running.error ?: stringResource(R.string.swap_didNotWork), color = ConcatColors.warn, fontSize = 12.sp)
                            OutlinedButton(
                                onClick = {
                                    model.dropSwap(clip.id)
                                    model.swap(running.request)   // 原样再打：台账带着稿（闸 S11b）
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.swap_retry)) }
                            OutlinedButton(
                                onClick = { model.dropSwap(clip.id) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.swap_changeRun)) }
                        }
                        "landfailed" -> {
                            Text(stringResource(R.string.swap_landFailHint), color = ConcatColors.warn, fontSize = 12.sp)
                            Button(onClick = { model.retryLand(clip.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.swap_retryLand))
                            }
                            OutlinedButton(onClick = { model.dropSwap(clip.id) }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.swap_landDrop))
                            }
                        }
                        "uploading" -> JobProgress(stringResource(R.string.swap_uploadingBadge), (running.progress / 100f).coerceIn(0f, 0.94f))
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
            if (ui.signedIn && job == null) {
                // ── 块1 场景图（人景融合参考帧；没挑＝用平台那张默认的） ──
                SectionLabel(stringResource(R.string.oral_scene))
                PicRowLite(
                    pics = listOf(ScenePic(0, stringResource(R.string.oral_sceneDefault))) + ui.anchors,
                    selected = anchor,
                    thumbs = ui.pics,
                    onLoad = vm::thumb,
                    onPick = { anchor = it },
                )
                OutlinedTextField(
                    value = req,
                    onValueChange = { req = it },
                    label = { Text(stringResource(R.string.oral_sceneReq)) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 2,
                    enabled = ui.anchorCanMake && !ui.anchorBusy,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { vm.regenAnchor(req, if (anchor > 0) anchor else ui.anchorDefault) },
                        enabled = ui.anchorCanMake && !ui.anchorBusy && req.isNotBlank(),
                    ) { Text(stringResource(if (ui.anchorBusy) R.string.oral_sceneMaking else R.string.oral_sceneMake)) }
                    if (!ui.anchorCanMake && !ui.loading) {
                        Text(stringResource(R.string.oral_sceneNoChannel), color = Palette.muted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    } else Spacer(Modifier.width(1.dp))
                }
                ui.anchorErr?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                // ── 块2 提示词：写卡 → 出卡逐条看 → 全文可改 ──
                SectionLabel(stringResource(R.string.oral_prompt))
                OutlinedTextField(
                    value = line,
                    onValueChange = { line = it },
                    label = { Text(stringResource(R.string.oral_line)) },
                    placeholder = { Text(stringResource(R.string.oral_lineHint), color = Palette.muted, fontSize = 11.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                    enabled = !ui.promptBusy,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { vm.writePrompt(view, clip, line, tier, anchor, false) },
                        enabled = !ui.promptBusy && line.isNotBlank() && ui.canPrompt,
                    ) { Text(stringResource(if (ui.promptBusy) R.string.oral_promptWriting else R.string.oral_promptWrite)) }
                    if (ui.promptText.isNotBlank()) {
                        OutlinedButton(
                            onClick = { vm.writePrompt(view, clip, line, tier, anchor, true) },
                            enabled = !ui.promptBusy && ui.canPrompt,
                        ) { Text(stringResource(R.string.oral_promptAgain)) }
                    }
                }
                if (ui.promptBusy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(stringResource(R.string.oral_promptWritingNote), color = Palette.muted, fontSize = 11.sp)
                }
                ui.promptErr?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                if (ui.cards.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for ((idx, c) in ui.cards.withIndex()) {
                            Text("${idx + 1}. 「${c.say}」— ${c.act}", fontSize = 11.sp, color = Palette.text)
                        }
                    }
                }
                for (w in ui.warnings) Text(w, color = ConcatColors.warn, fontSize = 11.sp)
                if (draft.isNotBlank()) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text(stringResource(R.string.oral_draft)) },
                        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
                        maxLines = 24,
                        textStyle = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
                    )
                }
                // ── 块3 声音三选（并存；档位冲突由平台门口顶回，手机⛔替人猜） ──
                SectionLabel(stringResource(R.string.oral_audio))
                ChoiceChips(
                    options = listOf("model", "tts", "mine", "clip"),
                    selected = audioMode,
                    label = {
                        stringResource(
                            when (it) {
                                "tts" -> R.string.oral_audioTts
                                "mine" -> R.string.oral_audioMine
                                "clip" -> R.string.oral_audioClip
                                else -> R.string.oral_audioModel
                            },
                        )
                    },
                    onSelect = { audioMode = it },
                )
                when (audioMode) {
                    "model" -> if (!ui.canModel) Text(stringResource(R.string.oral_channelOff), color = ConcatColors.warn, fontSize = 11.sp)
                    "tts" -> {
                        if (ui.voices.isEmpty()) {
                            Text(stringResource(R.string.oral_noVoices), color = Palette.muted, fontSize = 11.sp)
                        } else {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (v in ui.voices) {
                                    FilterChip(
                                        selected = v.id == voice,
                                        onClick = { voice = v.id; vm.audition(v) },
                                        label = { Text(v.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    )
                                }
                            }
                        }
                        if (!ui.canAud) Text(stringResource(R.string.oral_channelAudOff), color = ConcatColors.warn, fontSize = 11.sp)
                    }
                    "clip" -> {
                        // 12-22 人令「从时间轴上选已经配好的，不是重新走 TTS」：摆本条时间轴上
                        // 其它带声的格子（配音件优先、视频件其次），拿它**自己的裁剪窗**去取声。
                        val cands = view.clips.filter {
                            it.id != clip.id && (it.kind == ClipKind.Audio || it.kind == ClipKind.Video)
                        }.sortedBy { if (it.kind == ClipKind.Audio) 0 else 1 }
                        if (cands.isEmpty()) {
                            Text(stringResource(R.string.oral_clipNone), color = Palette.muted, fontSize = 11.sp)
                        } else {
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (c in cands.take(6)) {
                                    val chosen = clipVoice == c.id
                                    FilterChip(
                                        selected = chosen,
                                        onClick = { clipVoice = if (chosen) "" else c.id },
                                        label = {
                                            val w = vm.window(c)
                                            Text(
                                                (c.name.ifBlank { stringResource(R.string.oral_clipFallback) }) +
                                                    " · %.1f-%.1fs".format(w.first, w.second),
                                                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                                            )
                                        },
                                    )
                                }
                            }
                            Text(stringResource(R.string.oral_clipNote), color = Palette.muted, fontSize = 11.sp)
                        }
                        if (!ui.canAud) Text(stringResource(R.string.oral_channelAudOff), color = ConcatColors.warn, fontSize = 11.sp)
                    }
                    else -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { picker.launch("audio/*") }) {
                                Text(stringResource(if (ui.mineSha.isNotBlank()) R.string.oral_mineAgain else R.string.oral_minePick))
                            }
                            if (ui.mineName.isNotBlank()) {
                                Text(ui.mineName, fontSize = 11.sp, color = Palette.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (ui.mineSha.isBlank()) {
                            Text(stringResource(R.string.oral_mineHint), color = Palette.muted, fontSize = 11.sp)
                        }
                        if (!ui.canAud) Text(stringResource(R.string.oral_channelAudOff), color = ConcatColors.warn, fontSize = 11.sp)
                    }
                }
                // ── 档位 + 分辨率 + 无缝 ──
                SectionLabel(stringResource(R.string.oral_tier))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("basic", "flag").forEach { t ->
                        val picked = tier == t
                        Column(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Palette.surface)
                                .border(if (picked) 2.dp else 1.dp, if (picked) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(10.dp))
                                .clickable { tier = t }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                stringResource(if (t == "flag") R.string.oral_tierFlag else R.string.oral_tierBasic),
                                fontSize = 12.sp, color = if (picked) ConcatColors.accent else Palette.text,
                            )
                            Text(
                                stringResource(if (t == "flag") R.string.oral_tierFlagNote else R.string.oral_tierBasicNote),
                                fontSize = 10.sp, color = Palette.muted,
                            )
                        }
                    }
                }
                if ((tier == "flag" && !ui.canFlag) || (tier == "basic" && !ui.canModel)) {
                    Text(stringResource(R.string.oral_channelOff), color = ConcatColors.warn, fontSize = 11.sp)
                }
                SectionLabel(stringResource(R.string.oral_res))
                ChoiceChips(
                    options = listOf("480", "720", "1080"),
                    selected = res,
                    label = { stringResource(R.string.oral_resN, it) },
                    onSelect = { res = it },
                )
                val prevJob = if (ui.prevJob > 0L) ui.prevJob else model.prevDoneSwapJob(view, clip, "oral")
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Palette.surface)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.oral_seam), fontSize = 12.sp, color = if (seam && prevJob > 0L) ConcatColors.accent else Palette.text)
                        Text(
                            stringResource(if (prevJob > 0L) R.string.oral_seamNote else R.string.oral_seamNoprev),
                            fontSize = 10.sp, color = Palette.muted,
                        )
                    }
                    Switch(
                        checked = seam && prevJob > 0L,
                        onCheckedChange = { seam = it },
                        enabled = prevJob > 0L,
                    )
                }
                Button(
                    onClick = {
                        vm.send(model, view, clip, tier, audioMode, res, seam, prevJob, anchor, line, draft, voice, clipVoice)
                        close()
                    },
                    enabled = ui.signedIn && !ui.sending && job == null && draft.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (ui.sending) R.string.swap_sending else R.string.oral_run))
                }
                if (ui.maxSec > 0 && span.second - span.first > ui.maxSec) {
                    Text(stringResource(R.string.oral_tooLong, "%.0f".format(ui.maxSec)), color = ConcatColors.warn, fontSize = 12.sp)
                }
            }
        }
    }
}

/** 场景图横滑格（SwapScene 那张 PicRow 是私有的，照同一个样子来；id 0＝一句人话「用默认」）。 */
@Composable
private fun PicRowLite(pics: List<ScenePic>, selected: Long, thumbs: Map<Long, ImageBitmap>,
                       onLoad: (Long) -> Unit, onPick: (Long) -> Unit) {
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
                            modifier = Modifier.fillMaxWidth(),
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
