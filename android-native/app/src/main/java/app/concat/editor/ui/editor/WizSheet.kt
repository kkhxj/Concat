// SPDX-License-Identifier: AGPL-3.0-or-later

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.ZxAuth
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.components.ToolPanel
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 数字人口播向导（12-26 人令：新建项目分类型，口播项目「加素材」＝六步向导）。
 *
 * 六步：①稿子来源三选一（手机视频/链接下载→识别，手动填写）②AI 改写成口播八股（确认、可改、可再改）
 * ③选声音（音色 AI 配音 / 自己录音）④选场景（预设角色图＋背景板，只能选⛔改）⑤生成（分辨率）
 * ⑥关抽屉，时间轴进度走完把成片放到时间轴。
 *
 * 全程走 [ZxAuth] 的平台口（/oralwiz*、/voicejobs、/voices、/oral/anchors、/grab、/videos/upload）：
 * 编排、动作库、生成枪都在服务端（OralWiz）——手机只是那六张表单。界面⛔出现 GPU/模型/供应商字样。
 */

/**
 * 口播项目在平台里的身份（12-26 人令「新建项目分类型」）：pkey＝手机铸的 UUID（⛔拿目录路径当身份，
 * [[ledger-cloud-1220]] 的口径），ptype＝oral/drama。都存 SharedPreferences（键＝工程路径）：
 * 建项目时上账 /project/stamp，向导起单时带着同一个 pkey 进 wiz_jobs.project_pkey。
 */
object WizProject {
    fun pkey(context: Context, path: String): String {
        val p = context.getSharedPreferences("wiz", Context.MODE_PRIVATE)
        return p.getString(path, null) ?: UUID.randomUUID().toString().also { p.edit().putString(path, it).apply() }
    }

    fun setKind(context: Context, path: String, kind: String) {
        context.getSharedPreferences("wiz", Context.MODE_PRIVATE).edit().putString("$path#ptype", kind).apply()
    }

    fun kind(context: Context, path: String): String =
        context.getSharedPreferences("wiz", Context.MODE_PRIVATE).getString("$path#ptype", "").orEmpty()
}

/** 一行音色（向导只挑系统预置与自己克隆的那条，同 AiDub 口径）。 */
internal data class WizVoice(val id: Long, val name: String, val kind: String)

/** 一段分镜：文字、节奏角色、秒数、声音引用（voicejobs id 或上传素材 id）、单段的状态。 */
internal data class WizSeg(
    val i: Int,
    var text: String,
    var role: String,
    var sec: Double,
    var slug: String,
    var audio: String = "",
    var audioName: String = "",
    var busy: Boolean = false,
    var err: String? = null,
)

internal data class WizPic(val id: Long, val name: String)

internal data class WizUi(
    val signedIn: Boolean = false,
    val step: Int = 0,                       // 0 来源 1 稿子 2 改写 3 声音 4 场景 5 生成 6 进度
    val srcBusy: Boolean = false,
    val srcStage: String = "",
    val srcText: String = "",
    val srcErr: String? = null,
    val link: String = "",
    val srcMode: Int = 0,                     // 12-26 人令：来源在加素材入口就选死（0=链接 1=手机视频 2=手写稿）
    val manual: Boolean = false,
    val manualText: String = "",              // 手动稿：文本存 VM，⛔存 composable 局部（底部钉住的按钮读不到）
    val draftBusy: Boolean = false,
    val draft: String = "",
    val draftErr: String? = null,
    val kept: List<String> = emptyList(),
    val cut: List<String> = emptyList(),
    val segs: List<WizSeg> = emptyList(),
    val voices: List<WizVoice> = emptyList(),
    val voiceSel: Long = 0,
    val chars: List<WizPic> = emptyList(),
    val scenes: List<WizPic> = emptyList(),
    val charId: Long = 0,
    val sceneId: Long = 0,
    val res: String = "480",
    val recSeg: Int = -1,                    // 正在录的段（-1＝没在录）
    val jobId: Long = 0,
    val jobStatus: String = "",
    val jobStep: String = "",
    val jobErr: String? = null,
    val done: Boolean = false,
)

class WizSheetViewModel(application: Application) : AndroidViewModel(application) {
    private val _ui = MutableStateFlow(WizUi(signedIn = ZxAuth.token().isNotBlank()))
    internal val ui: MutableStateFlow<WizUi> get() = _ui

    private val ctx: Context get() = getApplication<Application>()
    private var recorder: MediaRecorder? = null

