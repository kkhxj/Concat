// SPDX-License-Identifier: AGPL-3.0-or-later

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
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
import androidx.compose.foundation.layout.imePadding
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
    var audioUrl: String = "",             // zx.28 配音回干音的 url（试听就放它；录音行没有留空）
    var busy: Boolean = false,
    var err: String? = null,
    var sceneId: Long = 0L,               // zx.28 按句定场景：0＝跟全篇背景
)

/** zx.28 动作候选＝平台动作库标准件（/oralwiz/options 回），默认按 role 映射预选。 */
internal data class WizAction(val slug: String, val name: String, val role: String, val sec: Double)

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
    val script: String = "",                  // zx.28 ②稿子大框（来源稿/AI定稿都在这，⛔只读页——人令「识别完就能改」）
    val segBase: String = "",                 // 当前 segs 对应的原文：框里改得跟它不一致，下一步就重新分段
    val rewritten: Boolean = false,           // AI 是否已改写（决定按钮形态；改写后仍可再改再分）
    val playSeg: Int = -1,                    // zx.28 试听中的段（-1＝没在放）
    val draftBusy: Boolean = false,
    val draft: String = "",
    val draftErr: String? = null,
    val kept: List<String> = emptyList(),
    val cut: List<String> = emptyList(),
    val segs: List<WizSeg> = emptyList(),
    val voices: List<WizVoice> = emptyList(),
    val voiceSel: Long = 0,
    val chars: List<WizPic> = emptyList(),
    val scenes: List<WizPic> = emptyList(),      // zx.28：走 /oralwiz/options（scene_ref 章），⛔anchors 里那份恒空清单
    val actions: List<WizAction> = emptyList(),
    val roleMap: Map<String, String> = emptyMap(),  // zx.28：动作默认预选的尺（hook→a01…，与服务端 oral_refcut 同源）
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
            // zx.28 人令「只留沐遥在用的那一把，其他删掉，后面要再加」：白名单走 options（app_config.wiz_voice_ids），
            // ⛔动 voice_lib 全表——配音台/网页还在用，加嗓子＝改一行配置零出包。
            val op = runCatching { io { get("/oralwiz/options") } }.getOrNull()
            val vids = ArrayList<Long>()
            op?.optJSONArray("voices")?.let { ar ->
                for (i in 0 until ar.length()) vids += ar.optJSONObject(i)?.optLong("id", 0L) ?: 0L
            }
            val v = runCatching { io { get("/voices") } }.getOrNull()
            if (v != null) {
                val list = ArrayList<WizVoice>()
                for (arr in listOf(v.optJSONArray("system"), v.optJSONArray("mine"))) {
                    if (arr == null) continue
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optLong("id")
                        if (vids.isNotEmpty() && id !in vids) continue
                        list += WizVoice(id, o.optString("name").ifBlank { "#$id" }, o.optString("kind"))
                    }
                }
                _ui.update { it.copy(voices = list, voiceSel = if (it.voiceSel == 0L) list.firstOrNull()?.id ?: 0L else it.voiceSel) }
            }
            val a = runCatching { io { get("/oral/anchors") } }.getOrNull()
            val cs = ArrayList<WizPic>()
            val arr = a?.optJSONArray("rows") ?: a?.optJSONArray("anchors")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optLong("id", 0L)
                    if (id <= 0) continue
                    if (o.optString("kind") == "character_ref")
                        cs += WizPic(id, o.optString("name").ifBlank { "#$id" })
                }
            }
            // zx.28 人令「按句定场景＋动作」：候选走 /oralwiz/options（旧界面场景恒空＝在 anchors 里拼 kind，那份没场景章）。
            // 功能标准化⛔等数据：池里几个选几个；默认给全篇挑第一枚场景，动作在改写那步已按 role 预选好。
            val ss = ArrayList<WizPic>()
            val acts = ArrayList<WizAction>()
            op?.optJSONArray("scenes")?.let { ar ->
                for (i in 0 until ar.length()) {
                    val o = ar.optJSONObject(i) ?: continue
                    val id = o.optLong("id", 0L)
                    if (id > 0) ss += WizPic(id, o.optString("name").ifBlank { "#$id" })
                }
            }
            op?.optJSONArray("actions")?.let { ar ->
                for (i in 0 until ar.length()) {
                    val o = ar.optJSONObject(i) ?: continue
                    acts += WizAction(o.optString("slug"), o.optString("name").ifBlank { o.optString("slug") },
                        o.optString("role"), o.optDouble("sec", 0.0))
                }
            }
            val rm = LinkedHashMap<String, String>()
            op?.optJSONObject("roleMap")?.let { o -> o.keys().forEach { k -> rm[k] = o.optString(k) } }
            _ui.update { it.copy(chars = cs, scenes = ss, actions = acts, roleMap = rm,
                sceneId = if (it.sceneId == 0L) ss.firstOrNull()?.id ?: 0L else it.sceneId) }
            // 续查：没完的向导单回来接着看
            val mine = runCatching { io { get("/oralwiz/mine") } }.getOrNull()
            val rows = mine?.optJSONArray("rows")
            if (rows != null && rows.length() > 0) {
                val r = rows.optJSONObject(0)
                val st = r.optString("status")
                val job = r.optLong("id")
                _ui.update { it.copy(jobId = job, jobStatus = st, jobStep = r.optString("step"),
                    jobErr = r.optString("err").ifBlank { null }, done = st == "ready", step = 5) }
                if (st == "queued" || st == "running") pollLoop(job)     // 回来接着看没完的单
            }
        }
    }

    fun step(n: Int) { _ui.update { it.copy(step = n) } }
    fun setLink(t: String) { _ui.update { it.copy(link = t) } }
    fun setScript(t: String) { _ui.update { it.copy(script = t) } }

    /** 入口选好的路（12-26 人令三选一前置）：只在还停在稿子阶段时踩；单子跑着 ⛔别打断进度。 */
    fun applyStart(m: Int) { _ui.update { if (it.step <= 1) setModeIn(it, m) else it } }

    /** 向导内换来源（顶上小 chip）：随时可换（busy 时 chip 自己禁用）。 */
    fun setMode(m: Int) { _ui.update { setModeIn(it, m) } }

    private fun setModeIn(g: WizUi, m: Int): WizUi =
        // zx.28 步序合并：手写稿＝②的大框本身，点 chip 直接进；链接/手机留①等来料；已走到后面的换路⛔打断稿子。
        g.copy(
            srcMode = m,
            step = when {
                g.step > 1 -> g.step
                m == 2 -> 1
                else -> 0
            },
            srcErr = null,
        )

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
                // zx.28 人令「识别完直接就能改，⛔多看一页」：听写成功＝进②大框（内容可编辑），不在停一页只读展示
                _ui.update { it.copy(srcBusy = false, srcStage = "", srcText = text, script = text,
                    rewritten = false, segBase = "", segs = emptyList(), step = 1) }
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
                val text = d.optString("text", "")
                if (text.isBlank()) throw IllegalStateException("没听出文字（素材里没人说话？）")
                _ui.update { it.copy(srcBusy = false, srcStage = "", srcText = text, script = text,
                    rewritten = false, segBase = "", segs = emptyList(), step = 1) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(srcBusy = false, srcStage = "", srcErr = show(e)) }
            }
        }
    }

    /**
     * zx.28 人令「精简流程」：②这一页既能 AI 改写、也能**跳过改写直接配音**——
     * 不重写就在 App 里按标点分段（首句 hook／尾句 close／中间 beat，动作按库尺预选）。
     * 框里改过字（≠ segBase）才重分；没动就保住已有的段和声音。
     */
    fun toVoice() {
        _ui.update { g ->
            val sc = g.script.trim()
            when {
                sc.isBlank() -> g.copy(jobErr = "先把稿子写进来（10 字以上）")
                g.segs.isNotEmpty() && g.segBase == sc -> g.copy(step = 2, jobErr = null)
                else -> g.copy(segs = splitSegs(sc, g.roleMap), segBase = sc, step = 2, jobErr = null)
            }
        }
    }

    // ── ② 稿子：可编辑＋AI 改写（改写回填同一框，zx.28 步序合并） ──────────────
    fun doRewrite() {
        val text = _ui.value.script.trim()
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
                        val role = o.optString("role")
                        // zx.28：段没带 slug 就按 role 用库尺预选（与服务端 oral_refcut 的 ROLE_MAP 同源）——「默认给它选上」
                        val slug = o.optString("slug").ifBlank { _ui.value.roleMap[role].orEmpty() }
                        segs += WizSeg(i + 1, o.optString("text"), role, o.optDouble("sec", 6.0), slug)
                    }
                }
                val kept = strList(d.optJSONArray("kept"))
                val cut = strList(d.optJSONArray("cut"))
                // 改好的定稿**回填大框**：还想动就接着改，点「下一步：配音」按框里的现文重新分段
                val fin = d.optString("draft")
                _ui.update { it.copy(draftBusy = false, draft = fin, script = fin.ifBlank { it.script },
                    segs = segs, segBase = fin, rewritten = true, kept = kept, cut = cut, step = 1) }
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

    fun backToSource() { _ui.update { it.copy(step = 0) } }

    private fun strList(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    // ── ③ 声音（每段 AI 配音 / 自己录） ──────────────────────────────────────
    fun setVoice(id: Long) { _ui.update { it.copy(voiceSel = id) } }

    /** 统一 AI 配音（zx.29 人令）：只补还缺声音的段；每段自己轮询自己回填，服务端排队闸（cap=5）兜并发。 */
    fun dubAll() {
        _ui.value.segs.filter { it.audio.isBlank() && !it.busy }.forEach { dubSeg(it.i) }
    }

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
                    if (s.i == i) s.copy(busy = false, audio = ref, audioUrl = d.optString("url"),
                        audioName = "配音 #" + id) else s }) }
                // zx.28 口播前提「先试听才许开枪」：配完自动放这段干音，人耳朵过了才算数
                d.optString("url").takeIf { it.isNotBlank() }?.let { playTake(it, i) }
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

    // ── ④ 场景＋动作（预设候选，只能选；zx.28 起按句选） ─────────────────────────
    fun setChar(id: Long) { _ui.update { it.copy(charId = id) } }
    fun setScene(id: Long) { _ui.update { it.copy(sceneId = id) } }
    fun setRes(r: String) { _ui.update { it.copy(res = r) } }

    /** 某句单独换背景（0＝跟全篇）。改全篇时不冲掉已单独点过的句。 */
    fun setSegScene(i: Int, id: Long) {
        _ui.update { g -> g.copy(segs = g.segs.map { s -> if (s.i == i) s.copy(sceneId = id) else s }) }
    }

    /** 某句换动作（候选＝动作库那几枚，⛔自由挑库外的）。 */
    fun setSegSlug(i: Int, slug: String) {
        _ui.update { g -> g.copy(segs = g.segs.map { s -> if (s.i == i) s.copy(slug = slug) else s }) }
    }

    // ── ⑤⑥ 起单与进度 ───────────────────────────────────────────────────────
    fun submit(projectPath: String) {
        val ui = _ui.value
        if (ui.segs.isEmpty()) { _ui.update { it.copy(jobErr = "先把稿子弄进来") }; return }
        if (ui.segs.any { s -> s.audio.isBlank() }) { _ui.update { it.copy(jobErr = "还有段没配音/录音"); return } }
        if (ui.charId <= 0 && ui.sceneId <= 0) { _ui.update { it.copy(jobErr = "去选个人物和背景") }; return }
        val arr = JSONArray()
        for (s in ui.segs) {
            arr.put(JSONObject()
                .put("i", s.i).put("text", s.text).put("sec", s.sec)
                .put("role", s.role).put("slug", s.slug).put("audio", s.audio)
                // zx.28 按句定场景：发**生效值**（句没单独点就跟全篇）——服务端按这个折表演单元
                .put("sceneId", if (s.sceneId > 0L) s.sceneId else ui.sceneId))
        }
        val body = JSONObject()
            .put("pkey", pkeyOf(projectPath))
            .put("draft", ui.draft.ifBlank { ui.segs.joinToString("") { it.text } })
            .put("segs", arr)
            .put("charId", ui.charId).put("sceneId", ui.sceneId).put("res", ui.res)
        _ui.update { it.copy(jobErr = null, step = 5) }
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

    // ── 试听（zx.28）：放刚配好的干音，放完/出错自己灭灯——同配音台 Oral 的放法 ──
    private var player: MediaPlayer? = null

    /** tag＝段号（1 起）或 -2（音色试听）。 */
    fun playTake(url: String, tag: Int) {
        stopTake()
        if (url.isBlank()) return
        viewModelScope.launch {
            val f = runCatching { io { val dst = File(ctx.cacheDir, "wiz-take-$tag.m4a"); ZxAuth.download(url, dst); dst } }.getOrNull()
            if (f == null) { _ui.update { it.copy(playSeg = -1) }; return@launch }
            _ui.update { it.copy(playSeg = tag) }
            runCatching {
                MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setOnCompletionListener { _ui.update { it.copy(playSeg = -1) } }
                    setOnErrorListener { _, _, _ -> _ui.update { it.copy(playSeg = -1) }; true }
                    setDataSource(f.absolutePath)
                    prepare()
                    start()
                }
            }.onSuccess { player = it }.onFailure { _ui.update { it.copy(playSeg = -1) } }
        }
    }

    fun stopTake() {
        player?.let { runCatching { if (it.isPlaying) it.stop(); it.release() } }
        player = null
        _ui.update { it.copy(playSeg = -1) }
    }

    /** 音色试听：拿选中的嗓子配一句固定的话自动放（⛔加新付费口——就是配音同一个 /voicejobs）。 */
    fun auditionVoice() {
        val vid = _ui.value.voiceSel
        if (vid <= 0 || _ui.value.draftBusy) return
        _ui.update { it.copy(draftBusy = true, draftErr = null) }
        viewModelScope.launch {
            var url = ""
            try {
                val made = io { post("/voicejobs", JSONObject().put("voiceId", vid)
                    .put("text", "这片子值不值得拍，你听这三秒就知道。")) }
                val id = made.optLong("id", 0L)
                if (id <= 0) throw IllegalStateException(made.optString("err").ifBlank { "试听没排上" })
                var d = made
                var waited = 0
                while (d.optString("status") != "ready" && d.optString("status") != "failed" && waited < 120) {
                    delay(1000); waited++
                    d = runCatching { io { get("/voicejobs/$id") } }.getOrNull() ?: continue
                }
                if (d.optString("status") != "ready") throw IllegalStateException(d.optString("err").ifBlank { "试听没成" })
                url = d.optString("url")
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(draftBusy = false, draftErr = show(e)) }; return@launch
            }
            _ui.update { it.copy(draftBusy = false) }
            playTake(url, -2)
        }
    }

    override fun onCleared() {
        try { recorder?.release() } catch (_: Exception) { }
        runCatching { player?.release() }
        player = null
    }
}

