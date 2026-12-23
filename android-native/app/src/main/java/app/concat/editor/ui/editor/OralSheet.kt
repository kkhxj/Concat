// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import kotlinx.coroutines.delay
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
 * 后台一枚模型档（12-23 做活：oral_models 一行＝步3 下拉一枚）。
 * name/note 全是人话（⛔模型名/供应商）；audio=false＝这档没有音频进料口（发 model 路）；
 * res/resDefault 跟着行走（后台改完 App 下次进抽屉就换，⛔重启）。
 */
data class OralModel(
    val mkey: String,
    val name: String,
    val note: String,
    val audio: Boolean,
    val seam: Boolean,
    val res: List<String>,
    val resDefault: String,
)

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
    /** 步3 档清单（12-23：/oral/models 吃 oral_models 表；空＝老服务端，UI 回退内置两档文案）。 */
    val models: List<OralModel> = emptyList(),
    val playingVoice: Long = 0,
    val mineName: String = "",
    val minePath: String = "",
    val mineSha: String = "",
    // -- 三步向导（12-22 v3：新台词 → 新画面 → 新视频） --
    val step: Int = 1,
    /** 这一格的原台词（认词表在格窗内拼；空＝还没认出来）。上限＝2×它的字数。 */
    val nowLine: String = "",
    val lineMax: Int = 0,
    /** 试听＝平台异步 job（/voicejobs）：id 后面直接当 audio 开枪，秒数只存这儿⛔上界面。 */
    val voiceBusy: Boolean = false,
    val voiceJob: Long = 0,
    val voiceSecs: Double = 0.0,
    val voiceErr: String? = null,
    val takePlaying: Boolean = false,
    /** 表达（高级配置）：""/calm＝instruction 不传；custom＝人写的一句。进料，⛔提示词标准件。 */
    val expr: String = "",
    val custom: String = "",
    /** 人物图（character_ref 只借脸）与当前选中；photo＝「＋你的图」传上来的行号。 */
    val chars: List<ScenePic> = emptyList(),
    val pickedChar: Long = 0,
    val photo: Long = 0,
    val photoBusy: Boolean = false,
    val photoErr: String? = null,
    /** 刚画出来的那张大图（anchor_out 行号；0＝还没生成）。 */
    val bigShot: Long = 0,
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
            // 档清单后台可配（12-23）：口新就有，老服务端 404 → null → UI 回退内置两档。
            val mdl = runCatching { io { get("/oral/models") } }.getOrNull()
            val span = window(clip)
            val nowLine = joinLines(seg?.optJSONArray("lines"), span)
            val charPairs = splitPics(anc?.optJSONArray("items"))
            // 重开抽屉先回上一枪的原样（台账兜着）：人和房那一课（12-20）不带第二遍。
            val back = job?.request
            if (back?.lineText?.isNotBlank() == true) linePreset = back.lineText
            _ui.update {
                it.copy(
                    loading = false,
                    wordsReady = seg?.optBoolean("ready", false) == true,
                    maxSec = seg?.optDouble("maxSec", 0.0) ?: 0.0,
                    chars = charPairs.first,
                    pickedChar = charPairs.first.firstOrNull()?.id ?: 0L,
                    anchors = charPairs.second,
                    nowLine = nowLine,
                    lineMax = if (nowLine.isNotBlank()) nowLine.length * 2 else 0,
                    anchorDefault = anc?.optLong("default", 0L) ?: 0L,
                    anchorCanMake = anc?.optBoolean("canMake", false) == true,
                    canModel = hist?.optBoolean("cmdConfigured", true) != false,
                    canAud = hist?.optBoolean("cmdAudConfigured", true) != false,
                    canFlag = hist?.optBoolean("cmdFlagConfigured", true) != false,
                    canPrompt = hist?.optBoolean("promptCmdConfigured", true) != false,
                    voices = voices(voi),
                    models = modelList(mdl),
                    promptText = back?.promptText.orEmpty().ifBlank { it.promptText },
                    // 上一枪是向导打的（secs>0 才认）：干音行直接接回，⛔再花一次试听的钱
                    voiceJob = if (back != null && back.secs > 0.0) back.audio.toLongOrNull() ?: 0L else 0L,
                    voiceSecs = if (back != null && back.secs > 0.0) back.secs else 0.0,
                    prevJob = runCatching { io { findPrevJob(view, clip) } }.getOrDefault(0L),
                )
            }
            // 12-23 修「图都看不到」：场景图之外，人物图这一排也一起预载（以前只载 anchors，
            // pickedChar 那格永远灰省略号）。
            (_ui.value.anchors + _ui.value.chars).forEach { if (it.id > 0) thumb(it.id) }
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

    /**
     * 步2「生成」：一句要求（＋人物图／＋你的图／源片那一秒平台内部抽帧当构图底）→
     * 平台画一张新场景图。通道没配它自己会说，⛔静默回旧图；抽帧⛔上界面（技术原理，后台用）。
     */
    fun regenAnchor(req: String, base: Long, view: ProjectView, clip: Clip) {
        val clean = req.trim()
        if (clean.isBlank() || _ui.value.anchorBusy) return
        _ui.update { it.copy(anchorBusy = true, anchorErr = null) }
        viewModelScope.launch {
            val now = _ui.value
            val body = JSONObject().put("req", clean)
            if (base > 0) body.put("base", base)
            if (now.pickedChar > 0) body.put("char", now.pickedChar)
            if (now.photo > 0) body.put("photo", now.photo)
            val who = identify(view, clip)
            if (who.first > 0) body.put("video", who.first) else if (who.second.isNotBlank()) body.put("sha", who.second)
            body.put("at", window(clip).first)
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
                    bigShot = id,
                    anchors = if (id > 0) listOf(fresh) + it.anchors.filter { p -> p.id != id } else it.anchors,
                )
            }
            if (id > 0) thumb(id)
        }
    }

    fun step(n: Int) = _ui.update { it.copy(step = n.coerceIn(1, 3)) }
    fun setExpr(v: String) = _ui.update { it.copy(expr = v) }
    fun setCustom(v: String) = _ui.update { it.copy(custom = v.take(200)) }
    fun setChar(id: Long) {
        _ui.update { it.copy(pickedChar = id) }
        if (id > 0) thumb(id)
    }

    /** 表达 → TTS 的一句 instruction（进料档；平静/没选＝不传＝老行为）。 */
    private fun instruction(): String = when (_ui.value.expr) {
        "custom" -> _ui.value.custom.trim().take(200)
        "happy" -> "用略高兴的语气念，咬字清晰"
        "angry" -> "用略生气的语气念，咬字清晰"
        "sad" -> "用略低落的语气念，咬字清晰"
        "excited" -> "用略激动上扬的语气念，咬字清晰"
        else -> ""
    }

    /** 步1 试听：POST /voicejobs → 轮询到 ready → 自动放。秒数进台账（secs），界面⛔露。 */
    fun makeTake(voiceId: Long, line: String) {
        val words = line.trim()
        if (voiceId <= 0 || words.length < 2 || _ui.value.voiceBusy) return
        rememberLine(words)
        stopTake()
        _ui.update { it.copy(voiceBusy = true, voiceErr = null, voiceJob = 0L, voiceSecs = 0.0) }
        viewModelScope.launch {
            val body = JSONObject().put("voiceId", voiceId).put("text", words)
            instruction().takeIf { it.isNotBlank() }?.let { body.put("instruction", it) }
            val made = runCatching { io { post("/voicejobs", body) } }.getOrElse { why ->
                if (why is CancellationException) throw why
                JSONObject().put("err", show(why))
            }
            val id = made.optLong("id", 0L)
            if (id <= 0) {
                _ui.update { it.copy(voiceBusy = false, voiceErr = made.optString("err").ifBlank { text(R.string.oral_auditionFail) }) }
                return@launch
            }
            var d = made
            var waited = 0
            while (d.optString("status", "queued") != "ready" && d.optString("status") != "failed" && waited < 120) {
                delay(1000)
                waited++
                d = runCatching { io { get("/voicejobs/$id") } }.getOrNull() ?: continue
            }
            if (d.optString("url").isBlank() || d.optDouble("seconds", 0.0) <= 0.0) {
                d = runCatching { io { get("/voicejobs/$id") } }.getOrDefault(d)
            }
            if (d.optString("status") != "ready" || d.optString("url").isBlank()) {
                _ui.update { it.copy(voiceBusy = false, voiceErr = d.optString("err").ifBlank { text(R.string.oral_auditionFail) }) }
                return@launch
            }
            _ui.update { it.copy(voiceBusy = false, voiceJob = id, voiceSecs = d.optDouble("seconds", 0.0)) }
            playTake(d.optString("url"), id)
        }
    }

    /** 放刚配好的干音（放完/出错自己灭灯）。 */
    private suspend fun playTake(url: String, id: Long) {
        val app = getApplication<Application>()
        val file = runCatching {
            io { val dst = File(app.cacheDir, "oral-take-$id.m4a"); ZxAuth.download(url, dst); dst }
        }.getOrNull() ?: return
        _ui.update { it.copy(takePlaying = true) }
        runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                setOnCompletionListener { _ -> _ui.update { it.copy(takePlaying = false) } }
                setOnErrorListener { _, _, _ -> _ui.update { it.copy(takePlaying = false) }; true }
                setDataSource(file.absolutePath)
                prepare()
                start()
            }
        }.onSuccess { player = it }
            .onFailure { _ui.update { it.copy(takePlaying = false) } }
    }

    fun stopTake() {
        player?.let { runCatching { if (it.isPlaying) it.stop() }; it.release() }
        player = null
        _ui.update { it.copy(takePlaying = false) }
    }

    /** 「＋你的图」：手机照片 → /oral/photo（multipart）→ user_photo 行。传完就近用（平台小时闸收字节）。 */
    fun pickPhoto(uri: Uri) {
        if (_ui.value.photoBusy) return
        _ui.update { it.copy(photoBusy = true, photoErr = null) }
        viewModelScope.launch {
            val app = getApplication<Application>()
            val raw = runCatching { io { app.contentResolver.openInputStream(uri)?.use { it.readBytes() } } }.getOrNull()
            val bytes = raw ?: ByteArray(0)
            if (bytes.size < 512) {
                _ui.update { it.copy(photoBusy = false, photoErr = text(R.string.oral_charAddFail)) }
                return@launch
            }
            val tail = Uri.parse(uri.toString()).lastPathSegment?.substringAfterLast('.', "jpg")?.lowercase()
            val ext = if (tail in listOf("jpg", "jpeg", "png", "webp")) tail else "jpg"
            val got = runCatching { io { postMultipart("/oral/photo", "file", "photo.$ext", bytes) } }.getOrElse { why ->
                if (why is CancellationException) throw why
                JSONObject().put("err", show(why))
            }
            val id = got.optLong("asset", 0L)
            _ui.update {
                it.copy(
                    photoBusy = false,
                    photo = if (got.optBoolean("ok", false)) id else it.photo,
                    photoErr = if (got.optBoolean("ok", false)) null
                        else got.optString("err").ifBlank { text(R.string.oral_charAddFail) },
                )
            }
            // 12-23 修「＋你的图只有个✓没缩略图」：传成行就立刻把字节拉回来画小图。
            if (id > 0 && got.optBoolean("ok", false)) thumb(id)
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

    /** 认词表的行落在这格窗内的拼成「这一格原台词」（步1 小字；⛔把秒摆上界面）。 */
    private fun joinLines(arr: org.json.JSONArray?, span: Pair<Double, Double>): String {
        if (arr == null) return ""
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val a = o.optDouble("a", -1.0)
            val b = o.optDouble("b", a)
            if (a < 0.0 || b < span.first || a > span.second) continue
            sb.append(o.optString("t"))
        }
        return sb.toString().trim()
    }

    /** /oral/anchors 的混单 →（人物图 character_ref，场景图其余）；user_photo 平台侧本就不进清单。 */
    private fun splitPics(arr: org.json.JSONArray?): Pair<List<ScenePic>, List<ScenePic>> {
        val cs = ArrayList<ScenePic>()
        val ss = ArrayList<ScenePic>()
        if (arr == null) return cs to ss
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            if (id <= 0) continue
            val pic = ScenePic(id, o.optString("name").ifBlank { "#$id" })
            if (o.optString("kind") == "character_ref") cs += pic else ss += pic
        }
        return cs to ss
    }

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
     * 步3「开始生成」：确认稿＋干音行（voice_jobs id 走认法二）＋secs 装进 [SwapRequest]
     * （mode=oral、audioMode=tts）交回项目的枪机器——抽屉即点即收，进度长在这一格上。
     * 台本没块标签／干音没就绪＝⛔起枪（⛔让人点一枪必败的枪）。
     */
    fun send(model: EditorViewModel, view: ProjectView, clip: Clip, tier: String, res: String,
             anchor: Long, line: String, prompt: String) {
        val now = _ui.value
        val body = prompt.trim()
        if (body.length < 60 || !body.contains("【台词】") || !body.contains("【台词-动作卡点】")) {
            _ui.update { it.copy(error = text(R.string.oral_scriptFail)) }
            return
        }
        // 按档行的 audio 标志分流（12-23 可配点）：有音频进料口才走 tts+干音行；
        // 没有＝model 路（干音行不交，secs 照传只定时长）。清单空＝老服务端＝回退 tts 老行为。
        val tierAudio = now.models.firstOrNull { it.mkey == tier }?.audio ?: true
        if (tierAudio && now.voiceJob <= 0L) {
            _ui.update { it.copy(error = text(R.string.oral_needVoiceFirst)) }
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
            model.swap(
                SwapRequest(
                    clipId = clip.id,
                    video = who.first,
                    sha = who.second,
                    from = span.first,
                    to = span.second,
                    // model 路＝不交干音行（音频进料口没有），secs 仍交——平台按它定时长。
                    audio = if (tierAudio) now.voiceJob.toString() else "",
                    audioMode = if (tierAudio) "tts" else "model",
                    path = f.absolutePath,
                    mode = "oral",
                    tier = tier,
                    promptText = body,
                    anchorId = anchor,
                    res = res,
                    lineText = line.trim(),
                    secs = now.voiceSecs,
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

    /** /oral/models 回包 → 下拉行（名称/说明/画质清单全吃服务端表，后台改完下次进抽屉就换）；
     *  口没有（老服务端 404）或对不上 → 空清单 = UI 回退内置两档文案，⛔空下拉。 */
    private fun modelList(o: JSONObject?): List<OralModel> {
        val arr = o?.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<OralModel>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val mkey = row.optString("mkey").trim()
            if (mkey.isEmpty()) continue
            val rs = ArrayList<String>()
            row.optJSONArray("res")?.let { a ->
                for (j in 0 until a.length()) {
                    val v = a.optString(j).trim().removeSuffix("p")
                    if (v.isNotEmpty()) rs += v
                }
            }
            out += OralModel(
                mkey,
                row.optString("name").ifBlank { mkey },
                row.optString("note"),
                row.optBoolean("audio", true),
                row.optBoolean("seam", false),
                rs,
                row.optString("resDefault").trim().removeSuffix("p").ifBlank { "480" },
            )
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

    private fun postMultipart(path: String, field: String, fname: String, bytes: ByteArray): JSONObject {
        val boundary = "----zxoral" + System.currentTimeMillis()
        val link = open("POST", path)
        try {
            link.doOutput = true
            link.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            val head = ("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"$fname\"\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n").toByteArray()
            val tail = "\r\n--$boundary--\r\n".toByteArray()
            link.outputStream.use { out ->
                out.write(head)
                out.write(bytes)
                out.write(tail)
                out.flush()
            }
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
    val span = vm.window(clip)
    var line by remember(clip.id) { mutableStateOf(job?.request?.lineText.orEmpty().ifBlank { vm.preset() }) }
    var tier by remember(clip.id) { mutableStateOf(job?.request?.tier.orEmpty().ifBlank { "basic" }) }
    var res by remember(clip.id) { mutableStateOf(job?.request?.res.orEmpty().ifBlank { "480" }) }
    var anchor by remember(clip.id) { mutableLongStateOf(job?.request?.anchorId ?: 0L) }
    var voice by remember(clip.id) { mutableLongStateOf(0L) }
    var req by remember { mutableStateOf("") }
    // 确认稿人改过就以改的为准（开枪传的就是这一份全文）
    var draft by remember { mutableStateOf(job?.request?.promptText.orEmpty()) }
    LaunchedEffect(ui.promptText) { if (ui.promptText.isNotBlank()) draft = ui.promptText }
    // 向导的展开态（都是看完即收的小机关，⛔占屏）
    var adv by remember { mutableStateOf(false) }
    var scriptOpen by remember { mutableStateOf(false) }
    var charOpen by remember(clip.id) { mutableStateOf(false) }
    var voiceOpen by remember { mutableStateOf(false) }
    var tierOpen by remember { mutableStateOf(false) }
    var resOpen by remember { mutableStateOf(false) }
    var nowOpen by remember(clip.id) { mutableStateOf(false) }
    // 全屏查看器看的是哪张图（行号；0＝没开）。12-23 人令「图要能放大来看」——
    // 原来那下点击只是 220→460dp 的假放大，翻不成全屏。
    var zoom by remember(clip.id) { mutableLongStateOf(0L) }
    val photoPick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { vm.pickPhoto(it) }
    }
    // 进步2＝后台静默写台本（⛔进度条占屏；失败到步3 里给人重试的钮）
    LaunchedEffect(ui.step) {
        if (ui.step == 2 && ui.promptText.isBlank() && !ui.promptBusy && ui.canPrompt && line.trim().length >= 2) {
            vm.writePrompt(view, clip, line, tier, if (anchor > 0) anchor else ui.anchorDefault, false)
        }
    }
    ToolPanel(stringResource(R.string.oral_title), onClose = close, scroll = false, padding = PaddingValues(0.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
                // ── 三步：新台词 → 新画面 → 新视频（chip 只能往回点，往前靠下面的钮） ──
                StepBar(ui.step) { if (it < ui.step) vm.step(it) }
                when (ui.step) {
                    1 -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // 原台词弱化一行小字（点开看全）；新台词才是这一步的主角
                        Text(stringResource(R.string.oral_nowLine), color = Palette.muted, fontSize = 10.sp)
                        if (ui.nowLine.isBlank()) {
                            Text(stringResource(R.string.oral_nowLineNone), color = Palette.muted, fontSize = 11.sp)
                        } else {
                            Text(
                                ui.nowLine, color = Palette.text, fontSize = 11.sp,
                                maxLines = if (nowOpen) 12 else 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clickable { nowOpen = !nowOpen },
                            )
                        }
                        val over = ui.lineMax > 0 && line.trim().length > ui.lineMax
                        OutlinedTextField(
                            value = line,
                            onValueChange = { line = it },
                            label = { Text(stringResource(R.string.oral_line)) },
                            placeholder = { Text(stringResource(R.string.oral_lineHint), color = Palette.muted, fontSize = 11.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 3,
                        )
                        if (ui.lineMax > 0) {
                            Text(
                                stringResource(R.string.oral_lineCount, line.trim().length, ui.lineMax),
                                fontSize = 11.sp, color = if (over) ConcatColors.warn else Palette.muted,
                            )
                        }
                        if (over) {
                            Text(stringResource(R.string.oral_lineTooLong, line.trim().length, ui.lineMax),
                                color = ConcatColors.warn, fontSize = 11.sp)
                        }
                        SectionLabel(stringResource(R.string.oral_voiceRow))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box {
                                OutlinedButton(onClick = { voiceOpen = true }, enabled = ui.voices.isNotEmpty()) {
                                    Text(
                                        ui.voices.firstOrNull { it.id == voice }?.name
                                            ?: stringResource(R.string.oral_pickVoiceDrop),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                DropdownMenu(expanded = voiceOpen, onDismissRequest = { voiceOpen = false }) {
                                    for (vv in ui.voices) {
                                        DropdownMenuItem(
                                            text = { Text(vv.name, fontSize = 13.sp, color = Palette.text) },
                                            onClick = { voice = vv.id; voiceOpen = false },
                                        )
                                    }
                                }
                            }
                            Button(
                                onClick = { if (ui.takePlaying) vm.stopTake() else vm.makeTake(voice, line) },
                                enabled = voice > 0L && line.trim().length >= 2 && !ui.voiceBusy && ui.canAud,
                            ) { Text(stringResource(if (ui.voiceBusy) R.string.oral_auditioning else R.string.oral_audition)) }
                        }
                        if (ui.voices.isEmpty() && !ui.loading) {
                            Text(stringResource(R.string.oral_noVoices), color = Palette.muted, fontSize = 11.sp)
                        }
                        if (!ui.canAud) Text(stringResource(R.string.oral_channelAudOff), color = ConcatColors.warn, fontSize = 11.sp)
                        ui.voiceErr?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                        if (!ui.voiceBusy && ui.voiceJob > 0L) {
                            Text(stringResource(R.string.oral_voiceReady), color = ConcatColors.accent, fontSize = 11.sp)
                        }
                        // ⚙ 高级配置：表达 → TTS instruction（平静＝不传）
                        OutlinedButton(onClick = { adv = !adv }) {
                            Text(stringResource(R.string.oral_adv) + " · " + stringResource(exprRes(ui.expr)))
                        }
                        if (adv) {
                            Text(stringResource(R.string.oral_expr), color = Palette.muted, fontSize = 10.sp)
                            Row(
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                for (k in listOf("", "happy", "angry", "sad", "excited", "custom")) {
                                    FilterChip(
                                        selected = ui.expr == k,
                                        onClick = { vm.setExpr(k) },
                                        label = { Text(stringResource(exprRes(k)), fontSize = 12.sp) },
                                    )
                                }
                            }
                            if (ui.expr == "custom") {
                                OutlinedTextField(
                                    value = ui.custom,
                                    onValueChange = vm::setCustom,
                                    label = { Text(stringResource(R.string.oral_exprCustomHint), color = Palette.muted, fontSize = 11.sp) },
                                    modifier = Modifier.fillMaxWidth(),
                                    maxLines = 2,
                                )
                            }
                        }
                        if (ui.maxSec > 0 && span.second - span.first > ui.maxSec) {
                            Text(stringResource(R.string.oral_tooLong, "%.0f".format(ui.maxSec)), color = ConcatColors.warn, fontSize = 12.sp)
                        }
                    }
                    2 -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // 两张小图进（人物图可换可加，「＋你的图」可选），一句要求，一张大图出
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // 人物图那格：有图点它进全屏查看（12-23「怎么能够放大来看」）
                            Box(
                                Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Palette.surface)
                                    .border(1.dp, ConcatColors.line, RoundedCornerShape(10.dp))
                                    .clickable(enabled = ui.pickedChar > 0L) { zoom = ui.pickedChar },
                                contentAlignment = Alignment.Center,
                            ) {
                                val face = ui.pics[ui.pickedChar]
                                if (face != null) {
                                    Image(face, contentDescription = stringResource(R.string.oral_charImg),
                                        modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.Crop)
                                } else {
                                    Text(stringResource(R.string.oral_charImg), fontSize = 10.sp, color = Palette.muted, maxLines = 2)
                                }
                            }
                            // 「＋你的图」传成后给一枚缩略图（以前只有一个✓，图根本没露过面）
                            if (ui.photo > 0L) {
                                Box(
                                    Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Palette.surface)
                                        .border(1.dp, ConcatColors.accent, RoundedCornerShape(10.dp))
                                        .clickable { zoom = ui.photo },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val shot = ui.pics[ui.photo]
                                    if (shot != null) {
                                        Image(shot, contentDescription = stringResource(R.string.oral_charAdd),
                                            modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.Crop)
                                    } else {
                                        LinearProgressIndicator(Modifier.size(20.dp))
                                    }
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { charOpen = !charOpen }, enabled = ui.chars.isNotEmpty()) {
                                    Text(stringResource(R.string.oral_charPick))
                                }
                                OutlinedButton(
                                    onClick = { photoPick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                                    enabled = !ui.photoBusy,
                                ) {
                                    Text((if (ui.photo > 0L) "✓ " else "") + stringResource(R.string.oral_charAdd))
                                }
                            }
                        }
                        if (charOpen) {
                            PicRowLite(ui.chars, ui.pickedChar, ui.pics, vm::thumb, vm::setChar) { zoom = it }
                        }
                        Text(stringResource(R.string.oral_charNote), color = Palette.muted, fontSize = 10.sp)
                        ui.photoErr?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = req,
                                onValueChange = { req = it },
                                label = { Text(stringResource(R.string.oral_newReq)) },
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                enabled = ui.anchorCanMake && !ui.anchorBusy,
                            )
                            Button(
                                onClick = {
                                    vm.regenAnchor(req, if (ui.bigShot > 0) ui.bigShot else if (anchor > 0) anchor else ui.anchorDefault, view, clip)
                                },
                                enabled = ui.anchorCanMake && !ui.anchorBusy && req.isNotBlank() && ui.pickedChar > 0L,
                            ) { Text(stringResource(if (ui.anchorBusy) R.string.oral_makingBig else R.string.oral_makeBig)) }
                        }
                        if (!ui.anchorCanMake && !ui.loading) {
                            Text(stringResource(R.string.oral_sceneNoChannel), color = Palette.muted, fontSize = 11.sp)
                        }
                        ui.anchorErr?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                        if (ui.bigShot > 0L) {
                            val big = ui.pics[ui.bigShot]
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(
                                    Modifier.fillMaxWidth().heightIn(max = 220.dp)
                                        .clip(RoundedCornerShape(12.dp)).background(Palette.surface)
                                        .clickable { zoom = ui.bigShot },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    when {
                                        big != null -> Image(big, contentDescription = stringResource(R.string.oral_bigImg),
                                            modifier = Modifier.fillMaxWidth(), contentScale = ContentScale.Fit)
                                        ui.anchorBusy -> LinearProgressIndicator(Modifier.size(28.dp))
                                        else -> Text("…", color = Palette.muted, fontSize = 14.sp)
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { anchor = ui.bigShot; vm.step(3) }) {
                                        Text(stringResource(R.string.oral_useThis))
                                    }
                                    OutlinedButton(
                                        onClick = { vm.regenAnchor(req, ui.bigShot, view, clip) },
                                        enabled = !ui.anchorBusy && req.isNotBlank(),
                                    ) { Text(stringResource(R.string.oral_redoOne)) }
                                    Text(stringResource(R.string.oral_tapBig), fontSize = 11.sp, color = Palette.muted)
                                }
                            }
                        } else if (!ui.anchorBusy) {
                            Text(stringResource(R.string.oral_skipScene), color = Palette.muted, fontSize = 11.sp)
                        }
                    }
                    else -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // 档次＋画质＝下拉吃后台表（12-23 可配点：oral_models 一行＝一枚；
                        // 后台改名/加行/下架，下次进抽屉就变）。老服务端没这个口＝内置两档照旧。
                        val legacy = listOf(
                            OralModel("basic", stringResource(R.string.oral_tierBasic),
                                stringResource(R.string.oral_tierBasicNote), true, false,
                                listOf("480", "720", "1080"), "480"),
                            OralModel("flag", stringResource(R.string.oral_tierFlag),
                                stringResource(R.string.oral_tierFlagNote), true, false,
                                listOf("480", "720", "1080"), "480"),
                        )
                        val tiers = ui.models.ifEmpty { legacy }
                        val picked = tiers.firstOrNull { it.mkey == tier } ?: tiers.first()
                        // 通道灯只认内置两档的老账（flag 没配＝置灰）；后台新档没有这盏灯。
                        val offFlag = picked.mkey == "flag" && !ui.canFlag
                        // 切档后画质不在新档清单里＝自动落该档默认（⛔传一个那档没有的）
                        LaunchedEffect(tier, tiers) {
                            if (picked.res.isNotEmpty() && res !in picked.res) res = picked.resDefault
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box {
                                OutlinedButton(onClick = { tierOpen = true }) {
                                    Text(picked.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                DropdownMenu(expanded = tierOpen, onDismissRequest = { tierOpen = false }) {
                                    for (m in tiers) {
                                        val off = m.mkey == "flag" && !ui.canFlag
                                        val note = when {
                                            off -> stringResource(R.string.oral_tierFlagOff)
                                            m.note.isNotBlank() -> m.note
                                            m.mkey == "flag" -> stringResource(R.string.oral_tierFlagNote)
                                            else -> stringResource(R.string.oral_tierBasicNote)
                                        }
                                        DropdownMenuItem(
                                            enabled = !off,
                                            text = {
                                                Text(m.name + " · " + note, fontSize = 12.sp,
                                                    color = if (off) Palette.muted else Palette.text)
                                            },
                                            onClick = {
                                                if (!off) {
                                                    tier = m.mkey
                                                    if (m.res.isNotEmpty() && res !in m.res) res = m.resDefault
                                                    tierOpen = false
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                            Box {
                                OutlinedButton(onClick = { resOpen = true }) {
                                    Text(stringResource(R.string.oral_resN, res), fontSize = 13.sp)
                                }
                                DropdownMenu(expanded = resOpen, onDismissRequest = { resOpen = false }) {
                                    for (r in picked.res.ifEmpty { listOf("480", "720", "1080") }) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.oral_resN, r), fontSize = 12.sp, color = Palette.text) },
                                            onClick = { res = r; resOpen = false },
                                        )
                                    }
                                }
                            }
                        }
                        if (offFlag) Text(stringResource(R.string.oral_tierFlagOff), color = ConcatColors.warn, fontSize = 11.sp)
                        if (!picked.audio) {
                            // 这档没有音频进料口（后台行 audio=false）：模型自己念，干音只定时长
                            Text(stringResource(R.string.oral_tierModelOnly), color = Palette.muted, fontSize = 11.sp)
                        }
                        // 📝 台本：系统写好（进步2 已在后台写），点开可看可改；失败这儿给人重试
                        OutlinedButton(onClick = { scriptOpen = !scriptOpen }) { Text("📝 " + stringResource(R.string.oral_script)) }
                        if (ui.promptBusy) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(stringResource(R.string.oral_promptWritingNote), color = Palette.muted, fontSize = 11.sp)
                        }
                        ui.promptErr?.let {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(it, color = ConcatColors.warn, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                OutlinedButton(
                                    onClick = { vm.writePrompt(view, clip, line, tier, if (anchor > 0) anchor else ui.anchorDefault, true) },
                                    enabled = !ui.promptBusy,
                                ) { Text(stringResource(R.string.oral_retryScript)) }
                            }
                        }
                        for (w in ui.warnings) Text(w, color = ConcatColors.warn, fontSize = 11.sp)
                        if (scriptOpen && draft.isNotBlank()) {
                            OutlinedTextField(
                                value = draft,
                                onValueChange = { draft = it },
                                label = { Text(stringResource(R.string.oral_draft)) },
                                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                                maxLines = 24,
                                textStyle = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
                            )
                        } else if (!ui.promptBusy && draft.isNotBlank()) {
                            Text(stringResource(R.string.oral_scriptNote), color = Palette.muted, fontSize = 11.sp)
                        }
                        Button(
                            onClick = {
                                vm.send(model, view, clip, tier, res, if (anchor > 0) anchor else ui.anchorDefault, line, draft)
                                close()
                            },
                            enabled = ui.signedIn && !ui.sending && job == null && draft.isNotBlank() &&
                                (if (picked.audio) ui.voiceJob > 0L else line.trim().isNotBlank()),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(if (ui.sending) R.string.swap_sending else R.string.oral_go)) }
                        if (picked.audio && ui.voiceJob <= 0L) {
                            Text(stringResource(R.string.oral_needVoiceFirst), color = Palette.muted, fontSize = 11.sp)
                        }
                    }
                }
                // 步间导航：往前靠条件，往后随时
                if (ui.step > 1) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.step(ui.step - 1) }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.oral_back))
                        }
                        if (ui.step < 3) {
                            Button(onClick = { vm.step(ui.step + 1) }, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.oral_next))
                            }
                        }
                    }
                } else {
                    val ready = ui.voiceJob > 0L && line.trim().length >= 2
                    Button(
                        onClick = { vm.step(2) },
                        enabled = ready,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.oral_next)) }
                    if (!ready && !ui.voiceBusy) {
                        Text(stringResource(R.string.oral_needVoiceFirst), color = Palette.muted, fontSize = 11.sp)
                    }
                }
            }
        }
    }
    // 全屏查看器（12-23 人令「那个图我都看不到…怎么能放大来看」）：大图/角色格/⤢ 都进这儿。
    // Dialog 自己一层窗口，⛔被 ToolPanel 抽屉的宽度裁掉。
    if (zoom > 0L) {
        LaunchedEffect(zoom) { vm.thumb(zoom) }
        ZoomViewer(ui.pics[zoom], stringResource(R.string.oral_bigImg)) { zoom = 0L }
    }
}