    // ── 网络（同 OralSheet 的线，形状一致） ──────────────────────────────────
    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) { work() }

    private fun open(method: String, path: String): HttpURLConnection {
        val link = URL(ZxAuth.baseUrl() + path).openConnection() as HttpURLConnection
        link.requestMethod = method
        link.connectTimeout = 15_000
        link.readTimeout = 320_000          // 改写/识别是几十秒级的同步活
        link.instanceFollowRedirects = true
        ZxAuth.token().takeIf { it.isNotBlank() }?.let { link.setRequestProperty("Authorization", "Bearer $it") }
        return link
    }

    private fun get(path: String): JSONObject {
        val link = open("GET", path)
        try {
            val code = link.responseCode
            val body = (if (code in 200..299) link.inputStream else link.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${reject(body)}")
            return JSONObject(body.ifBlank { "{}" })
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
            val text = (if (code in 200..299) link.inputStream else link.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401) signedOut()
            if (code !in 200..299) throw IllegalStateException("$code ${reject(text)}")
            return JSONObject(text.ifBlank { "{}" })
        } finally {
            link.disconnect()
        }
    }

    private fun bytes(path: String): ByteArray? {
        val link = open("GET", path)
        try {
            val code = link.responseCode
            if (code !in 200..299) return null
            return link.inputStream.use { it.readBytes() }
        } finally {
            link.disconnect()
        }
    }

    private fun reject(body: String): String = runCatching { JSONObject(body).optString("err") }.getOrNull().orEmpty()
    private fun signedOut() { _ui.update { it.copy(signedIn = false) } }
    private fun show(e: Throwable): String = e.message?.lineSequence()?.firstOrNull()?.take(160) ?: e.javaClass.simpleName

    // ── 打开：音色、场景预设、上一单续查 ──────────────────────────────────────
    fun load() {
        val token = ZxAuth.token()
        _ui.update { it.copy(signedIn = token.isNotBlank()) }
        if (token.isBlank()) return
        viewModelScope.launch {
            val v = runCatching { io { get("/voices") } }.getOrNull()
            if (v != null) {
                val list = ArrayList<WizVoice>()
                for (arr in listOf(v.optJSONArray("system"), v.optJSONArray("mine"))) {
                    if (arr == null) continue
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        list += WizVoice(o.optLong("id"), o.optString("name").ifBlank { "#" + o.optLong("id") }, o.optString("kind"))
                    }
                }
                _ui.update { it.copy(voices = list, voiceSel = if (it.voiceSel == 0L) list.firstOrNull()?.id ?: 0L else it.voiceSel) }
            }
            val a = runCatching { io { get("/oral/anchors") } }.getOrNull()
            val cs = ArrayList<WizPic>()
            val ss = ArrayList<WizPic>()
            val arr = a?.optJSONArray("rows") ?: a?.optJSONArray("anchors")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optLong("id", 0L)
                    if (id <= 0) continue
                    val pic = WizPic(id, o.optString("name").ifBlank { "#$id" })
                    if (o.optString("kind") == "character_ref") cs += pic else ss += pic
                }
            }
            _ui.update { it.copy(chars = cs, scenes = ss) }
            // 续查：没完的向导单回来接着看
            val mine = runCatching { io { get("/oralwiz/mine") } }.getOrNull()
            val rows = mine?.optJSONArray("rows")
            if (rows != null && rows.length() > 0) {
                val r = rows.optJSONObject(0)
                val st = r.optString("status")
                val job = r.optLong("id")
                _ui.update { it.copy(jobId = job, jobStatus = st, jobStep = r.optString("step"),
                    jobErr = r.optString("err").ifBlank { null }, done = st == "ready", step = 6) }
                if (st == "queued" || st == "running") pollLoop(job)     // 回来接着看没完的单
            }
        }
    }

    fun step(n: Int) { _ui.update { it.copy(step = n) } }
    fun setLink(t: String) { _ui.update { it.copy(link = t) } }
    fun setManualText(t: String) { _ui.update { it.copy(manualText = t) } }

    /** 入口选好的路（12-26 人令三选一前置）：只在还停在稿子阶段时踩；单子跑着 ⛔别打断进度。 */
    fun applyStart(m: Int) { _ui.update { if (it.step <= 1) setModeIn(it, m) else it } }

    /** 向导内换来源（顶上小 chip）：随时可换（busy 时 chip 自己禁用）。 */
    fun setMode(m: Int) { _ui.update { setModeIn(it, m) } }

    private fun setModeIn(g: WizUi, m: Int): WizUi =
        g.copy(srcMode = m, manual = m == 2, step = if (m == 2) 1 else 0, srcErr = null)

    // ── ① 稿子来源三选一 ─────────────────────────────────────────────────────
    /** 手机选的视频 → 传平台 → 识别成文字（服务端 /oralwiz/asr：私有桶中转→即删）。 */
    fun fromVideo(file: File) {
        _ui.update { it.copy(srcBusy = true, srcStage = "上传素材…", srcErr = null) }
        viewModelScope.launch {
            try {
                val up = io { ZxAuth.uploadVideo(file) }
                val vid = up.optJSONObject("video")?.optLong("id", 0) ?: 0L
                if (vid <= 0) throw IllegalStateException(up.optString("err").ifBlank { "素材没传上去" })
                _ui.update { it.copy(srcStage = "听写中（几十秒）…") }
                val d = io { post("/oralwiz/asr", JSONObject().put("videoId", vid)) }
                if (!d.optBoolean("ok")) throw IllegalStateException(d.optString("err").ifBlank { "听写没通" })
                val text = d.optString("text", "")
                if (text.isBlank()) throw IllegalStateException("没听出文字（素材里没人说话？）")
                _ui.update { it.copy(srcBusy = false, srcStage = "", srcText = text, step = 2, manual = false) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(srcBusy = false, srcStage = "", srcErr = show(e)) }
            }
        }
    }

    /** 链接下载 → 等它下完 → 同样识别。 */
    fun fromLink() {
        val url = _ui.value.link.trim()
        if (url.isBlank()) return
        _ui.update { it.copy(srcBusy = true, srcStage = "下载中…", srcErr = null) }
        viewModelScope.launch {
            try {
                val made = io { post("/grab", JSONObject().put("url", url).put("title", "口播素材")) }
                val id = made.optLong("id", 0L)
                if (id <= 0) throw IllegalStateException(made.optString("err").ifBlank { "下载没排上" })
                var vid = 0L
                var waited = 0
                while (waited < 240) {
                    delay(2000)
                    waited++
                    val job = io { get("/grab/$id") }
                    when (job.optString("status")) {
                        "ready", "existing" -> { vid = job.optLong("videoId", 0L); break }
                        "failed", "cancelled" -> throw IllegalStateException(job.optString("err").ifBlank { "下载失败" })
                    }
                    if (waited % 5 == 0) _ui.update { it.copy(srcStage = "下载中… ${waited * 2}s") }
                }
                if (vid <= 0) throw IllegalStateException("下载超时，换个链接或直接从手机选")
                _ui.update { it.copy(srcStage = "听写中（几十秒）…") }
                val d = io { post("/oralwiz/asr", JSONObject().put("videoId", vid)) }
                if (!d.optBoolean("ok")) throw IllegalStateException(d.optString("err").ifBlank { "听写没通" })
                _ui.update { it.copy(srcBusy = false, srcStage = "", srcText = d.optString("text", ""), step = 2, manual = false) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(srcBusy = false, srcStage = "", srcErr = show(e)) }
            }
        }
    }

    /** 手动填写：直接进改写那一步。 */
    fun fromManual(text: String) {
        if (text.trim().length < 10) {
            _ui.update { it.copy(srcErr = "至少写个大概意思（10 字以上）") }
            return
        }
        _ui.update { it.copy(srcText = text.trim(), manual = true, step = 2, srcErr = null) }
    }

    // ── ② 改写（确认稿/可再改） ──────────────────────────────────────────────
    fun doRewrite() {
        val text = _ui.value.srcText.trim()
        if (text.length < 10) { _ui.update { it.copy(draftErr = "稿子太短"); return } }
        _ui.update { it.copy(draftBusy = true, draftErr = null) }
        viewModelScope.launch {
            try {
                val d = io { post("/oralwiz/rewrite", JSONObject().put("text", text).put("maxChars", 150)) }
                if (!d.optBoolean("ok")) throw IllegalStateException(d.optString("err").ifBlank { "改写没通，再试一次" })
                val segs = ArrayList<WizSeg>()
                val arr = d.optJSONArray("segments")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        segs += WizSeg(i + 1, o.optString("text"), o.optString("role"), o.optDouble("sec", 6.0), o.optString("slug"))
                    }
                }
                val kept = strList(d.optJSONArray("kept"))
                val cut = strList(d.optJSONArray("cut"))
                _ui.update { it.copy(draftBusy = false, draft = d.optString("draft"), segs = segs, kept = kept, cut = cut, step = 3) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(draftBusy = false, draftErr = show(e)) }
            }
        }
    }

    fun editSeg(i: Int, text: String) {
        _ui.update { ui ->
            ui.copy(segs = ui.segs.map { if (it.i == i) it.copy(text = text, sec = (text.trim().length / 4.5).coerceIn(4.5, 9.5)) else it })
        }
    }

    fun backToSource() { _ui.update { it.copy(step = if (it.manual) 1 else 0) } }

    private fun strList(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    // ── ③ 声音（每段 AI 配音 / 自己录） ──────────────────────────────────────
    fun setVoice(id: Long) { _ui.update { it.copy(voiceSel = id) } }

    fun dubSeg(i: Int) {
        val ui = _ui.value
        val seg = ui.segs.firstOrNull { it.i == i } ?: return
        if (ui.voiceSel <= 0 || seg.busy) return
        _ui.update { it.copy(segs = it.segs.map { s -> if (s.i == i) s.copy(busy = true, err = null) else s }) }
        viewModelScope.launch {
            try {
                val made = io { post("/voicejobs", JSONObject().put("voiceId", ui.voiceSel).put("text", seg.text)) }
                val id = made.optLong("id", 0L)
                if (id <= 0) throw IllegalStateException(made.optString("err").ifBlank { "配音没排上" })
                var d = made
                var waited = 0
                while (d.optString("status") != "ready" && d.optString("status") != "failed" && waited < 120) {
                    delay(1000)
                    waited++
                    d = runCatching { io { get("/voicejobs/$id") } }.getOrNull() ?: continue
                }
                if (d.optString("status") != "ready") throw IllegalStateException(d.optString("err").ifBlank { "配音失败" })
                // audio 引用优先用 sha256（audioResolve 第一条认法＝voice_jobs by sha，⛔和 videos id 撞号）；
                // 回包没给 sha 才退化成 id（同口播二创链的既有口径）。
                val ref = d.optString("sha256").ifBlank { id.toString() }
                _ui.update { st -> st.copy(segs = st.segs.map { s ->
                    if (s.i == i) s.copy(busy = false, audio = ref, audioName = "配音 #" + id) else s }) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { st -> st.copy(segs = st.segs.map { s -> if (s.i == i) s.copy(busy = false, err = show(e)) else s }) }
            }
        }
    }

    fun startRecord(i: Int) {
        if (recorder != null || _ui.value.segs.none { it.i == i }) return
        try {
            val file = File(ctx.cacheDir, "wiz-rec-$i.m4a")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(file.absolutePath)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(96_000)
            r.setAudioSamplingRate(44_100)
            r.prepare()
            r.start()
            recorder = r
            _ui.update { it.copy(recSeg = i) }
        } catch (_: Exception) {
            _ui.update { st -> st.copy(segs = st.segs.map { s -> if (s.i == i) s.copy(err = "录音没起来（麦克风权限？）") else s }) }
        }
    }

    fun stopRecord() {
        val i = _ui.value.recSeg
        val r = recorder ?: return
        recorder = null
        _ui.update { it.copy(recSeg = -1) }
        try { r.stop() } catch (_: Exception) { }
        r.release()
        if (i < 0) return
        val file = File(ctx.cacheDir, "wiz-rec-$i.m4a")
        if (!file.isFile() || file.length() < 4096) {
            _ui.update { st -> st.copy(segs = st.segs.map { s -> if (s.i == i) s.copy(err = "这段太短，重录一次") else s }) }
            return
        }
        _ui.update { st -> st.copy(segs = st.segs.map { s -> if (s.i == i) s.copy(busy = true, err = null) else s }) }
        viewModelScope.launch {
            try {
                val up = io { ZxAuth.uploadVideo(file) }
                val vid = up.optJSONObject("video")?.optLong("id", 0) ?: 0L
                if (vid <= 0) throw IllegalStateException(up.optString("err").ifBlank { "录音没传上去" })
                _ui.update { st -> st.copy(segs = st.segs.map { s ->
                    if (s.i == i) s.copy(busy = false, audio = vid.toString(), audioName = "自录 #" + vid) else s }) }
                file.delete()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { st -> st.copy(segs = st.segs.map { s -> if (s.i == i) s.copy(busy = false, err = show(e)) else s }) }
            }
        }
    }

    // ── ④ 场景（预设，只能选） ───────────────────────────────────────────────
    fun setChar(id: Long) { _ui.update { it.copy(charId = id) } }
    fun setScene(id: Long) { _ui.update { it.copy(sceneId = id) } }
    fun setRes(r: String) { _ui.update { it.copy(res = r) } }

    // ── ⑤⑥ 起单与进度 ───────────────────────────────────────────────────────
    fun submit(projectPath: String) {
        val ui = _ui.value
        if (ui.segs.isEmpty()) { _ui.update { it.copy(jobErr = "先改写稿子") }; return }
        if (ui.segs.any { s -> s.audio.isBlank() }) { _ui.update { it.copy(jobErr = "还有段没配音/录音"); return } }
        if (ui.charId <= 0 && ui.sceneId <= 0) { _ui.update { it.copy(jobErr = "去选个人物和背景") }; return }
        val arr = JSONArray()
        for (s in ui.segs) {
            arr.put(JSONObject()
                .put("i", s.i).put("text", s.text).put("sec", s.sec)
                .put("role", s.role).put("slug", s.slug).put("audio", s.audio))
        }
        val body = JSONObject()
            .put("pkey", pkeyOf(projectPath))
            .put("draft", ui.draft.ifBlank { ui.segs.joinToString("") { it.text } })
            .put("segs", arr)
            .put("charId", ui.charId).put("sceneId", ui.sceneId).put("res", ui.res)
        _ui.update { it.copy(jobErr = null, step = 6) }
        viewModelScope.launch {
            try {
                val made = io { post("/oralwiz", body) }
                val job = made.optLong("job", 0L)
                if (job <= 0) throw IllegalStateException(made.optString("err").ifBlank { "没排上" })
                _ui.update { it.copy(jobId = job, jobStatus = "queued") }
                pollLoop(job)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(jobErr = show(e)) }
            }
        }
    }

    /** pkey＝工程在平台里的身份（手机铸的 UUID，存 SharedPreferences，重开还是它）。 */
    private fun pkeyOf(projectPath: String): String = WizProject.pkey(ctx, projectPath)

    private suspend fun pollLoop(job: Long) {
        var waited = 0
        while (waited < 900) {                       // 上限 ~3 小时（900×12s），超时如实说
            delay(12_000)
            waited++
            val d = runCatching { io { get("/oralwiz?job=$job") } }.getOrNull() ?: continue
            val st = d.optString("status", "")
            _ui.update { it.copy(jobStatus = st, jobStep = d.optString("step", ""), jobErr = d.optString("err").ifBlank { null }) }
            if (st == "failed") return
            if (st == "ready") { _ui.update { it.copy(done = true) }; return }
        }
        _ui.update { it.copy(jobErr = "等太久了，去「我的口播」里再看一眼") }
    }

    /** 成片：拉字节到 App 的媒体目录，回调回本地文件（放时间轴是主线程的活，在回调里做）。 */
    fun fetchOut(onDone: (File?) -> Unit) {
        val job = _ui.value.jobId
        if (job <= 0) { onDone(null); return }
        viewModelScope.launch {
            val f = runCatching {
                val b = io { bytes("/oralwiz/file?job=$job") } ?: error("没拿到文件")
                val dir = File(ctx.filesDir, "media"); dir.mkdirs()
                File(dir, "wiz-$job.mp4").also { it.writeBytes(b) }
            }.getOrNull()
            onDone(f)
        }
    }

    override fun onCleared() {
        try { recorder?.release() } catch (_: Exception) { }
    }
}

