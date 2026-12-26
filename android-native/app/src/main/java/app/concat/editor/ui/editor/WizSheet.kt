// SPDX-License-Identifier: AGPL-3.0-or-later

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import androidx.compose.foundation.Image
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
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
import kotlinx.coroutines.Job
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
    var sceneId: Long = 0L,               // 0＝跟全篇默认景（zx.30 起界面上不再摆「跟全篇」chip，默认就是它）
)

/** zx.28 动作候选＝平台动作库标准件（/oralwiz/options 回），默认按 role 映射预选；thumb＝zx.33 缩略图口。 */
internal data class WizAction(val slug: String, val name: String, val role: String, val sec: Double,
                              val thumb: String = "")

internal data class WizPic(val id: Long, val name: String, val thumb: String = "")

/** PickDialog 的一行（zx.33 起带缩略图：人令「我得知道这个景/动作长什么样子」）。 */
internal data class PickItem(val v: String, val label: String, val sub: String, val thumb: String = "")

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
    // zx.30 人令「一口气配⛔逐条拼」：整条音轨的状态（录音/配完整篇都汇到 /oralwiz/splits 切段）
    val recSeg: Int = -1,                    // -1＝没在录；-9＝正在录整篇（zx.30 起⛔逐段录）
    val fullBusy: Boolean = false,
    val fullErr: String? = null,
    val fullUrl: String = "",                // 整条干音的试听 url（AI 配音才有；自录的录时就听过了）
    val fullSecs: Double = 0.0,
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
                    if (id > 0) ss += WizPic(id, o.optString("name").ifBlank { "#$id" }, o.optString("thumb"))
                }
            }
            op?.optJSONArray("actions")?.let { ar ->
                for (i in 0 until ar.length()) {
                    val o = ar.optJSONObject(i) ?: continue
                    acts += WizAction(o.optString("slug"), o.optString("name").ifBlank { o.optString("slug") },
                        o.optString("role"), o.optDouble("sec", 0.0), o.optString("thumb"))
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
                // 重分段＝旧整条声音作废（zx.30：整篇一条，改字必重配）
                else -> g.copy(segs = splitSegs(sc, g.roleMap), segBase = sc, step = 2, jobErr = null,
                    fullUrl = "", fullSecs = 0.0, fullErr = null)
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
                // zx.30：⛔再传 maxChars——篇幅带在服务端提示词里算（原文±30%，顶 5 分钟），传了也被忽略
                val d = io { post("/oralwiz/rewrite", JSONObject().put("text", text)) }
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
                    segs = segs, segBase = fin, rewritten = true, kept = kept, cut = cut, step = 1,
                    fullUrl = "", fullSecs = 0.0, fullErr = null) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(draftBusy = false, draftErr = show(e)) }
            }
        }
    }

    // zx.30：⛔逐段改词（③页只读）——改词回②大框，「下一步：配音」会按新稿重分段并作废旧声音
    fun backToSource() { _ui.update { it.copy(step = 0) } }

    private fun strList(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
    }

    // ── ③ 声音（每段 AI 配音 / 自己录） ──────────────────────────────────────
    fun setVoice(id: Long) { _ui.update { it.copy(voiceSel = id) } }

    /**
     * zx.30 人令「配音一口气配完」：整篇文字一次进 /voicejobs（音调、停顿让模型一次统筹，
     * ⛔逐句各配再拼＝接缝生硬），出片后拿 sha 走 /oralwiz/splits 按句切段回填。
     */
    fun dubFull() {
        val ui = _ui.value
        if (ui.voiceSel <= 0 || ui.fullBusy || ui.segs.isEmpty()) return
        val whole = ui.segs.joinToString("") { it.text }
        _ui.update { it.copy(fullBusy = true, fullErr = null) }
        viewModelScope.launch {
            var ref = ""
            var url = ""
            var secs = 0.0
            try {
                val made = io { post("/voicejobs", JSONObject().put("voiceId", ui.voiceSel).put("text", whole)) }
                val id = made.optLong("id", 0L)
                if (id <= 0) throw IllegalStateException(made.optString("err").ifBlank { "配音没排上" })
                var d = made
                var waited = 0
                // 整篇一次念的耗时是逐句的量级（服务端 ark 等待闸 wiz_ark_wait_sec=420），App 跟着放宽
                while (d.optString("status") != "ready" && d.optString("status") != "failed" && waited < 440) {
                    delay(1000)
                    waited++
                    d = runCatching { io { get("/voicejobs/$id") } }.getOrNull() ?: continue
                }
                if (d.optString("status") != "ready") throw IllegalStateException(d.optString("err").ifBlank { "配音失败" })
                // 切段引用优先 sha256（audioResolve 第一条认法，⛔和 videos id 撞号的老坑）
                ref = d.optString("sha256").ifBlank { id.toString() }
                // 整条 wav 有 8MB+，试听走服务端现转的 64k mp3（12-26 真机：3Mbps 线 wav 要两分钟）
                url = d.optString("url").let { if (it.isNotBlank() && !it.contains("?")) "$it?fmt=mp3" else it }
                // GET /voicejobs/{id} 回的是「seconds」（12-26 真机对账：读 dur_seconds 恒 0）
                secs = d.optDouble("seconds", d.optDouble("dur_seconds", 0.0))
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(fullBusy = false, fullErr = show(e)) }; return@launch
            }
            applySplits(ref, url, secs, "AI 配音")
        }
    }

    /** 整条音轨 → /oralwiz/splits（服务端 ASR 字级对位切段，几十秒级）→ 每段回填 audio/url/真实秒数。 */
    private fun applySplits(ref: String, wholeUrl: String, wholeSecs: Double, name: String) {
        viewModelScope.launch {
            try {
                val arr = JSONArray()
                _ui.value.segs.forEach { arr.put(JSONObject().put("i", it.i).put("text", it.text)) }
                val d = io { post("/oralwiz/splits", JSONObject().put("audio", ref)
                    .put("voiceId", _ui.value.voiceSel).put("segs", arr)) }
                if (!d.optBoolean("ok")) throw IllegalStateException(d.optString("err").ifBlank { "切段没通" })
                val byI = HashMap<Int, JSONObject>()
                d.optJSONArray("segs")?.let { a ->
                    for (k in 0 until a.length()) a.optJSONObject(k)?.let { byI[it.optInt("i")] = it }
                }
                _ui.update { g -> g.copy(
                    fullBusy = false, fullErr = null, fullUrl = wholeUrl,
                    fullSecs = if (wholeSecs > 0) wholeSecs else g.segs.sumOf { byI[it.i]?.optDouble("secs", 0.0) ?: 0.0 },
                    segs = g.segs.map { s ->
                        val o = byI[s.i]
                        if (o == null) s else {
                            val sec = o.optDouble("secs", 0.0)
                            s.copy(audio = o.optString("audio"), audioUrl = o.optString("url"),
                                audioName = name, sec = if (sec > 0) sec else s.sec, err = null)
                        }
                    }) }
                // 口播前提「先试听才许开枪」：整条出片自动放一遍干音（自录的整条 url 服务端没有，跳过）
                if (wholeUrl.isNotBlank()) playTake(wholeUrl, -3)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(fullBusy = false, fullErr = show(e)) }
            }
        }
    }

    /** 录整篇（zx.30 起⛔逐段录）：一个 take 录完 → 上传 → 同一条切段路。recSeg 用 -9 当哨兵。 */
    fun startFullRec() {
        if (recorder != null || _ui.value.segs.isEmpty()) return
        try {
            val file = File(ctx.cacheDir, "wiz-rec-full.m4a")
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
            _ui.update { it.copy(recSeg = -9, fullBusy = true, fullErr = null) }
        } catch (_: Exception) {
            _ui.update { it.copy(fullErr = "录音没起来（麦克风权限？）") }
        }
    }

    fun stopFullRec() {
        if (_ui.value.recSeg != -9) return
        val r = recorder ?: return
        recorder = null
        _ui.update { it.copy(recSeg = -1) }
        try { r.stop() } catch (_: Exception) { }
        r.release()
        val file = File(ctx.cacheDir, "wiz-rec-full.m4a")
        if (!file.isFile() || file.length() < 4096) {
            _ui.update { it.copy(fullBusy = false, fullErr = "录得太空了，重录一遍整篇") }
            return
        }
        _ui.update { it.copy(fullBusy = true, fullErr = null) }
        viewModelScope.launch {
            var vid = 0L
            try {
                val up = io { ZxAuth.uploadVideo(file) }
                vid = up.optJSONObject("video")?.optLong("id", 0) ?: 0L
                if (vid <= 0) throw IllegalStateException(up.optString("err").ifBlank { "录音没传上去" })
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _ui.update { it.copy(fullBusy = false, fullErr = show(e)) }; return@launch
            }
            file.delete()
            // 自录走素材认法（audioResolve 第二条＝videos id）；整条试听没有现成 url（录的时候听过），切完段给段 url
            applySplits(vid.toString(), "", 0.0, "自录")
        }
    }

    // ── ④ 场景＋动作（预设候选，只能选；zx.28 起按句选） ─────────────────────────
    fun setChar(id: Long) { _ui.update { it.copy(charId = id) } }
    fun setScene(id: Long) { _ui.update { it.copy(sceneId = id) } }
    fun setRes(r: String) { _ui.update { it.copy(res = r) } }

    /** 换默认背景＝只动全篇那把尺（sceneId=0 的句自动跟）；单句点过名的⛔被冲掉（zx.30 人令默认口径）。 */
    fun setDefaultScene(id: Long) { _ui.update { it.copy(sceneId = id) } }

    /** 某句单独换背景（0＝回到跟默认）。 */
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
    private var takeJob: Job? = null
    private var takeTag: Int = -1          // 这条 player 是谁（-3＝整条，进度条只认它）

    /**
     * tag＝段号（1 起）、-2（音色试听）、-3（整条）。
     * zx.31 真机根修（12-26 14:46 实录）：整条 8.5MB 在慢线上要下一两分钟，旧版**下载完才亮灯**，
     * 人以为没反应连点 4 次 ▶＝4 条流并排写同一个 wiz-take--3.m4a.part，互相撕文件 ⇒ 全程无声。
     * 现在：①按下立刻亮灯（亮着再按＝停＋撤火）②落盘名带 url 散列，⛔两条流写同一个文件
     * ③同一条 url 下过直接复用缓存⛔重下。
     */
    fun playTake(url: String, tag: Int) {
        stopTake()
        takeJob?.cancel()
        if (url.isBlank()) return
        val job = Job()
        takeJob = job
        takeTag = tag
        _ui.update { it.copy(playSeg = tag) }      // 先亮灯＝「在取音」，⛔让人对着一动不动的 ▶ 连点
        viewModelScope.launch(job) {
            val f = runCatching { io {
                val dst = File(ctx.cacheDir, "wiz-take-$tag-${url.hashCode().toString(16)}.m4a")
                // ZxAuth.download 先写 .part 再改名：dst 存在即完整，同一条音再点就是零下载
                if (!dst.isFile() || dst.length() < 1024) ZxAuth.download(url, dst)
                dst
            } }.getOrNull()
            if (!job.isActive || f == null) { _ui.update { it.copy(playSeg = -1) }; return@launch }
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
        takeJob?.cancel()
        takeJob = null
        takeTag = -1
        player?.let { runCatching { if (it.isPlaying) it.stop(); it.release() } }
        player = null
        _ui.update { it.copy(playSeg = -1) }
    }

    // ── zx.32 整条试听进度条（人令「我听过了，我再回头再听一听」）：只认整条（tag -3）的 player ──
    fun takePosMs(): Int = player?.let { runCatching { it.currentPosition }.getOrDefault(0) } ?: 0
    fun takeDurMs(): Int = player?.let { runCatching { it.duration }.getOrDefault(0) } ?: 0

    /** 拖进度条＝定位并接着播；放完的自然停 player 还在（⛔release），回拖也能从这里接。 */
    fun seekTake(ms: Int) {
        if (takeTag != -3) return
        val p = player ?: return
        runCatching { p.seekTo(ms.coerceIn(0, takeDurMs())); p.start() }
            .onSuccess { _ui.update { it.copy(playSeg = -3) } }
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
    // zx.30：「换个来源」不再单摆——底部按钮条左档就是「回来源」，按钮别到处乱摆
}

/**
 * ③ 配音（zx.30「一口气配⛔逐条拼」＋zx.32 人令「⛔那么多框那么多按钮」）：
 * 下拉选音色 → 一个配音钮 → **一张整条播放卡（▶/■＋进度条＋时间）**，听完再走。
 * 逐段卡撤了——切段数据照旧回填（④定场景/动作、submit 认 sha 都要用），只是⛔摆出来。
 * 词要改回②的框改——改字＝声音作废，回②改完再配。
 */
@Composable
private fun StepVoice(vm: WizSheetViewModel, ui: WizUi) {
    val context = LocalContext.current
    // 录音走和配音台（Voiceover）同一套闸：先要麦克风，不给就明说。
    var pending by remember { mutableStateOf(false) }
    val askMic = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) vm.startFullRec(); pending = false }
    fun rec() {
        if (ui.recSeg == -9) { vm.stopFullRec(); return }
        if (ui.fullBusy) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO)
            == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) vm.startFullRec() else { pending = true; askMic.launch(android.Manifest.permission.RECORD_AUDIO) }
    }
    Text("③ 配音：整篇一口气出一条、整段来听", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    Text("下拉选音色 → 配音（或自己录整篇）→ 拖进度条从头听到尾；要改词回上一步改稿，改完声音要重配。",
        fontSize = 11.sp, color = ConcatColors.fgMuted)
    // zx.32 人令「下拉菜单选个音色」：白名单在 app_config.wiz_voice_ids，以后加嗓子＝改配置⛔出包
    var vMenu by remember { mutableStateOf(false) }
    val vName = ui.voices.firstOrNull { it.id == ui.voiceSel }?.name
        ?: ui.voices.firstOrNull()?.name ?: "平台定档那把"
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box {
            OutlinedButton(onClick = { if (ui.voices.isNotEmpty()) vMenu = true }) {
                Text("音色：${vName.take(12)} ▾", fontSize = 12.sp, maxLines = 1)
            }
            DropdownMenu(expanded = vMenu, onDismissRequest = { vMenu = false }) {
                ui.voices.forEach { v ->
                    DropdownMenuItem(text = { Text(v.name, fontSize = 13.sp) },
                        onClick = { vm.setVoice(v.id); vMenu = false })
                }
            }
        }
        OutlinedButton(onClick = { vm.auditionVoice() }, enabled = ui.voiceSel > 0 && !ui.draftBusy) {
            Text(if (ui.draftBusy) "试听制作中…" else if (ui.playSeg == -2) "■ 停" else "▶ 试听嗓子", fontSize = 12.sp)
        }
    }
    val wholeChars = ui.segs.sumOf { it.text.trim().length }
    val voiced = ui.segs.count { it.audio.isNotBlank() } == ui.segs.size && ui.segs.isNotEmpty()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(onClick = { vm.dubFull() }, enabled = ui.voiceSel > 0 && !ui.fullBusy && ui.segs.isNotEmpty(),
            modifier = Modifier.weight(1f)) {
            Text(if (ui.fullBusy && ui.recSeg != -9) "配音切段中…" else "⚡ AI 配整篇（$wholeChars 字）", fontSize = 12.sp)
        }
        OutlinedButton(onClick = { rec() }, enabled = !ui.fullBusy || ui.recSeg == -9, modifier = Modifier.weight(1f)) {
            Text(if (ui.recSeg == -9) "■ 录完（上传切段）" else if (voiced) "🎙 重录整篇" else "🎙 录整篇", fontSize = 12.sp)
        }
    }
    if (ui.fullBusy) JobProgress(if (ui.recSeg == -9) "录完了，正在上传按句切段…" else "整篇配音＋按句切段（几十秒）…", 0f)
    ui.fullErr?.let { Text(it, color = ConcatColors.danger, fontSize = 12.sp) }
    // zx.32 人令「整段配音整段来听，加一个进度条，我听过了再回头听一听」：
    // 一张播放卡＝▶/■ ＋ 进度条 ＋ 时间，⛔逐段卡⛔一堆按钮（词在②改，景/动作在④定）。
    if (ui.fullUrl.isNotBlank()) {
        var posMs by remember(ui.fullUrl) { mutableFloatStateOf(0f) }
        var durMs by remember(ui.fullUrl) { mutableFloatStateOf((ui.fullSecs * 1000).toFloat().coerceAtLeast(1f)) }
        var dragging by remember { mutableStateOf(false) }
        LaunchedEffect(ui.playSeg, dragging) {
            if (ui.playSeg != -3 || dragging) return@LaunchedEffect
            while (true) {
                if (vm.takeDurMs() > 0) durMs = vm.takeDurMs().toFloat()
                posMs = vm.takePosMs().toFloat()
                delay(250)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { if (ui.playSeg == -3) vm.stopTake() else vm.playTake(ui.fullUrl, -3) }) {
                Text(if (ui.playSeg == -3) "■ 停" else "▶ 试听整条", fontSize = 12.sp)
            }
            Text("${fmtMmSs(posMs / 1000f)} / ${fmtMmSs(durMs / 1000f)}", fontSize = 11.sp, color = ConcatColors.fgDim)
        }
        Slider(value = posMs.coerceIn(0f, durMs),
            onValueChange = { dragging = true; posMs = it },
            onValueChangeFinished = { dragging = false; vm.seekTake(posMs.toInt()) },
            valueRange = 0f..durMs,
            enabled = durMs > 1000f)
    }
    if (voiced) Text("✓ 已配音 ${ui.segs.size} 段（逐句的场景和动作在下一步定）",
        fontSize = 11.sp, color = ConcatColors.green)
    if (ui.segs.isEmpty()) Text("先把稿子弄进来（回上一步）", fontSize = 12.sp, color = ConcatColors.fgDim)
}