// ── 界面 ──────────────────────────────────────────────────────────────────────

/**
 * 口播向导（zx.28 起 ①来源 ②稿子 ③配音 ④场景 ⑤确认 ⑥进度）。布局死规矩：
 * **步进条撤了**（12-26 人令二期「那排进度占空间，进哪页说哪页的事」）；
 * 内容自己滚（weight 吃剩余高度）、主操作钉抽屉底（装机反馈的根修保留）；
 * 抽屉整体吃 imePadding——键盘弹出把输入框顶到键盘上方，打字看得见自己输入什么。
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

    ToolPanel("数字人口播向导", onClose = onDismiss, modifier = Modifier.imePadding(), scroll = false, padding = PaddingValues(0.dp)) {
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
                0 -> StepSource(vm, ui, pickVideo)
                1 -> StepText(vm, ui)
                2 -> StepVoice(vm, ui)
                3 -> StepScene(vm, ui)
                4 -> StepGo(vm, ui)
                5 -> StepWait(vm, ui)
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
    val mode = ui.srcMode
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(0 to "链接下载", 1 to "手机视频", 2 to "手写稿子").forEach { (m, label) ->
            FilterChip(selected = mode == m, enabled = !ui.srcBusy, onClick = { vm.setMode(m) },
                label = { Text(label, fontSize = 11.sp) })
        }
    }
    when (mode) {
        2 -> {
            // zx.28 步序合并：手写不再有「填了再点下一步」这一节——底下就是输入框本身
            Text("把你想说的写下来（意思对就行，后面帮你改成口播稿）。", fontSize = 12.sp, color = ConcatColors.fgMuted)
            OutlinedButton(onClick = { vm.step(1) }) { Text("去输入框") }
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

/** ② 稿子（zx.28 合并页）：听写结果/手写都进这个**可编辑**大框；AI 改写回填同框；能跳改写直接配音。 */
@Composable
private fun StepText(vm: WizSheetViewModel, ui: WizUi) {
    when {
        ui.srcMode == 2 -> Text("② 请输入口播稿", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        ui.rewritten -> Text("② 改成口播稿了，这版你满意吗？", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        else -> Text("② 听写出来的稿子（可以直接改）", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
    Text(when {
        ui.srcMode == 2 -> "想到什么写什么，意思对就行——可以让 AI 帮你改成口播稿，也可以就这样直接配音。"
        ui.rewritten -> "底下这个框你还能接着改；不满意就再让 AI 改一遍；行了就下一步配音。"
        else -> "这是从视频里听出来的 ${ui.script.length} 个字，听错的地方直接改；可以叫 AI 顺成口播稿，也可以不改直接配音。"
    }, fontSize = 11.sp, color = ConcatColors.fgMuted)
    OutlinedTextField(value = ui.script, onValueChange = { vm.setScript(it) },
        modifier = Modifier.fillMaxWidth(), minLines = 6, maxLines = 16,
        placeholder = { Text("例：我们店做装修的，想拍短视频获客……", fontSize = 12.sp) })
    if (ui.draftBusy) JobProgress("改写中（几十秒）…", 0f)
    ui.draftErr?.let { Text(it, color = ConcatColors.danger, fontSize = 12.sp) }
    if (ui.rewritten) {
        if (ui.cut.isNotEmpty()) Text("删掉的冗余：" + ui.cut.joinToString("、"), fontSize = 11.sp, color = ConcatColors.fgDim)
        if (ui.kept.isNotEmpty()) Text("保留的卖点：" + ui.kept.joinToString("、"), fontSize = 11.sp, color = ConcatColors.fgDim)
    }
    if (ui.segs.isNotEmpty() && ui.script.trim() != ui.segBase)
        Text("稿子改过了：下一步会按新稿重新分段。", fontSize = 11.sp, color = ConcatColors.warn)
    OutlinedButton(onClick = { vm.backToSource() }) { Text("换个来源") }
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
    // zx.29 人令：回上一步要一眼看得见（⛔埋滚动区底下）＋统一一把配完（逐句的钮保留，两种都要）
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("③ 配音：每段能立刻试听", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = { vm.step(1) }) { Text("← 回改稿", fontSize = 12.sp) }
    }
    // zx.28 人令：向导只留沐遥在用的一把（白名单在 app_config.wiz_voice_ids，后面要再加＝改配置⛔出包）＋试听闸
    if (ui.voices.size <= 1) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("音色：" + (ui.voices.firstOrNull()?.name ?: "平台定档那把"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            OutlinedButton(onClick = { vm.auditionVoice() }, enabled = ui.voiceSel > 0 && !ui.draftBusy) {
                Text(if (ui.draftBusy) "试听制作中…" else if (ui.playSeg == -2) "■ 停" else "▶ 试听嗓子")
            }
        }
    } else Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ui.voices.take(6).forEach { v ->
            FilterChip(selected = ui.voiceSel == v.id, onClick = { vm.setVoice(v.id) },
                label = { Text(v.name.take(6), fontSize = 11.sp, maxLines = 1) })
        }
    }
    // zx.29 人令「单个全部都要有」：统一一把 AI 配完（只配还缺的，⛔覆盖已配好的），逐句的钮照旧在每张卡里
    val todo = ui.segs.count { it.audio.isBlank() }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { vm.dubAll() }, enabled = todo > 0 && ui.voiceSel > 0) {
            Text(if (todo > 0) "⚡ 全部 AI 配音（还差 $todo 段）" else "✓ 每段都有声音了", fontSize = 12.sp)
        }
        Text("也可以逐段「自己录」", fontSize = 11.sp, color = ConcatColors.fgDim)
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
                    // zx.28 试听：配完自动放过一遍，这里随时可重听（自己录的行没 url，不摆钮）
                    if (s.audioUrl.isNotBlank()) OutlinedButton(
                        onClick = { if (ui.playSeg == s.i) vm.stopTake() else vm.playTake(s.audioUrl, s.i) },
                    ) { Text(if (ui.playSeg == s.i) "■ 停" else "▶ 试听") }
                }
            }
        }
    }
}