// ── 界面 ──────────────────────────────────────────────────────────────────────

private val STEPS = listOf("稿子", "改写", "声音", "场景", "生成", "进度")

/**
 * 六步向导。布局死规矩（12-26 装机反馈「下一步按钮看不到就没法往下走」）：
 * 步进条钉顶、内容自己滚（weight 吃剩余高度）、**每步的主操作钉在抽屉最底下**——
 * 内容再长也滚不掉按钮，主按钮永远一眼可见。
 */
@Composable
fun WizSheet(vm: WizSheetViewModel, editor: EditorViewModel, projectPath: String, startMode: Int = 0, onDismiss: () -> Unit) {
    val ui by vm.ui.collectAsState()
    LaunchedEffect(Unit) { vm.load() }
    LaunchedEffect(startMode) { vm.applyStart(startMode) }
    val context = LocalContext.current

    // 选视频器装在最顶层：第①步的卡片点它，以后底部按钮也点它。
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val f = File(context.cacheDir, "wiz-src.mp4")
        try { context.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { i.copyTo(it) } } } catch (_: Exception) { }
        if (f.isFile && f.length() > 0) vm.fromVideo(f)
    }
    val pickVideo = {
        pick.launch(androidx.activity.result.PickVisualMediaRequest(
            androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    ToolPanel("数字人口播向导", onClose = onDismiss, scroll = false, padding = PaddingValues(0.dp)) {
        // 步进条（step 0/1 都算「稿子」这一格；6＝进度那格）
        val cur = if (ui.step <= 1) 0 else ui.step - 1
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((n, label) in STEPS.withIndex()) {
                val on = cur == n
                val passed = cur > n
                Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(6.dp))
                        .background(if (on) ConcatColors.accent.copy(alpha = .22f) else if (passed) ConcatColors.green.copy(alpha = .14f) else ConcatColors.fgDim.copy(alpha = .08f))
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, fontSize = 10.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                        color = if (on) ConcatColors.accent else ConcatColors.fgMuted)
                }
            }
        }

        if (!ui.signedIn) {
            Text("先去登录（设置→账号），回来就能接着做。", color = ConcatColors.warn, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
            return@ToolPanel
        }

        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (ui.step) {
                0, 1 -> StepSource(vm, ui, pickVideo)
                2 -> StepDraft(vm, ui)
                3 -> StepVoice(vm, ui)
                4 -> StepScene(vm, ui)
                5 -> StepGo(vm, ui)
                6 -> StepWait(vm, ui)
            }
            Spacer(Modifier.height(6.dp))
        }

        WizFoot(vm, ui, editor, projectPath, pickVideo, Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(top = 6.dp, bottom = 16.dp))
    }
}