/** 全屏查看器：黑底铺满整屏、图 Fit 居中；点任意处或按返回都关（⛔再叠按钮）。 */
@Composable
private fun ZoomViewer(pic: ImageBitmap?, label: String, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier.fillMaxSize().background(Color.Black).clickable { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            if (pic != null) {
                Image(
                    pic,
                    contentDescription = label,
                    modifier = Modifier.fillMaxSize().padding(12.dp),
                    contentScale = ContentScale.Fit,
                )
            } else {
                LinearProgressIndicator(Modifier.size(28.dp))
            }
        }
    }
}

/** 三步条：1 新台词 · 2 新画面 · 3 新视频（只亮走过的；往回点自由，往前靠钮）。 */
@Composable
private fun StepBar(step: Int, onGo: (Int) -> Unit) {
    val names = listOf(
        stringResource(R.string.oral_step1),
        stringResource(R.string.oral_step2),
        stringResource(R.string.oral_step3),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((i, nm) in names.withIndex()) {
            val no = i + 1
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).background(Palette.surface)
                    .border(if (step == no) 2.dp else 1.dp, if (step == no) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(9.dp))
                    .clickable(enabled = no < step) { onGo(no) }
                    .padding(horizontal = 8.dp, vertical = 7.dp),
            ) {
                Text("$no·$nm", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (step >= no) ConcatColors.accent else Palette.muted)
            }
        }
    }
}