/** 进度条时间「分:秒」。 */
private fun fmtMmSs(sec: Float): String {
    val s = sec.toInt().coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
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

/**
 * ④ 场景＋动作（zx.30 人令：景和动作以后会特别多，⛔平铺横选——**下拉＋搜索＋筛选**；
 * ⛔「跟全篇」这个概念——进来默认全篇同一个景，单句想改就点开下拉改）。
 */
@Composable
private fun StepScene(vm: WizSheetViewModel, ui: WizUi) {
    var sceneFor by remember { mutableStateOf<Int?>(null) }      // null＝不设全篇默认；-1＝全篇；n≥0＝第 n 句（存 s.i）
    var actFor by remember { mutableStateOf<Int?>(null) }
    Text("④ 按句定场景和动作", fontSize = 14.sp, fontWeight = FontWeight.Bold)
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
    Text("默认背景（每句初始都用它，单句可改）", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    PickerButton("背景", sceneName(ui, ui.sceneId).ifBlank { "挑一个" },
        enabled = ui.scenes.isNotEmpty(), onClick = { sceneFor = -1 })
    if (ui.scenes.isEmpty()) Text("（背景在进货，先只用人物原景）", fontSize = 11.sp, color = ConcatColors.fgDim)
    for (s in ui.segs) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .border(1.dp, ConcatColors.fgDim.copy(alpha = .25f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // zx.28 人令「选场景时能看到台词」：整句摆出来（长了才截），⛔一行小字糊弄
            Text("句${s.i} · ${s.text.take(60)}${if (s.text.length > 60) "…" else ""}",
                fontSize = 12.sp, color = ConcatColors.fg, maxLines = 3)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PickerButton("景", sceneName(ui, if (s.sceneId > 0L) s.sceneId else ui.sceneId).ifBlank { "挑一个" },
                    enabled = ui.scenes.isNotEmpty(), onClick = { sceneFor = s.i }, compact = true)
                PickerButton("动作", actName(ui, s.slug).ifBlank { "没选" },
                    enabled = ui.actions.isNotEmpty(), onClick = { actFor = s.i }, compact = true)
            }
            // 人令「看到关联动作的描述」：选中的动作单独报一行全称＋秒数
            val selAct = ui.actions.firstOrNull { s.slug == it.slug || s.slug.startsWith(it.slug + "-") }
            if (selAct != null) Text("这句动作：${selAct.name}（约 ${"%.1f".format(selAct.sec)} 秒）",
                fontSize = 11.sp, color = ConcatColors.fgMuted)
        }
    }
    // 下拉面板：搜索＋筛选（人令「景和动作未来会特别多」）
    sceneFor?.let { who ->
        PickDialog(title = if (who == -1) "选默认背景（每句初始都用它）" else "第 $who 句的背景",
            items = (if (who != -1) listOf(PickItem("0", "跟默认", "")) else emptyList()) +
                ui.scenes.map { PickItem(it.id.toString(), it.name, "", it.thumb) },
            onDismiss = { sceneFor = null },
        ) { v ->
            val id = v.toLongOrNull() ?: 0L
            if (who == -1) vm.setDefaultScene(id) else vm.setSegScene(who, id)
            sceneFor = null
        }
    }
    actFor?.let { who ->
        PickDialog(title = "第 $who 句的动作",
            items = ui.actions.map { PickItem(it.slug, it.name,
                actRoleLabel(it.role) + " · 约 " + "%.1f".format(it.sec) + " 秒 · " + it.role, it.thumb) },
            filter = listOf("hook", "point", "beat", "close"),
            onDismiss = { actFor = null },
        ) { v -> vm.setSegSlug(who, v); actFor = null }
    }
}

private fun sceneName(ui: WizUi, id: Long): String = ui.scenes.firstOrNull { it.id == id }?.name.orEmpty()
private fun actName(ui: WizUi, slug: String): String =
    if (slug.isBlank()) "" else (ui.actions.firstOrNull { slug == it.slug || slug.startsWith(it.slug + "-") }?.name ?: slug)
private fun actRoleLabel(role: String): String = when (role) {
    "hook" -> "开场"; "point" -> "讲点"; "beat" -> "排比"; "close" -> "收尾"; else -> role
}

/** 收起的当前值＋「▾」，点开就是 PickDialog（zx.30 人令：⛔平铺横选）。 */
@Composable
private fun PickerButton(label: String, value: String, enabled: Boolean, onClick: () -> Unit, compact: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = ConcatColors.fgDim)
        Text("▾ $value", fontSize = if (compact) 12.sp else 13.sp, maxLines = 1,
            color = if (enabled) ConcatColors.fg else ConcatColors.fgDim,
            modifier = Modifier.clip(RoundedCornerShape(8.dp))
                .border(1.dp, ConcatColors.accent.copy(alpha = .45f), RoundedCornerShape(8.dp))
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 10.dp, vertical = if (compact) 6.dp else 9.dp))
    }
}