/**
 * 稿子来源：路在**加素材入口**就选好了（12-26 人令），这里只渲染选中的那一条——
 * 顶上留一行小 chip 当换路出口（⛔再摆三张大卡，界面要清爽）。主按钮在底部钉着。
 */
@Composable
private fun StepSource(vm: WizSheetViewModel, ui: WizUi, pickVideo: () -> Unit) {
    val mode = if (ui.step == 1) 2 else ui.srcMode
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(0 to "链接下载", 1 to "手机视频", 2 to "手写稿子").forEach { (m, label) ->
            FilterChip(selected = mode == m, enabled = !ui.srcBusy, onClick = { vm.setMode(m) },
                label = { Text(label, fontSize = 11.sp) })
        }
    }
    when (mode) {
        2 -> {
            Text("手写：把你想说的写下来（意思对就行，后面帮你改成口播稿）。", fontSize = 12.sp, color = ConcatColors.fgMuted)
            OutlinedTextField(value = ui.manualText, onValueChange = { vm.setManualText(it) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), minLines = 6, maxLines = 14,
                placeholder = { Text("例：我们店做装修的，想拍短视频获客……", fontSize = 12.sp) })
        }
        1 -> {
            Text("从手机挑一个拍好的视频，我把它里面的话听写成稿。", fontSize = 12.sp, color = ConcatColors.fgMuted)
            SourceCard("从手机相册选视频", "选完自动上传＋听写（几十秒），出来就是稿子", enabled = !ui.srcBusy, onClick = pickVideo)
        }
        else -> {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .border(1.dp, ConcatColors.accent.copy(alpha = .45f), RoundedCornerShape(10.dp)).padding(12.dp),
            ) {
                Text("贴一个链接下载", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Text("抖音/B站/小红书都行——整段「复制打开抖音…」口令直接粘，不用剪链接", fontSize = 11.sp, color = ConcatColors.fgMuted)
                OutlinedTextField(
                    value = ui.link, onValueChange = { t -> vm.setLink(t) },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp), singleLine = true,
                    placeholder = { Text("https://…", fontSize = 12.sp) })
            }
        }
    }
    if (ui.srcBusy) JobProgress(ui.srcStage.ifBlank { "处理中" }, 0f)
    ui.srcErr?.let { Text(it, color = ConcatColors.danger, fontSize = 12.sp) }
}