/**
 * zx.28 跳过 AI 改写也能走：App 里按标点分段（首句 hook／尾句 close／中间 beat），
 * 动作按库尺预选（同服务端 oral_refcut 的 ROLE_MAP 口径），④屏里照样可换。
 */
private fun splitSegs(text: String, roleMap: Map<String, String>): List<WizSeg> {
    val raw = text.split(Regex("[。！？!?；;\\n]+")).map { it.trim() }.filter { it.isNotBlank() }
    val merged = ArrayList<String>()
    for (p in raw) {
        val last = merged.size - 1
        if (last >= 0 && merged[last].length < 8) merged[last] = merged[last] + "，" + p else merged.add(p)
    }
    if (merged.isEmpty()) return emptyList()
    return merged.mapIndexed { idx, t ->
        val role = when {
            idx == 0 -> "hook"
            idx == merged.size - 1 -> "close"
            else -> "beat"
        }
        WizSeg(idx + 1, t, role, (t.length / 4.5).coerceIn(4.5, 9.5), roleMap[role].orEmpty())
    }
}

/** 表演单元数＝连续同背景（生效值）折一段，与服务端 submit 的折法同口径。 */
private fun sceneUnits(ui: WizUi): Int {
    var n = 0
    var prev = -1L
    for (s in ui.segs) {
        val e = if (s.sceneId > 0L) s.sceneId else ui.sceneId
        if (e != prev) { n++; prev = e }
    }
    return n
}