/**
 * 通用「下拉＋搜索＋筛选」选择面板（zx.30 人令）。items＝(值, 标题, 副题)，
 * filter 非空时顶部摆一排筛选 chip（副题末段带 `· 类别` 供匹配，见动作表拼法）。
 */
@Composable
private fun PickDialog(
    title: String,
    items: List<PickItem>,
    filter: List<String> = emptyList(),
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    var q by remember { mutableStateOf("") }
    var f by remember { mutableStateOf("") }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(ConcatColors.panel)
                .border(1.dp, ConcatColors.lineStrong, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            OutlinedTextField(value = q, onValueChange = { q = it }, singleLine = true,
                placeholder = { Text("搜一下（比如「车」）", fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth())
            if (filter.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (listOf("") + filter).forEach { k ->
                        FilterChip(selected = f == k, onClick = { f = k },
                            label = { Text(if (k.isEmpty()) "全部" else actRoleLabel(k), fontSize = 11.sp) })
                    }
                }
            }
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)) {
                var shown = 0
                items.forEach { (v, label, sub, thumb) ->
                    val catOk = f.isEmpty() || sub.endsWith("· " + f)
                    val qOk = q.isBlank() || label.contains(q.trim(), true) || v.contains(q.trim(), true) || sub.contains(q.trim(), true)
                    if (catOk && qOk) {
                        shown++
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .clickable { onPick(v) }.padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (thumb.isNotBlank()) ThumbBox(thumb)   // zx.33：先看图再挑
                            Column {
                                Text(label, fontSize = 13.sp)
                                if (sub.isNotBlank()) Text(sub.substringBeforeLast("· ").ifBlank { sub },
                                    fontSize = 11.sp, color = ConcatColors.fgMuted)
                            }
                        }
                    }
                }
                if (shown == 0) Text("没搜到，换个词试试", fontSize = 12.sp, color = ConcatColors.fgDim)
            }
            OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("关闭") }
        }
    }
}