@Composable
private fun SourceCard(title: String, sub: String, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .border(1.dp, ConcatColors.fgDim.copy(alpha = .3f), RoundedCornerShape(10.dp))
            .clickable(enabled = enabled) { onClick() }.padding(12.dp),
    ) {
        Column {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            Text(sub, fontSize = 11.sp, color = ConcatColors.fgMuted)
        }
    }
}

@Composable
private fun StepDraft(vm: WizSheetViewModel, ui: WizUi) {
    Text("② 改成口播稿（意思不变，排比短句，分好镜）", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    Text(ui.srcText.take(60) + (if (ui.srcText.length > 60) "…" else ""), fontSize = 11.sp, color = ConcatColors.fgDim, maxLines = 2)
    if (ui.draftBusy) { JobProgress("改写中（几十秒）", 0f); return }
    OutlinedButton(onClick = { vm.backToSource() }) { Text("改稿子（回上一步）") }
    ui.draftErr?.let { Text(it, color = ConcatColors.danger, fontSize = 12.sp) }
    if (ui.draft.isNotBlank()) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ConcatColors.fgDim.copy(alpha = .06f)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("改好的稿子：", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(ui.draft, fontSize = 13.sp)
            if (ui.cut.isNotEmpty()) Text("删掉的：" + ui.cut.joinToString("、"), fontSize = 11.sp, color = ConcatColors.fgDim)
            Text("分成 ${ui.segs.size} 段，每段一个动作。不对就点下面「再改一遍」。", fontSize = 11.sp, color = ConcatColors.fgMuted)
        }
        OutlinedButton(onClick = { vm.doRewrite() }) { Text("再改一遍") }
    }
}