/** 表达 chip 的文案键（""/calm 都念「平静」）。 */
private fun exprRes(k: String): Int = when (k) {
    "happy" -> R.string.oral_exprHappy
    "angry" -> R.string.oral_exprAngry
    "sad" -> R.string.oral_exprSad
    "excited" -> R.string.oral_exprExcited
    "custom" -> R.string.oral_exprCustom
    else -> R.string.oral_exprCalm
}

/** 场景图横滑格（SwapScene 那张 PicRow 是私有的，照同一个样子来；id 0＝一句人话「用默认」）。 */
@Composable
private fun PicRowLite(pics: List<ScenePic>, selected: Long, thumbs: Map<Long, ImageBitmap>,
                       onLoad: (Long) -> Unit, onPick: (Long) -> Unit, onZoom: (Long) -> Unit) {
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
                        else -> LinearProgressIndicator(Modifier.size(18.dp))
                    }
                    // 角上⤢：点小图＝选中，点角标＝进全屏查看（12-23 人令图要看得清）
                    if (!word && painted != null) {
                        Text(
                            "⤢", fontSize = 11.sp, color = Palette.text,
                            modifier = Modifier.align(Alignment.TopEnd).clip(RoundedCornerShape(6.dp))
                                .background(Palette.raised).clickable { onZoom(pic.id) }.padding(horizontal = 4.dp),
                        )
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