/**
 * zx.33 缩略图（人令「我得知道这个景长什么样子，动作长什么样子」）：
 * 走平台口一次下载落盘（同一条 url 重开零重下），图没到先占位框——⛔挡列表⛔冻弹窗。
 */
@Composable
private fun ThumbBox(url: String, w: Int = 56, h: Int = 76) {
    val ctx = LocalContext.current
    var bmp by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url) {
        if (bmp != null || url.isBlank()) return@LaunchedEffect
        bmp = runCatching {
            withContext(Dispatchers.IO) {
                val dst = File(ctx.cacheDir, "wiz-thumb-${url.hashCode().toString(16)}.jpg")
                if (!dst.isFile() || dst.length() < 512) ZxAuth.download(url, dst)
                BitmapFactory.decodeFile(dst.absolutePath)?.asImageBitmap()
            }
        }.getOrNull()
    }
    Box(Modifier.width(w.dp).height(h.dp).clip(RoundedCornerShape(6.dp))
        .background(ConcatColors.lineStrong), contentAlignment = Alignment.Center) {
        bmp?.let { Image(it, null, Modifier.matchParentSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun StepGo(vm: WizSheetViewModel, ui: WizUi) {
    Text("⑤ 生成", fontSize = 14.sp, fontWeight = FontWeight.Bold)
    val total = ui.segs.sumOf { it.sec }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("${ui.segs.size} 段 · 大约 ${"%.0f".format(total)} 秒成片 · ${sceneUnits(ui)} 个表演单元", fontSize = 12.sp)
        Text("动作和背景按你上一屏点的来（没改的句跟默认背景），同背景的段会接着拍不跳画面，你只管等。", fontSize = 11.sp, color = ConcatColors.fgMuted)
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
                srcText = "", link = "", script = "", segBase = "", rewritten = false, kept = emptyList(), cut = emptyList(),
                fullBusy = false, fullErr = null, fullUrl = "", fullSecs = 0.0, recSeg = -1) }
        }) { Text("再来一条") }
    }
}