@Composable
private fun StepVoice(vm: WizSheetViewModel, ui: WizUi) {
    val context = LocalContext.current
    // 录音走和配音台（Voiceover）同一套闸：先要麦克风，不给就明说。
    var pending by remember { mutableStateOf(-1) }
    val askMic = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted && pending >= 0) vm.startRecord(pending); pending = -1 }
    fun rec(i: Int) {
        if (ui.recSeg == i) { vm.stopRecord(); return }
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO)
            == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) vm.startRecord(i) else { pending = i; askMic.launch(android.Manifest.permission.RECORD_AUDIO) }
    }
    Text("③ 声音：选个音色 AI 配音，或每段自己录", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ui.voices.take(6).forEach { v ->
            FilterChip(selected = ui.voiceSel == v.id, onClick = { vm.setVoice(v.id) },
                label = { Text(v.name.take(6), fontSize = 11.sp, maxLines = 1) })
        }
    }
    for (s in ui.segs) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .border(1.dp, if (s.audio.isNotBlank()) ConcatColors.green.copy(alpha = .5f) else ConcatColors.fgDim.copy(alpha = .25f), RoundedCornerShape(10.dp))
            .padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("第${s.i}段 · ${"%.0f".format(s.sec)}s", fontSize = 11.sp, color = ConcatColors.fgDim)
                Spacer(Modifier.weight(1f))
                if (s.audio.isNotBlank()) Text("✓ ${s.audioName}", fontSize = 11.sp, color = ConcatColors.green)
            }
            var t by remember(s.i) { mutableStateOf(s.text) }
            OutlinedTextField(value = t, onValueChange = { t = it; vm.editSeg(s.i, it) },
                modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 4, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp))
            if (s.busy) { JobProgress("这段的声音在做…", 0f) }
            s.err?.let { Text(it, color = ConcatColors.danger, fontSize = 11.sp) }
            if (!s.busy) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.dubSeg(s.i) }, enabled = ui.voiceSel > 0) {
                        Text(if (s.audio.isNotBlank()) "重配" else "AI 配音")
                    }
                    OutlinedButton(onClick = { rec(s.i) }) {
                        Text(if (ui.recSeg == s.i) "■ 停（上传）" else if (s.audio.isNotBlank()) "重录" else "自己录")
                    }
                }
            }
        }
    }
    OutlinedButton(onClick = { vm.step(2) }) { Text("回改稿") }
}