@Composable
private fun StepScene(vm: WizSheetViewModel, ui: WizUi) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("④ 按句定场景和动作", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = { vm.step(2) }) { Text("← 回配音", fontSize = 12.sp) }   // zx.29：回上一步钉在页头
    }
    Text("一样的背景接着拍＝一段；换背景就分成两段（现在共 ${sceneUnits(ui)} 个表演单元）",
        fontSize = 11.sp, color = ConcatColors.fgDim)
    Text("人物（全片共用）", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ui.chars.forEach { c ->
            FilterChip(selected = ui.charId == c.id, onClick = { vm.setChar(c.id) },
                label = { Text(c.name.take(8), fontSize = 11.sp, maxLines = 1) })
        }
        if (ui.chars.isEmpty()) Text("（清单空着，去平台看一眼）", fontSize = 11.sp, color = ConcatColors.fgDim)
    }
    Text("全篇背景（没单独改的句都跟它）", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        ui.scenes.forEach { s ->
            FilterChip(selected = ui.sceneId == s.id, onClick = { vm.setScene(s.id) },
                label = { Text(s.name.take(8), fontSize = 11.sp, maxLines = 1) })
        }
        if (ui.scenes.isEmpty()) Text("（背景在进货，先只用人物原景）", fontSize = 11.sp, color = ConcatColors.fgDim)
    }
    // 逐句卡：这句的台词摘要＋背景（默认跟全篇）＋动作（改写时已按台词预选，只能在库里换）
    for (s in ui.segs) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .border(1.dp, ConcatColors.fgDim.copy(alpha = .25f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // zx.28 人令「选场景时能看到台词」：整句摆出来（长了才截），⛔一行小字糊弄
            Text("句${s.i} · ${s.text.take(60)}${if (s.text.length > 60) "…" else ""}",
                fontSize = 12.sp, color = ConcatColors.fg, maxLines = 3)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("景", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = ConcatColors.fgDim)
                FilterChip(selected = s.sceneId == 0L, onClick = { vm.setSegScene(s.i, 0L) },
                    label = { Text("跟全篇", fontSize = 11.sp) })
                ui.scenes.forEach { sc ->
                    FilterChip(selected = s.sceneId == sc.id, onClick = { vm.setSegScene(s.i, sc.id) },
                        label = { Text(sc.name.take(8), fontSize = 11.sp, maxLines = 1) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("动", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = ConcatColors.fgDim)
                ui.actions.forEach { ac ->
                    FilterChip(selected = s.slug == ac.slug || s.slug.startsWith(ac.slug + "-"),
                        onClick = { vm.setSegSlug(s.i, ac.slug) },
                        label = { Text(ac.name.take(12), fontSize = 11.sp, maxLines = 1) })
                }
                if (ui.actions.isEmpty() && s.slug.isNotBlank()) Text("✓ ${s.slug}", fontSize = 11.sp, color = ConcatColors.green)
            }
            // 人令「看到关联动作的描述」：选中的动作单独报一行全称＋秒数
            val selAct = ui.actions.firstOrNull { s.slug == it.slug || s.slug.startsWith(it.slug + "-") }
            if (selAct != null) Text("这句动作：${selAct.name}（约 ${"%.1f".format(selAct.sec)} 秒）",
                fontSize = 11.sp, color = ConcatColors.fgMuted)
        }
    }
}

@Composable
private fun StepGo(vm: WizSheetViewModel, ui: WizUi) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("⑤ 生成", fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = { vm.step(3) }) { Text("← 回场景", fontSize = 12.sp) }   // zx.29：回上一步钉在页头
    }
    val total = ui.segs.sumOf { it.sec }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("${ui.segs.size} 段 · 大约 ${"%.0f".format(total)} 秒成片 · ${sceneUnits(ui)} 个表演单元", fontSize = 12.sp)
        Text("动作和背景按你上一屏点的来（没点的跟全篇），同背景的段会接着拍不跳画面，你只管等。", fontSize = 11.sp, color = ConcatColors.fgMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("480" to "480P 快点出", "720" to "720P 清楚点").forEach { (v, label) ->
                FilterChip(selected = ui.res == v, onClick = { vm.setRes(v) }, label = { Text(label, fontSize = 11.sp) })
            }
        }
    }
    ui.jobErr?.let { Text(it, color = ConcatColors.danger, fontSize = 12.sp) }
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
            vm.ui.update { g -> g.copy(done = false, step = 0, jobId = 0, segs = emptyList(), draft = "",
                srcText = "", link = "", script = "", segBase = "", rewritten = false, kept = emptyList(), cut = emptyList()) }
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
        0 -> when {
            ui.srcMode == 2 -> Button(onClick = { vm.step(1) }, modifier = primary.then(wide)) { Text("去输入口播稿") }
            ui.srcMode == 1 -> Button(onClick = { pickVideo() }, enabled = !ui.srcBusy, modifier = primary.then(wide)) {
                Text(if (ui.srcBusy) "听写中…（可关向导，回来接着看）" else "① 从手机相册选视频")
            }
            else -> Button(onClick = { vm.fromLink() }, enabled = !ui.srcBusy && ui.link.isNotBlank(), modifier = primary.then(wide)) {
                Text(if (ui.srcBusy) "听写中…（可关向导，回来接着看）" else "⬇ 下载这个链接，听写成稿")
            }
        }
        // zx.28 人令「识别＋改写精简成一屏」：②页两条腿并列——AI 改写可选，直接下一步配音也行
        1 -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = primary.then(wide)) {
            OutlinedButton(onClick = { vm.doRewrite() }, enabled = !ui.draftBusy && ui.script.isNotBlank(), modifier = Modifier.weight(1f)) {
                Text(if (ui.draftBusy) "改写中（几十秒）…" else "✍ AI 改写")
            }
            Button(onClick = { vm.toVoice() }, enabled = !ui.draftBusy && ui.script.isNotBlank(), modifier = Modifier.weight(1.25f)) {
                Text("下一步：配音")
            }
        }
        2 -> Button(onClick = { vm.step(3) }, enabled = ui.segs.isNotEmpty() && ui.segs.all { it.audio.isNotBlank() }, modifier = primary.then(wide)) {
            Text("下一步：按句选场景（${ui.segs.count { it.audio.isNotBlank() }}/${ui.segs.size} 段有声音）")
        }
        3 -> Button(onClick = { vm.step(4) }, enabled = ui.charId > 0 || ui.sceneId > 0, modifier = primary.then(wide)) { Text("下一步：生成") }
        4 -> Button(onClick = { vm.submit(projectPath) }, enabled = !ui.srcBusy, modifier = primary.then(wide)) { Text("开始生成（不用守着）") }
        5 -> {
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