/** 每步的主操作钉死在抽屉底部——内容再长也滚不掉（12-26 人反馈的根修）。 */
@Composable
private fun WizFoot(vm: WizSheetViewModel, ui: WizUi, editor: EditorViewModel, projectPath: String,
                    pickVideo: () -> Unit, modifier: Modifier) {
    val primary = modifier
    val wide = Modifier.fillMaxWidth()
    // zx.30 人令：上一步⛔钉页头——底部同一排，左边窄档是「回」、右边宽档是主操作（按钮别到处乱摆）
    val voiced = ui.segs.isNotEmpty() && ui.segs.all { it.audio.isNotBlank() }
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
            OutlinedButton(onClick = { vm.backToSource() }, modifier = Modifier.weight(1f)) { Text("回来源", fontSize = 12.sp) }
            OutlinedButton(onClick = { vm.doRewrite() }, enabled = !ui.draftBusy && ui.script.isNotBlank(), modifier = Modifier.weight(1f)) {
                Text(if (ui.draftBusy) "改写中…" else "✍ AI 改写", fontSize = 12.sp)
            }
            Button(onClick = { vm.toVoice() }, enabled = !ui.draftBusy && ui.script.isNotBlank(), modifier = Modifier.weight(1.3f)) {
                Text("下一步：配音", fontSize = 12.sp)
            }
        }
        2 -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = primary.then(wide)) {
            OutlinedButton(onClick = { vm.step(1) }, modifier = Modifier.weight(1f)) { Text("← 上一步", fontSize = 12.sp) }
            Button(onClick = { vm.step(3) }, enabled = voiced, modifier = Modifier.weight(2f)) {
                Text(if (voiced) "下一步：选场景" else "先把整篇配上（${ui.segs.count { it.audio.isNotBlank() }}/${ui.segs.size}）", fontSize = 12.sp)
            }
        }
        3 -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = primary.then(wide)) {
            OutlinedButton(onClick = { vm.step(2) }, modifier = Modifier.weight(1f)) { Text("← 上一步", fontSize = 12.sp) }
            Button(onClick = { vm.step(4) }, enabled = ui.charId > 0 || ui.sceneId > 0, modifier = Modifier.weight(2f)) { Text("下一步：生成", fontSize = 12.sp) }
        }
        4 -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = primary.then(wide)) {
            OutlinedButton(onClick = { vm.step(3) }, modifier = Modifier.weight(1f)) { Text("← 上一步", fontSize = 12.sp) }
            Button(onClick = { vm.submit(projectPath) }, enabled = !ui.srcBusy, modifier = Modifier.weight(2f)) { Text("开始生成（不用守着）", fontSize = 12.sp) }
        }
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