@Composable
private fun StepScene(vm: WizSheetViewModel, ui: WizUi) {
    Text("④ 场景：挑人物和背景（平台预设，只能选不能改）", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    Text("人物", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ui.chars.forEach { c ->
            FilterChip(selected = ui.charId == c.id, onClick = { vm.setChar(c.id) },
                label = { Text(c.name.take(8), fontSize = 11.sp, maxLines = 1) })
        }
        if (ui.chars.isEmpty()) Text("（清单空着，去平台看一眼）", fontSize = 11.sp, color = ConcatColors.fgDim)
    }
    Text("背景", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ui.scenes.forEach { s ->
            FilterChip(selected = ui.sceneId == s.id, onClick = { vm.setScene(s.id) },
                label = { Text(s.name.take(8), fontSize = 11.sp, maxLines = 1) })
        }
        if (ui.scenes.isEmpty()) Text("（清单空着）", fontSize = 11.sp, color = ConcatColors.fgDim)
    }
    OutlinedButton(onClick = { vm.step(3) }) { Text("回配音") }
}

@Composable
private fun StepGo(vm: WizSheetViewModel, ui: WizUi) {
    Text("⑤ 生成", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    val total = ui.segs.sumOf { it.sec }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("${ui.segs.size} 段 · 大约 ${"%.0f".format(total)} 秒成片", fontSize = 12.sp)
        Text("动作我们自动配好（讲重点比手势、排比开合手），你只管等。", fontSize = 11.sp, color = ConcatColors.fgMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("480" to "480P 快点出", "720" to "720P 清楚点").forEach { (v, label) ->
                FilterChip(selected = ui.res == v, onClick = { vm.setRes(v) }, label = { Text(label, fontSize = 11.sp) })
            }
        }
    }
    ui.jobErr?.let { Text(it, color = ConcatColors.danger, fontSize = 12.sp) }
    OutlinedButton(onClick = { vm.step(4) }) { Text("回场景") }
}

@Composable
private fun StepWait(vm: WizSheetViewModel, ui: WizUi) {
    Text("⑥ 生成中", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    val stage = when {
        ui.done -> "好了！"
        ui.jobStatus == "failed" -> "没成"
        ui.jobStep.startsWith("gen") -> "第 ${ui.jobStep.removePrefix("gen ").trim()} 段在生成…"
        ui.jobStep == "refcut" -> "在配动作…"
        ui.jobStep == "merge" -> "在拼成片…"
        ui.jobStatus == "queued" -> "排队中…"
        else -> "在做了…"
    }
    JobProgress(stage, if (ui.done) 1f else 0f)
    Text("一共 ${ui.segs.size} 段，一段几分钟。锁屏、切出去都不耽误——回来这里接着看。", fontSize = 11.sp, color = ConcatColors.fgMuted)
    ui.jobErr?.let { Text(it, color = ConcatColors.danger, fontSize = 12.sp) }
    if (ui.done) {
        OutlinedButton(onClick = {
            vm.ui.update { g -> g.copy(done = false, step = 0, jobId = 0, segs = emptyList(), draft = "", srcText = "", manualText = "", link = "") }
        }) { Text("再来一条") }
    }
}

/** 每步的主操作钉死在抽屉底部——内容再长也滚不掉（12-26 人反馈的根修）。 */
@Composable
private fun WizFoot(vm: WizSheetViewModel, ui: WizUi, editor: EditorViewModel, projectPath: String,
                    pickVideo: () -> Unit, modifier: Modifier) {
    val primary = modifier
    val wide = Modifier.fillMaxWidth()
    when (ui.step) {
        0 -> if (ui.srcMode == 1) Button(onClick = { pickVideo() }, enabled = !ui.srcBusy, modifier = primary.then(wide)) {
            Text(if (ui.srcBusy) "听写中…（可关向导，回来接着看）" else "① 从手机相册选视频")
        } else Button(onClick = { vm.fromLink() }, enabled = !ui.srcBusy && ui.link.isNotBlank(), modifier = primary.then(wide)) {
            Text(if (ui.srcBusy) "听写中…（可关向导，回来接着看）" else "⬇ 下载这个链接，听写成稿")
        }
        1 -> Button(onClick = { vm.fromManual(ui.manualText) }, enabled = !ui.srcBusy && ui.manualText.isNotBlank(), modifier = primary.then(wide)) {
            Text("下一步：帮我改写成口播稿")
        }
        2 -> when {
            ui.draftBusy -> Button(onClick = { }, enabled = false, modifier = primary.then(wide)) { Text("改写中（几十秒）…") }
            ui.draft.isBlank() -> Button(onClick = { vm.doRewrite() }, modifier = primary.then(wide)) { Text("帮我改写成口播稿") }
            else -> Button(onClick = { vm.step(3) }, modifier = primary.then(wide)) { Text("没问题，下一步：配音") }
        }
        3 -> Button(onClick = { vm.step(4) }, enabled = ui.segs.isNotEmpty() && ui.segs.all { it.audio.isNotBlank() }, modifier = primary.then(wide)) {
            Text("下一步：选场景（${ui.segs.count { it.audio.isNotBlank() }}/${ui.segs.size} 段有声音）")
        }
        4 -> Button(onClick = { vm.step(5) }, enabled = ui.charId > 0 || ui.sceneId > 0, modifier = primary.then(wide)) { Text("下一步：生成") }
        5 -> Button(onClick = { vm.submit(projectPath) }, enabled = !ui.srcBusy, modifier = primary.then(wide)) { Text("开始生成（不用守着）") }
        6 -> {
            var placed by remember(ui.jobId) { mutableStateOf(false) }
            when {
                ui.done -> Button(onClick = {
                    vm.fetchOut { f -> if (f != null) { editor.placeFetched(f.absolutePath, "口播成片"); placed = true } }
                }, enabled = !placed, modifier = primary.then(wide)) { Text(if (placed) "✓ 已放到时间轴" else "放到时间轴") }
                ui.jobStatus == "failed" -> Button(onClick = { vm.backToSource() }, modifier = primary.then(wide)) { Text("回去看看稿子") }
                else -> Button(onClick = { }, enabled = false, modifier = primary.then(wide)) { Text("生成中… 可关向导去忙别的") }
            }
        }
    }
}
