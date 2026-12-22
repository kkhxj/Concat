// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import android.content.Context
import androidx.annotation.StringRes
import app.concat.editor.R
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.AppliedEffect
import app.concat.editor.api.ApiException
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipBounds
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.JobTracker
import app.concat.editor.api.ProjectView
import app.concat.editor.api.ShapeCard
import app.concat.editor.api.errorMessage
import app.concat.editor.api.wasCancelled
import app.concat.editor.api.ZxAuth
import app.concat.editor.concat
import app.concat.editor.engine.PreviewBridge
import app.concat.editor.export.ExportChoice
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import org.json.JSONObject

/**
 * What 换人换背景 (12-19) asks the platform for, for one clip: the material's own seconds
 * the clip reads, which character and which room to put there, and whose sound to keep.
 * Kept on the job so a failed one can be run again without the person rebuilding the pick.
 */
data class SwapRequest(
    val clipId: String,
    /** The platform's row for this clip's file, when the name or a lookup gave one. */
    val video: Long = 0,
    /** Its SHA-256, which is what says "the same bytes" for a file the phone shot itself. */
    val sha: String = "",
    val from: Double,
    val to: Double,
    val char: Long = 0,
    val scene: Long = 0,
    /** `orig` (the clip's own sound), `none` (let the generator voice it) or a material. */
    val audio: String = "orig",
    /**
     * The clip's file on this phone (12-20 夜): a 替换'd or gallery-imported picture has no
     * platform row yet, and the shot must not die at the door - the upload step needs it.
     */
    val path: String = "",
    /** The borrowed sound clip's file, same reason, only when [audio] names a raw digest. */
    val audioPath: String = "",
    /**
     * `swap`（换人换背景，缺省）/ `detext`（AI去字幕，12-20 人令）：同一条链、同一个口子，
     * 只是平台那头换了引擎。台账把这颗原样记着，接回来的时候⛔把去字幕念成换人。
     */
    val mode: String = "swap",
    /**
     * 无缝衔接上一段（12-20 深夜人令：抽屉里一个开关，**默认不开**）。开了就把上一段那一枪
     * [prev] 一起报给平台，平台自己截上一段产物喂进链；手机⛔自己剪尾巴、⛔改链的口径。
     */
    val seam: Boolean = false,
    /** 上一段在平台那一枪的 job id；[seam] 开着才有意义。 */
    val prev: Long = 0,
    /**
     * AI口播二创（12-22）走 mode="oral" 时才用得上这几颗：档位（basic/flag）、声音三选
     * （model/tts/mine）、出卡确认后的提示词全文、场景图（人景融合参考帧）、分辨率、台词。
     * 换人换背景的枪⛔读它们（全是缺省值＝行为一字不变）。
     */
    val tier: String = "basic",
    val audioMode: String = "model",
    val promptText: String = "",
    val anchorId: Long = 0,
    val res: String = "480",
    val lineText: String = "",
    /**
     * 12-22 修「裁剪是无效的，选的还是原始的」：借音/口播选一条时间轴素材时，把**那一格自己
     * 的源秒窗**一起报给平台，平台按它剪声⛔拿整条文件。0＝不传（老行为，旧平台也照跑）。
     */
    val audioFrom: Double = 0.0,
    val audioTo: Double = 0.0,
    /** 口播「选时间轴已配音素材」那一格的 id（⛔发给平台；重开抽屉/原样再打靠它回显）。 */
    val audioClip: String = "",
    /**
     * AI重拍（12-22 三步向导）配音干音的秒数：平台拿它定 {SECONDS} 并把产物对齐到
     * 这个长度（长切尾/短补定格，⛔变速）。0＝不传＝老行为（按段窗）。界面⛔露这个数。
     */
    val secs: Double = 0.0,
)

/** One 换人换背景 job as the phone sees it: which clip it is for, and how far the platform got. */
data class SwapJob(
    val request: SwapRequest,
    /** The platform's ledger row; 0 while the ask has not been accepted. */
    val job: Long = 0,
    /**
     * `uploading` (the clip's own bytes are still on the phone - a 替换/相册 import goes
     * through this before the platform will accept the shot, 12-20 夜) / `queued` /
     * `running` / `pulling` (the bytes are on the wire) / `done` /
     * `failed` (the shot never happened) / `landfailed` (**the shot happened and
     * cost money** - only the last step, putting it on the clip, did not).
     *
     * Those two failures are different sentences and different buttons: one means
     * run it again and pay again, the other means put it on again for nothing.
     * Blurring them is what made 12-20 夜那一格 read 「没生成成」 over a finished,
     * paid-for, sitting-in-the-library shot.
     */
    val status: String = "queued",
    val progress: Int = 0,
    val ahead: Int = 0,
    /** What the platform says it is doing, in its own words. */
    val stage: String = "",
    val error: String? = null,
    /** How much of the result has landed, in bytes (done and total). */
    val fetched: Pair<Long, Long>? = null,
    /** What the platform holds for this shot. The phone's own copy counts as that
     *  shot's bytes only while both agree - a half-written or superseded file is
     *  otherwise retried forever against the same refusal (12-20 夜). */
    val wantBytes: Long = 0,
    val wantSha8: String = "",
)

data class EditorUi(
    val view: ProjectView? = null,
    val selected: String? = null,
    val position: Double = 0.0,
    val playing: Boolean = false,
    /** The preview draws the slower way: the phone's graphics failed under it. */
    val previewSlower: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    /** The clip a reverse is being written for, and how far it is (0..1). */
    val reversing: Pair<String, Float>? = null,
    /** The 换人换背景 jobs running now, by clip: up to three at a time, one per clip. */
    val swaps: Map<String, SwapJob> = emptyMap(),
    /** A generated clip just went onto the timeline: the top bar offers 撤销 for it. */
    val swapped: String? = null,
    /** Each title's and shape's block as the engine painted it, for the transform box. */
    val bounds: Map<String, ClipBounds> = emptyMap(),
    /** The Stickers page's cards, once the engine has said them. */
    val stickers: List<ShapeCard> = emptyList(),
    /** The cover the project names, painted; none while it names none (the timeline shows its first frame). */
    val cover: Bitmap? = null,
)

/**
 * One open project: its state as the API last replied, the playhead, the
 * selection and the preview. Every edit is `edit.apply` (or undo/redo),
 * then `preview.refresh()`, and the reply is the new state, so the screen
 * never guesses. Engine calls run on the IO dispatcher, one edit at a time.
 */
class EditorViewModel(application: Application, val path: String) : AndroidViewModel(application) {
    private val app = application.concat
    private val api = app.api
    private val _ui = MutableStateFlow(EditorUi())
    val ui: StateFlow<EditorUi> = _ui
    val exports get() = app.exports
    val models get() = app.models

    @Volatile private var preview: PreviewBridge? = null
    /** The surface waiting for the preview, when it came first. */
    private var pending: Triple<Surface, Int, Int>? = null
    private val edits = Mutex()
    private val seeks = Channel<Double>(Channel.CONFLATED)
    @Volatile private var scrubbedAt = 0L
    private var closed = false
    /**
     * The app out of sight, from ON_STOP to ON_START: an edit that lands
     * then - one already on its way when the app went - is written as it
     * lands, since nothing else would write it before the process may be
     * frozen or killed. Read and set on the main thread.
     */
    private var hidden = false
    /** The write waiting for the edits to pause; see [saveSoon]. */
    private var saving: Job? = null

    init {
        viewModelScope.launch {
            try {
                val view = api.open(path)
                _ui.update { it.copy(view = view) }
                // Shots the platform is still running - or finished while the phone was shut -
                // come back onto their clips. 12-19 人令:「APP重新进入，看不到进度了」.
                resumeSwaps(view)
                val made = withContext(Dispatchers.IO) { api.engine.preview(path).also { it.refresh() } }
                preview = made
                pending?.let { (surface, width, height) -> made.attachSurface(surface, width, height, MODE) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "could not open $path", error)
                say(error.message ?: t(R.string.phoneEditor_wouldNotOpen))
            }
        }
        // The painted blocks of the titles and shapes, again whenever the
        // project changes, so the transform box sits on what is drawn.
        viewModelScope.launch {
            ui.map { it.view }.distinctUntilChanged().collectLatest { view ->
                if (view == null) return@collectLatest
                try {
                    val bounds = api.bounds(path)
                    _ui.update { it.copy(bounds = bounds) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "clips.bounds failed", error)
                }
            }
        }
        // The cover, painted again when the document names another.
        viewModelScope.launch {
            ui.map { it.view?.cover?.toString() }.distinctUntilChanged().collectLatest { named ->
                if (named == null) {
                    _ui.update { it.copy(cover = null) }
                    return@collectLatest
                }
                try {
                    val file = File(getApplication<Application>().cacheDir, "cover-${path.hashCode()}.png")
                    api.projectCover(path, file.absolutePath, COVER_SIDE, COVER_SIDE)
                    val painted = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.absolutePath) }
                    _ui.update { it.copy(cover = painted) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "project.cover failed", error)
                }
            }
        }
        viewModelScope.launch {
            try {
                val cards = api.shapes()
                _ui.update { it.copy(stickers = cards) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "shapes.list failed", error)
            }
        }
        // Scrubs, the latest one only: a drag sends far more than a frame can show.
        viewModelScope.launch(Dispatchers.IO) {
            for (seconds in seeks) preview?.seek(seconds)
        }
        // The playhead, from the engine's clock while it plays.
        viewModelScope.launch {
            while (true) {
                val shown = preview
                if (shown != null && SystemClock.uptimeMillis() - scrubbedAt > 300) {
                    val (at, playing, slower) = withContext(Dispatchers.IO) {
                        Triple(shown.position(), shown.isPlaying(), shown.slower())
                    }
                    _ui.update { it.copy(position = at, playing = playing, previewSlower = slower) }
                }
                delay(if (_ui.value.playing) 33 else 250)
            }
        }
    }

    // -- the preview's surface, from the SurfaceHolder callbacks (main thread) --

    fun surfaceChanged(surface: Surface, width: Int, height: Int) {
        pending = Triple(surface, width, height)
        preview?.attachSurface(surface, width, height, MODE)
    }

    fun surfaceDestroyed() {
        pending = null
        // Must return only once nothing draws on it.
        preview?.detachSurface()
    }

    // -- transport --

    fun togglePlay() {
        val shown = preview ?: return
        viewModelScope.launch(Dispatchers.IO) {
            if (shown.isPlaying()) shown.pause() else shown.play()
            _ui.update { it.copy(playing = shown.isPlaying()) }
        }
    }

    fun pause() {
        val shown = preview ?: return
        viewModelScope.launch(Dispatchers.IO) {
            shown.pause()
            _ui.update { it.copy(playing = false) }
        }
    }

    /** Moves the playhead to [seconds] at once, the frame as soon as the engine can. */
    fun scrubTo(seconds: Double) {
        val duration = _ui.value.view?.duration ?: 0.0
        val at = seconds.coerceIn(0.0, duration)
        scrubbedAt = SystemClock.uptimeMillis()
        if (_ui.value.playing) pause()
        _ui.update { it.copy(position = at) }
        seeks.trySend(at)
    }

    fun select(clipId: String?) = _ui.update { it.copy(selected = clipId) }

    // -- edits --

    private fun change(label: String, body: suspend () -> ProjectView?) {
        viewModelScope.launch {
            edits.withLock {
                _ui.update { it.copy(busy = true) }
                try {
                    val view = body()
                    if (view != null) {
                        withContext(Dispatchers.IO) { preview?.refresh() }
                        // Any edit that lands makes the top bar's 已替换·撤销 a lie: it would
                        // now undo this edit and not the replacement. The replacement itself
                        // is written in landSwap, which does not come through here.
                        _ui.update { ui ->
                            ui.copy(
                                view = view,
                                selected = ui.selected?.takeIf { view.clip(it) != null },
                                position = ui.position.coerceAtMost(view.duration),
                                swapped = null,
                            )
                        }
                        pruneSwaps(view)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "$label failed", error)
                    say(error.message ?: t(R.string.phoneEditor_didNotWork, label))
                } finally {
                    _ui.update { it.copy(busy = false) }
                    saveSoon()
                }
            }
        }
    }

    private suspend fun apply(command: JSONObject) = api.apply(path, command)

    /**
     * An edit another screen's model makes (captions placed, a file read
     * aloud): run in turn with every other edit, its reply shown and the
     * preview refreshed, as [change] does.
     */
    fun edit(label: String, body: suspend () -> ProjectView?) = change(label, body)

    /**
     * A clip dragged to [start] on [target]: `moveClips`, or onto a new lane
     * `moveClipsToNewTrack`, which makes the lane and moves the clip in one
     * undo step.
     */
    fun move(clipId: String, start: Double, target: LaneTarget) {
        val at = start.coerceAtLeast(0.0)
        change(t(R.string.phoneEditor_move)) {
            when (target) {
                is LaneTarget.Existing -> apply(Commands.moveClips(listOf(Triple(clipId, at, target.trackId))))
                LaneTarget.NewTop, LaneTarget.NewBottom ->
                    apply(Commands.moveClipsToNewTrack(listOf(clipId to at), bottom = target == LaneTarget.NewBottom))
            }
        }
    }

    /** One end of a clip dragged by [delta] seconds: `trimClip`, the lane left as it is. */
    fun trim(clipId: String, edge: String, delta: Double) {
        change(t(R.string.phoneEditor_trim)) { apply(Commands.trimClip(clipId, edge, delta, ripple = false)) }
    }

    /**
     * The clip's source window moved to [from]..[to], seconds along the file it reads:
     * what 按词裁剪 lands when a person taps whole words instead of dragging an edge.
     * Both ends are computed from where the clip stands now, so a head cut, a tail cut
     * and a middle cut are the same call. One undo step; the engine clamps a window that
     * runs past the file or onto a neighbour, so a rough pick can never corrupt a clip.
     */
    /**
     * How far the clip's tail may stretch along the lane before the clip behind it (same lane,
     * `ripple = false`): the engine clamps `trimClip` to `next.start - end` itself, so a plan
     * measured without this ceiling describes a window the clip can never have.
     */
    private fun laneCeiling(view: ProjectView, clip: Clip): Double {
        val next = view.clips
            .filter { it.id != clip.id && it.trackId == clip.trackId && it.start >= clip.end - 1e-6 }
            .minOfOrNull { it.start }
        return (next ?: Double.MAX_VALUE) - clip.end
    }

    fun trimWindow(clipId: String, from: Double, to: Double) {
        val view = _ui.value.view ?: return
        val clip = view.clip(clipId) ?: return
        val rate = clip.speed.coerceAtLeast(1e-6)
        // 前一块素材占着的地方，内核不会让刀口走过去（trim 里 clamp 到邻居的 end）。
        // 这里先把"能走多远"算出来再落刀：⛔让内核悄悄夹掉一头、尾巴还按没夹住的那次算长度，
        // 那样裁出来的窗口比人圈的宽，人就得多调一轮。
        val floor = view.clips
            .filter { it.id != clipId && it.trackId == clip.trackId && it.end <= clip.start + 1e-6 }
            .maxOfOrNull { it.end } ?: 0.0
        // 文件的秒 ↔ 时间轴的秒：引擎口径是「文件 = 时间轴 × 倍速」（model/timing.rs:135），
        // 所以文件的差回到时间轴要**除**倍速。倍速=1 时两种写法看不出差别，12-19 就是照乘着写埋了一颗。
        val head = ((from - clip.sourceStart) / rate)             // timeline seconds the head eats
            .coerceAtLeast(floor - clip.start)
            .coerceAtMost(clip.duration - MIN_WINDOW)
        val kept = clip.sourceStart + head * rate                 // 这一刀真落下去后，窗口从哪秒开始
        val want = ((to - kept) / rate).coerceAtLeast(MIN_WINDOW)  // 留在时间轴上该占几秒
        // 尾那头同样有位邻居（Edge::Tail 在 !ripple 时夹到 next.start）：⛔送一个内核一定会夹掉的数，
        // 多段裁剪要靠它算出「真能读到文件的哪一秒」，夹晚了就等于把圈到的词悄悄剪错位置。
        val tail = minOf(want - (clip.duration - head), laneCeiling(view, clip))
        if (abs(head) < 1e-4 && abs(tail) < 1e-4) return
        change(t(R.string.wordTrim_apply)) {
            apply(
                Commands.batch(
                    listOf(
                        Commands.trimClip(clipId, "start", head, ripple = false),
                        Commands.trimClip(clipId, "end", tail, ripple = false),
                    ),
                ),
            )
        }
    }

    /**
     * The clip cut to the [keep] stretches of **its whole file** (12-19, 人令「裁剪只影响时间轴
     * 展示的，抽屉里就该是全量」): several rows of 按词裁剪 landed at once, and a row may well lie
     * in a part an earlier cut had thrown away - the sheet is the file, not the clip's window.
     *
     * So the window is first read back wide enough to hold every row ([fileLength] is the file's
     * own seconds; the head stops at the clip in front rather than pushing anything), and the
     * command is the complement of the rows - `cutOut`, one edit, and the lane closes over it.
     * Both land in **one** batch, so one undo returns the clip to exactly before the submit.
     */
    fun cutKeep(clipId: String, keep: List<Pair<Double, Double>>, fileLength: Double) {
        val view = _ui.value.view ?: return
        val clip = view.clip(clipId) ?: return
        if (fileLength <= 0 || keep.isEmpty()) return
        val rate = clip.speed.coerceAtLeast(1e-6)
        val floor = view.clips
            .filter { it.id != clipId && it.trackId == clip.trackId && it.end <= clip.start + 1e-6 }
            .maxOfOrNull { it.end } ?: 0.0
        // 往前能吃多少（时间轴的秒），吃完窗口从文件的哪一秒起、时间轴上落到哪
        val head = (-clip.sourceStart / rate).coerceAtLeast(floor - clip.start)
        val from0 = clip.sourceStart + head * rate
        val endNow = clip.sourceStart + clip.duration * rate
        val tail = minOf(((fileLength - endNow).coerceAtLeast(0.0)) / rate, laneCeiling(view, clip))
        // 计划按**真能读到的**那段文件算：后面压着素材时窗口到不了 fileLength，
        // 圈在它外面的词得当场丢掉（planCut 自己夹），⛔报一个剪不出来的位置。
        val reach = endNow + tail * rate
        val plan = planCut(clip.start + head, from0, (reach - from0) / rate, rate, keep, minKeep = MIN_WINDOW)
        if (!plan.doingSomething) return
        // 就剩一段（圈的重叠了、或本来就只能拿一段）：走原来那颗「按这个裁」，片段在时间轴上的位置不动
        if (!plan.many) { trimWindow(clipId, plan.kept[0].first, plan.kept[0].second); return }
        val ops = ArrayList<JSONObject>()
        if (abs(head) > 1e-4) ops += Commands.trimClip(clipId, "start", head, ripple = false)
        if (abs(tail) > 1e-4) ops += Commands.trimClip(clipId, "end", tail, ripple = false)
        ops += Commands.cutOut(listOf(clipId), plan.onLane)
        change(t(R.string.wordTrim_cutMany, plan.kept.size)) { apply(Commands.batch(ops)) }
    }

    /**
     * The clip given back the whole file it reads ([fileLength], the platform's seconds):
     * 按词裁剪 says a picked word lies outside the window and offers this way back. Room is
     * measured before the cut, the same way [trimWindow] measures it - the head stops at the
     * clip in front of it rather than pushing anything.
     */
    fun restoreWindow(clipId: String, fileLength: Double) {
        val view = _ui.value.view ?: return
        val clip = view.clip(clipId) ?: return
        if (fileLength <= 0) return
        val rate = clip.speed.coerceAtLeast(1e-6)
        val floor = view.clips
            .filter { it.id != clipId && it.trackId == clip.trackId && it.end <= clip.start + 1e-6 }
            .maxOfOrNull { it.end } ?: 0.0
        val head = (-clip.sourceStart / rate).coerceAtLeast(floor - clip.start)
        val end = clip.sourceStart + clip.duration * rate
        val tail = minOf(((fileLength - end).coerceAtLeast(0.0)) / rate, laneCeiling(view, clip))
        if (abs(head) < 1e-4 && abs(tail) < 1e-4) return
        change(t(R.string.wordTrim_restore)) {
            apply(
                Commands.batch(
                    listOf(
                        Commands.trimClip(clipId, "start", head, ripple = false),
                        Commands.trimClip(clipId, "end", tail, ripple = false),
                    ),
                ),
            )
        }
    }

    /** A sound file (read aloud, recorded) into the bin and onto the timeline at [at]. */
    fun placeSound(file: String, at: Double, label: String) {
        change(label) {
            val after = api.import(path, file)
            val id = after.createdId ?: after.media.firstOrNull { it.path == file || File(it.path).name == File(file).name }?.id
                ?: return@change after
            val view = apply(Commands.addClipsInSequence(listOf(id), at))
            view.createdId?.let { created -> _ui.update { it.copy(selected = created) } }
            view
        }
    }

    /**
     * Material that is already on the phone because the platform fetched it from a
     * link (12-18): into the bin and onto the end of the picture, the way a picked
     * clip lands - no picker, no second copy.
     */
    fun placeFetched(file: String, label: String) {
        val at = _ui.value.view?.pictureEnd ?: _ui.value.position
        placeSound(file, at, label)
    }

    // -- effects, filters, transitions --

    /**
     * A package from the catalogue onto the selected clip: an effect or a
     * filter at the end of its picture chain (`updateClip` with the whole
     * `videoEffects`), a sound effect at the end of its sound chain
     * (`filters`). A transition is a clip of its own, centred on the cut
     * into the selected clip, or at the playhead with nothing selected.
     */
    fun applyPackage(kind: String, packageId: String, name: String) {
        if (kind == "transition") {
            val clip = selectedClip()
            if (clip?.kind == ClipKind.Transition) {
                // A transition clip selected: this one in its place, at its
                // defaults, one undo step. A transition's package is the clip.
                change(t(R.string.clipInspector_transition)) {
                    val view = apply(
                        Commands.batch(
                            listOf(
                                Commands.removeClips(listOf(clip.id), ripple = false),
                                Commands.addTransitionClip(packageId, name, clip.start, clip.duration, clip.trackId),
                            ),
                        ),
                    )
                    view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
                    view
                }
                return
            }
            val at = clip?.start ?: _ui.value.position
            val start = (at - 0.5).coerceAtLeast(0.0)
            change(t(R.string.clipInspector_transition)) {
                val view = apply(Commands.addTransitionClip(packageId, name, start, duration = 1.0))
                view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
                view
            }
            return
        }
        val clip = selectedClip() ?: return say(t(R.string.phoneEditor_selectClipFirst))
        val field = if (kind == "audio") "filters" else "videoEffects"
        val chain = (if (kind == "audio") clip.filters else clip.videoEffects).map { it.raw }
        change(name) { apply(Commands.setChain(clip.id, field, chain + AppliedEffect.fresh(packageId))) }
    }

    private val liveChains = Channel<Triple<String, String, List<JSONObject>>>(Channel.CONFLATED)

    init {
        viewModelScope.launch {
            for ((clipId, field, chain) in liveChains) {
                edits.withLock {
                    try {
                        val view = apply(Commands.setChain(clipId, field, chain))
                        saveSoon()
                        withContext(Dispatchers.IO) { preview?.refresh() }
                        _ui.update { it.copy(view = view) }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "live parameter failed", error)
                    }
                }
            }
        }
    }

    /**
     * One link of a chain changed as a slider moves: the newest whole chain
     * wins, so a drag sends only what the engine can keep up with.
     */
    fun setLink(clipId: String, field: String, index: Int, link: JSONObject) {
        val clip = _ui.value.view?.clip(clipId) ?: return
        // A transition's package and knobs are the clip itself, not a chain an edit replaces.
        if (clip.kind == ClipKind.Transition) return
        val chain = (if (field == "filters") clip.filters else clip.videoEffects).map { it.raw }.toMutableList()
        if (index !in chain.indices) return
        chain[index] = link
        liveChains.trySend(Triple(clipId, field, chain))
    }

    fun removeLink(clipId: String, field: String, index: Int) {
        val clip = _ui.value.view?.clip(clipId) ?: return
        val chain = (if (field == "filters") clip.filters else clip.videoEffects).map { it.raw }.toMutableList()
        if (index !in chain.indices) return
        chain.removeAt(index)
        change(t(R.string.common_remove)) { apply(Commands.setChain(clipId, field, chain)) }
    }

    /** Several links off one clip at once, (field, index) each: one undo step. */
    fun removeLinks(clipId: String, links: List<Pair<String, Int>>) {
        val clip = _ui.value.view?.clip(clipId) ?: return
        if (links.isEmpty()) return
        val commands = listOf("videoEffects", "filters").mapNotNull { field ->
            val gone = links.filter { it.first == field }.map { it.second }.toSet()
            if (gone.isEmpty()) return@mapNotNull null
            val chain = (if (field == "filters") clip.filters else clip.videoEffects).map { it.raw }
            Commands.setChain(clipId, field, chain.filterIndexed { i, _ -> i !in gone })
        }
        change(t(R.string.common_remove)) { apply(if (commands.size == 1) commands[0] else Commands.batch(commands)) }
    }

    fun undo() = change(t(R.string.studio_undo)) { api.undo(path) }
    fun redo() = change(t(R.string.studio_redo)) { api.redo(path) }

    fun split() {
        val clip = selectedClip() ?: return
        change(t(R.string.phoneEditor_split)) { apply(Commands.splitClips(listOf(clip.id), _ui.value.position)) }
    }

    fun delete() {
        val clip = selectedClip() ?: return
        _ui.update { it.copy(selected = null) }
        change(t(R.string.common_delete)) { apply(Commands.removeClips(listOf(clip.id), ripple = true)) }
    }

    /**
     * A copy of the whole clip right after it, on its lane, in one undo
     * step: the edit model's own `duplicateClips`.
     */
    fun duplicate() {
        val clip = selectedClip() ?: return
        change(t(R.string.studio_duplicate)) {
            val view = apply(Commands.duplicateClips(listOf(clip.id)))
            view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
            view
        }
    }

    /**
     * The picture under the playhead held for a second: `clips.freeze`, the
     * hold left selected. The playhead has to be inside the clip.
     */
    fun freeze() {
        val clip = selectedClip() ?: return
        val at = _ui.value.position
        val edge = 1.0 / (_ui.value.view?.fps ?: 30.0)
        if (at <= clip.start + edge || at >= clip.end - edge) return say(t(R.string.phoneEditor_moveInsideToFreeze))
        change(t(R.string.timelinePane_freeze)) {
            val view = api.clipsFreeze(path, clip.id, at)
            view.clips.firstOrNull { it.trackId == clip.trackId && kotlin.math.abs(it.start - at) < 1e-6 }
                ?.let { hold -> _ui.update { it.copy(selected = hold.id) } }
            view
        }
    }

    /** A picked file in place of the selected clip's, its place, length and look kept. */
    fun replace(uri: Uri?) {
        val clip = selectedClip() ?: return
        if (uri == null) return
        change(t(R.string.export_replace)) {
            val file = withContext(Dispatchers.IO) { copyIn(uri) }
            api.clipsReplace(path, clip.id, file.absolutePath)
        }
    }

    // -- 换人换背景 (12-19) --

    /** The watch loop of each open job, by clip: one per clip, up to three clips at a time. */
    private val swapLoops = mutableMapOf<String, Job>()

    /**
     * 这一枪挂在哪组口子上（12-22）：换人换背景走 /swap*，AI口播二创走 /oral*——
     * **同一条状态机**（排队/接回/下载/贴格一个不复制），只有端点、台账口和落盘名字不同。
     */
    private fun shotBase(mode: String?): String = if (mode == "oral") "oral" else "swap"
    private fun modeOf(clipId: String): String =
        _ui.value.swaps[clipId]?.request?.mode.orEmpty().ifBlank { "swap" }
    private fun shotFile(clipId: String, job: Long): File =
        File(app.mediaDir, "${'$'}{shotBase(modeOf(clipId))}-${'$'}job.mp4")

    /**
     * 「无缝衔接上一段」找上一段（12-20 人令）：同一条视频轨上、排在这格**前面**的最近一格，
     * 它那一枪换人换背景已经出片（done 且平台有 job id）才算数——返回那枪的 job id，找不到回 0。
     * 去字幕的产物不算"上一段"（尾巴是原片的尾巴，接不进换人链），没跑过/还在跑的都回 0。
     */
    fun prevDoneSwapJob(view: ProjectView, clip: Clip, forMode: String = "swap"): Long {
        val earlier = view.clips
            .filter { it.trackId == clip.trackId && it.kind == ClipKind.Video && it.id != clip.id && it.start < clip.start }
            .sortedByDescending { it.start }
        for (c in earlier) {
            val j = _ui.value.swaps[c.id] ?: continue
            if (j.job > 0L && j.status == "done" && j.request.mode.ifBlank { "swap" } == forMode) return j.job
        }
        return 0L
    }

    /**
     * One clip's picture handed to the platform: it cuts that span, regenerates it with
     * another person in another room, and the phone brings the clip back and puts it in
     * place. Nothing here waits on it - the sheet is closed the moment this is called, the
     * timeline draws the job on its clip, and the person keeps editing (12-18 人令:
     * 「点完执行之后，那个框就把它收了…用户还可以再编辑其他的」).
     *
     * The platform, not a filename, decides which material this is: its row when the name
     * carries one, its SHA-256 otherwise - the same two ways 按词裁剪 already asks.
     */
    fun swap(request: SwapRequest) {
        if (ZxAuth.token().isBlank()) return say(t(R.string.swap_signedOut))
        // The badge says the clip is busy, so it must be the truth: the platform still has that
        // shot on its pool, and starting a second one for the same clip is how a clip ends up
        // with two answers (12-19 resumeSwaps put old shots back into this map).
        if (_ui.value.swaps[request.clipId] != null) return say(t(R.string.swap_alreadyRunning))
        _ui.update { it.copy(swaps = it.swaps + (request.clipId to SwapJob(request))) }
        viewModelScope.launch {
            // The badge just claimed this clip is busy, so it has to stay the truth: a shot the
            // platform still holds for this clip - one the phone never picked back up - belongs
            // to it, and the answer here is to follow that shot, not to pay for a second one.
            // A shot the person dismissed by hand is different: they asked again, so they mean it.
            val view = _ui.value.view
            if (view != null) {
                val row = (runCatching {
                    withContext(Dispatchers.IO) {
                        ZxAuth.get("/${'$'}{shotBase(request.mode)}/mine")
                    }.optJSONArray("jobs")
                }.getOrNull()?.let { rows ->
                    (0 until rows.length()).asSequence().mapNotNull { rows.optJSONObject(it) }.firstOrNull {
                        it.optString("clip") == request.clipId && it.optString("status") in ONGOING &&
                            !seenSwap(it.optLong("job", 0L), "gone")
                    }
                })
                if (row != null) {
                    followSwap(row, view)
                    return@launch
                }
            }
            // 平台只认自己见过的行（12-20 夜）：从相册**替换**/导入的那一格，字节只在这台手机上，
            // 拿本地指纹去 /swap 会被门口挡下（400「平台里没有这条素材」）。先问这个号有没有现成的行
            // （按词裁剪可能已经传过同一份 ⇒ ⛔再传一遍字节），没有就**先上传再开枪**——进度长在这一格
            // 的牌子上，抽屉照旧即点即收。借来的配音素材是同一张嘴，一并先补行。
            var req = request
            if (req.video <= 0L) {
                val (row, why) = ensureRow(req.clipId, req.sha, req.path)
                if (row <= 0L) { failSwap(req.clipId, why ?: t(R.string.swap_notStarted)); return@launch }
                req = req.copy(video = row, sha = "")
            }
            var snd = req.audio
            if (snd.matches(Regex("[0-9a-f]{64}"))) {
                val (row, why) = ensureRow(req.clipId, snd, req.audioPath)
                if (row <= 0L) { failSwap(req.clipId, why ?: t(R.string.swap_notStarted)); return@launch }
                // 口播档补完行**仍按 sha 交**（12-22）：平台 audioResolve 拿数字先查配音表，
                // videos 行号撞上一条别人的 voice_jobs 行会被误判越权——sha 没有这种撞法。
                if (req.mode != "oral") snd = row.toString()
            }
            patchSwap(req.clipId) { it.copy(status = "queued", progress = 0, fetched = null) }
            val body = if (req.mode == "oral") {
                // AI口播二创（12-22）：确认稿+档位+声音三选，平台按 tier/audioMode 选引擎。
                // 自己念的干音已按 sha 交过行（ensureRow 那一步），平台按内容认它。
                JSONObject().put("video", req.video)
                    .put("from", req.from).put("to", req.to)
                    .put("tier", req.tier.ifBlank { "basic" })
                    // 「选时间轴已配音素材」在平台上就是"自己的一条声音"（mine 同一张嘴），
                    // 差别只在下面那两颗裁剪窗——UI 的 clip 档位翻成 mine 再交。
                    .put("audioMode", req.audioMode.ifBlank { "model" }.let { if (it == "clip") "mine" else it })
                    .put("audio", snd).put("anchor", req.anchorId)
                    .put("promptText", req.promptText).put("res", req.res.ifBlank { "480" })
                    .put("clip", req.clipId).put("line", req.lineText)
                    .also { if (req.seam && req.prev > 0L) it.put("seam", true).put("prev", req.prev) }
                    // 裁剪跟素材走（12-22）：选了时间轴上已配音的一格就把它的源秒窗一起交，
                    // 不开这个口＝报文一字不增（老平台/老行为照跑）。
                    .also { if (req.audioTo > req.audioFrom && req.audioFrom >= 0.0) it.put("audioFrom", req.audioFrom).put("audioTo", req.audioTo) }
                    // 成片跟着配音走（12-22 契约 §3）：把试听拿到的干音秒数递过去，平台按它垫尾+对齐；
                    // 没配音/没测到＝0＝不传＝老行为（按段窗）。
                    .also { if (req.secs > 0.0) it.put("secs", req.secs) }
            } else {
                JSONObject().put("video", req.video)
                    .put("from", req.from).put("to", req.to)
                    .put("char", req.char).put("scene", req.scene).put("audio", snd)
                    .put("clip", req.clipId)          // 台账记下是哪一格：重开接得回来（12-19）
                    // 借音的裁剪窗（12-22 同一颗修）：不传＝今天的行为一字不变
                    .also { if (req.audioTo - req.audioFrom >= 0.2 && req.audioFrom >= 0.0) it.put("audioFrom", req.audioFrom).put("audioTo", req.audioTo) }
                    .put("mode", req.mode.ifBlank { "swap" })   // detext＝AI去字幕（缺省 swap＝旧行为一字不动）
                    // 无缝衔接（12-20 人令）：开关默认不开；开了才把这两颗递过去，平台拿 prev 那枪的
                    // 产物自己截尾巴喂链——手机⛔自己剪、⛔把上一段字节再传一遍。不开＝报文一字不增。
                    .also { if (req.seam && req.prev > 0L) it.put("seam", true).put("prev", req.prev) }
            }
            // A refusal comes back as an answer, not as a thrown-away ask: the ledger line
            // the platform wrote (太短 / 超过一次能换的秒数 / 素材不在平台) is the sentence to show.
            val answer = runCatching {
                withContext(Dispatchers.IO) { ZxAuth.post("/${'$'}{shotBase(req.mode)}", body) }
            }.getOrElse { why ->
                if (why is CancellationException) throw why
                JSONObject().put("err", why.message ?: t(R.string.swap_didNotWork))
            }
            val job = answer.optLong("job", 0L)
            if (!answer.optBoolean("started") || job <= 0L) {
                failSwap(request.clipId, answer.optString("err").ifBlank { t(R.string.swap_notStarted) })
                return@launch
            }
            patchSwap(request.clipId) {
                it.copy(job = job, status = answer.optString("status", "queued").ifBlank { "queued" }, ahead = answer.optInt("ahead", 0))
            }
            watchSwap(request.clipId, job)
        }
    }

    /**
     * 「这些字节在这个号名下有没有行？没有就把它传上来」（12-20 夜）。
     * 成功给 (行号, null)；手机上交不出字节（文件没了）或平台拒收，给 (0, 该说的那句话)。
     * 上传走格子的牌子（`uploading` + 字节进度）：抽屉早收下了，人继续剪别的。
     * 服务端按 SHA-256 去重——传重了 ⛔占新盘，回来的就是那一行。
     */
    private suspend fun ensureRow(clipId: String, sha: String, path: String): Pair<Long, String?> {
        if (sha.isBlank()) return 0L to t(R.string.swap_missing)
        val known = runCatching {
            withContext(Dispatchers.IO) { ZxAuth.get("/videos/has?sha=$sha") }.optLong("id", 0L)
        }.getOrDefault(0L)
        if (known > 0L) return known to null
        val src = File(path)
        if (!src.isFile) return 0L to t(R.string.swap_noLocalFile)
        patchSwap(clipId) { it.copy(status = "uploading", progress = 0, error = null) }
        val up = runCatching {
            withContext(Dispatchers.IO) {
                ZxAuth.uploadVideo(src) { sent, total ->
                    patchSwap(clipId) {
                        it.copy(
                            progress = if (total > 0) ((sent * 99L) / total).toInt() else 0,
                            fetched = sent to total,
                        )
                    }
                }
            }
        }
        // /videos/upload 的回包把行包在 `video` 里（{"video":{…,"id":N},"dedup":…}）——
        // 闸第一轮就红在按顶层 id 读：字节其实进了表，App 却会永远说「原片没传上平台」。
        val got = up.getOrNull()
        val row = got?.optJSONObject("video")?.optLong("id", 0L) ?: got?.optLong("id", 0L) ?: 0L
        return if (row > 0L) row to null
        else 0L to (up.exceptionOrNull()?.message ?: t(R.string.swap_uploadFail))
    }

    /**
     * The phone was closed and the project opened again: the shot did not stop, and one that
     * finished while away still has its bytes on the platform. (12-19 人令:「APP重新进入，
     * 看不到进度了」— the map above only lived in that one process, so progress vanished with it.)
     *
     * The ledger is the truth, so the phone asks it: `/swap/mine` answers with each of this
     * account's recent shots plus the clip they belong to. Two facts stay the phone's own —
     * that a result already went onto its clip, and that the person dismissed that shot by
     * hand - and those are the only things worth writing down here.
     */
    fun resumeSwaps(view: ProjectView) {
        if (ZxAuth.token().isBlank()) return
        viewModelScope.launch {
            var picked = 0
            // 12-22：口播二创接同一条状态机——两个台账口都问，行里 mode 认门。
            for (path in listOf("/swap/mine", "/oral/mine")) {
                val rows = runCatching {
                    withContext(Dispatchers.IO) { ZxAuth.get(path) }.optJSONArray("jobs")
                }.getOrNull() ?: continue
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    if (followSwap(row, view)) picked++
                }
            }
            if (picked > 0) say(t(R.string.swap_pickedUp, picked))
        }
    }

    /**
     * One ledger row back onto the clip it belongs to: keep watching it, land what it made, or
     * show that it died. False when the row is not the phone's to pick up - no clip on it, a clip
     * that is gone, a shot the person dismissed, a result that already went on the clip.
     */
    private suspend fun followSwap(row: JSONObject, view: ProjectView): Boolean {
        val clipId = row.optString("clip")
        val job = row.optLong("job", 0L)
        if (clipId.isBlank() || job <= 0L || view.clip(clipId) == null) return false
        if (_ui.value.swaps.containsKey(clipId) || seenSwap(job, "gone")) return false
        val status = row.optString("status", "queued")
        // The pick itself comes back from the ledger too, so a shot that died while the phone was
        // away can be run again without the person choosing the person and the room a second time.
        val request = SwapRequest(
            clipId = clipId,
            video = row.optLong("video", 0L),
            from = row.optDouble("from", 0.0),
            to = row.optDouble("to", 0.0),
            char = row.optLong("char", 0L),
            scene = row.optLong("scene", 0L),
            audio = row.optString("audio", "orig").ifBlank {
                row.optString("audioRef", "orig").ifBlank { "orig" }
            },
            mode = row.optString("mode", "swap").ifBlank { "swap" },   // 去字幕接回来还写「去字幕中」
            // 口播枪照台账回（12-22）：档/音路/确认稿/场景图/分辨率——接回来的重试⛔变成另一枪
            tier = row.optString("tier", "basic").ifBlank { "basic" },
            audioMode = row.optString("audioMode", "model").ifBlank { "model" },
            promptText = row.optString("promptText", ""),
            anchorId = row.optLong("anchor", 0L),
            res = row.optString("res", "480").ifBlank { "480" },
            lineText = row.optString("line", ""),
            // 无缝衔接照台账回（台账里 seam＝档位数字）：这一枪当时开了接上一段，重开抽屉/
            // 失败重试就还按开的原样再来，⛔把它悄悄退化成不接的一枪。
            seam = row.optInt("seam", 0) > 0,
            prev = row.optLong("prev", 0L),
        )
        return when {
            status == "done" -> {
                // Already on that clip? The clip's own file says it (the platform's bytes went
                // under swap-<job>.mp4), and the phone remembers landing it. Either is enough.
                val onClip = view.clip(clipId)?.let { clip ->
                    view.media.firstOrNull { it.id == clip.mediaId }
                        ?.path?.endsWith("${shotBase(request.mode)}-$job.mp4") == true
                } == true
                if (seenSwap(job, "landed") || onClip) return false
                // It finished while the phone was shut: bring it back and put it in place, which
                // is what the person asked for before they left. The ledger's own bytes/sha ride
                // along, so a stale copy on the phone is fetched again instead of refused again.
                _ui.update { it.copy(swaps = it.swaps + (clipId to
                        SwapJob(request, job, "running", maxOf(row.optInt("progress", 0), 95),
                            wantBytes = row.optLong("bytes", 0L), wantSha8 = row.optString("sha8")))) }
                landSwap(clipId, job)
                true
            }
            status == "failed" -> {
                _ui.update { it.copy(swaps = it.swaps + (clipId to
                        SwapJob(request, job, "failed", error = row.optString("err")
                            .ifBlank { t(R.string.swap_resumeFailed) }))) }
                true
            }
            else -> {
                _ui.update { it.copy(swaps = it.swaps + (clipId to SwapJob(
                    request, job, status, row.optInt("progress", 0),
                    ahead = row.optInt("ahead", 0), stage = row.optString("stage"),
                ))) }
                watchSwap(clipId, job)
                true
            }
        }
    }

    /** The two things the platform cannot know: this phone landed it, or this person dropped it. */
    private val swapPrefs: android.content.SharedPreferences by lazy {
        getApplication<Application>().getSharedPreferences("swap", Context.MODE_PRIVATE)
    }

    private fun seenSwap(job: Long, what: String) = swapPrefs.getBoolean("$what-$job", false)

    private fun markSwap(job: Long, what: String) =
        swapPrefs.edit().putBoolean("$what-$job", true).apply()

    /**
     * 每一格最后一次挑的「换谁/换哪间房/用谁的声音」（12-20 人令截图那一幕：上一枪失败后
     * 重开抽屉，人和房间全退回默认——人重新点了人、房间忘了点，平台就按「只换人」跑了 L 档，
     * 钱花了、背景还是原片的）。抽屉重开先回这儿找，⛔让人以为挑过的还在。
     */
    fun lastSwapPick(clipId: String): Triple<Long, Long, String>? =
        swapPrefs.getString("pick-$clipId", null)?.split('|')?.takeIf { it.size == 3 }
            ?.let { Triple(it[0].toLongOrNull() ?: 0L, it[1].toLongOrNull() ?: 0L, it[2]) }

    fun saveSwapPick(clipId: String, char: Long, scene: Long, audio: String) =
        swapPrefs.edit().putString("pick-$clipId", "$char|$scene|$audio").apply()

    /** Ask again every few seconds until the platform says it is done, or gives up. */
    private fun watchSwap(clipId: String, job: Long) {
        swapLoops[clipId]?.cancel()
        val began = System.currentTimeMillis()
        swapLoops[clipId] = viewModelScope.launch {
            while (true) {
                delay(SWAP_POLL_MS)
                val answer = runCatching {
                    withContext(Dispatchers.IO) {
                        ZxAuth.get("/${shotBase(modeOf(clipId))}?job=$job")
                    }
                }.getOrNull()
                if (answer != null) {
                    val status = answer.optString("status")
                    if (status == "done") {
                        // `ready` is the platform saying the bytes are where it says they are,
                        // with their size and sha - the phone keeps both so the copy it already
                        // has is checked instead of trusted.
                        if (answer.optBoolean("ready")) {
                            patchSwap(clipId) {
                                it.copy(wantBytes = answer.optLong("bytes", 0L), wantSha8 = answer.optString("sha8"))
                            }
                            landSwap(clipId, job)
                        } else {
                            failSwap(clipId, t(R.string.swap_noFile))
                        }
                        return@launch
                    }
                    if (status == "failed" || status == "missing") {
                        failSwap(clipId, answer.optString("err").ifBlank { t(R.string.swap_didNotWork) })
                        return@launch
                    }
                    val done = patchSwap(clipId) {
                        it.copy(
                            status = status.ifBlank { it.status },
                            progress = maxOf(it.progress, answer.optInt("progress", 0)),
                            ahead = answer.optInt("ahead", 0),
                            stage = answer.optString("stage").ifBlank { it.stage },
                        )
                    }
                    if (!done) return@launch
                }
                if ((System.currentTimeMillis() - began) / 1000.0 > SWAP_MAX_WAIT) {
                    failSwap(clipId, t(R.string.swap_tooSlow))
                    return@launch
                }
            }
        }
    }

    /** The clip's own bytes back from the platform, then the clip pointed at them: one undo step. */
    private suspend fun landSwap(clipId: String, job: Long) {
        patchSwap(clipId) { it.copy(status = "pulling", progress = maxOf(it.progress, 95)) } ?: return
        val file = shotFile(clipId, job)
        val shot = _ui.value.swaps[clipId]
        // Bytes the phone already got (a download that was cut off by closing the app) are the
        // shot's own: put them on the clip, ⛔fetching the same file a second time - **while they
        // are that shot's bytes**. The platform's size and sha are what say so: a copy left over
        // from before the platform re-cut the shot is otherwise put on the clip, refused, and
        // retried from that same stale file forever (12-20 夜 `tasks 652`).
        if (file.isFile && file.length() > 0L && (shot == null || matchesPlatform(shot, file))) {
            if (finishSwap(clipId, job, file) == null) return
        } else if (file.isFile) {
            file.delete()
        }
        // 0 元的事⛔交给人点按钮（12-20 人令「让用户去点重跑就很扯」）：手机网掐断半截下载
        // 是常态（那一枪 1.24 MB 只到 1.08 MB），所以**每轮拉三次、每次验 sha/字节**，
        // 全断了再做一轮 0 元自愈——让平台把这一格重新对齐时长、重报 sha 再拉；
        // 两轮都不行才落到黄牌（黄牌留给人杀后台/换网这类手机自己断了的情况）。
        var lastWhy = ""
        for (round in 1..2) {
            for (attempt in 1..3) {
                if (_ui.value.swaps[clipId] == null) return          // 人把这枪撤了，收手
                val bytes = runCatching {
                    withContext(Dispatchers.IO) {
                        ZxAuth.download("/${shotBase(modeOf(clipId))}/file?job=$job", file) { done, total ->
                            patchSwap(clipId) { it.copy(fetched = done to total) }
                        }
                    }
                }.getOrElse { why ->
                    if (why is CancellationException) throw why
                    file.delete()
                    lastWhy = why.message ?: t(R.string.swap_didNotWork)
                    -1L
                }
                if (bytes > 0L && file.isFile) {
                    val now = _ui.value.swaps[clipId] ?: return
                    if (matchesPlatform(now, file)) {
                        val why = finishSwap(clipId, job, file)
                        if (why == null) return
                        file.delete()                                  // 贴被顶回：对齐后要重下，旧份留着没用
                        lastWhy = why
                    } else {
                        file.delete()
                        lastWhy = t(R.string.swap_landStale)
                    }
                } else if (bytes == 0L) {
                    file.delete()
                    lastWhy = t(R.string.swap_noFile)
                }
                if (attempt < 3) delay(1500L * attempt)               // 越试间隔越长，给网络喘气
            }
            // /swap/fit 只认换人枪（口播起枪时就对齐过，没有 fit 口）：oral 跳过这轮白问
            if (round == 1 && modeOf(clipId) != "oral") lastWhy = refitAndRecheck(clipId, job) ?: lastWhy
        }
        failLand(clipId, lastWhy.ifBlank { t(R.string.swap_didNotWork) })
    }

    /** 自愈那一轮：让平台重新对齐这一格的时长（0 元 CPU），把新的 sha/字节拿回来。回人话或 null。 */
    private suspend fun refitAndRecheck(clipId: String, job: Long): String? {
        runCatching { withContext(Dispatchers.IO) { ZxAuth.post("/swap/fit?job=$job", JSONObject()) } }
        val answer = runCatching {
            withContext(Dispatchers.IO) { ZxAuth.get("/${shotBase(modeOf(clipId))}?job=$job") }
        }.getOrNull() ?: return t(R.string.swap_didNotWork)
        when (answer.optString("status")) {
            "done" -> if (!answer.optBoolean("ready")) return t(R.string.swap_noFile)
            "failed", "missing" -> return answer.optString("err").ifBlank { t(R.string.swap_didNotWork) }
        }
        patchSwap(clipId) {
            it.copy(wantBytes = answer.optLong("bytes", 0L), wantSha8 = answer.optString("sha8"))
        }
        return null
    }

    /** Is the phone's copy the one the platform holds? Size first (free), then the sha it names. */
    private suspend fun matchesPlatform(shot: SwapJob, file: File): Boolean = withContext(Dispatchers.IO) {
        if (shot.wantBytes > 0L && file.length() != shot.wantBytes) return@withContext false
        val want = shot.wantSha8
        want.isBlank() || sha8(file).startsWith(want)
    }

    /** The file's sha256, hex - the platform identifies a piece of material by its content. */
    private fun sha8(file: File): String = runCatching {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    /**
     * Put it on the clip again. The shot is not run again: the phone asks the platform what it
     * holds (still there? how many bytes? which sha?), takes it if it must, and lands it.
     */
    fun retryLand(clipId: String) {
        val job = _ui.value.swaps[clipId]?.job ?: return
        swapLoops.remove(clipId)?.cancel()
        swapLoops[clipId] = viewModelScope.launch {
            // 先让平台把这一格的产物**对齐时长**再贴（12-19 口径：长了切、短了补定格，0 元 CPU，
            // ⛔重开一枪）。"贴不上"的真因就是产物比那一格短几帧（编辑器顶回 WindowPastSource）；
            // 新链在起枪时就对齐了，这一步对老枪才真干活，对新枪回 fitted=false（一次白问，不花钱）。
            // 口播链没有 fit 口（起枪时就按 ceil17 对齐过）：⛔拿 swap 的补救口去问
            if (modeOf(clipId) != "oral") {
                runCatching { withContext(Dispatchers.IO) { ZxAuth.post("/swap/fit?job=$job", JSONObject()) } }
            }
            val answer = runCatching {
                withContext(Dispatchers.IO) { ZxAuth.get("/${shotBase(modeOf(clipId))}?job=$job") }
            }.getOrNull()
            if (answer == null) return@launch failLand(clipId, t(R.string.swap_didNotWork))
            when (answer.optString("status")) {
                "done" -> if (!answer.optBoolean("ready")) {
                    // The library has lost the bytes: that is a shot that did not happen.
                    failSwap(clipId, t(R.string.swap_noFile))
                } else {
                    patchSwap(clipId) {
                        it.copy(wantBytes = answer.optLong("bytes", 0L), wantSha8 = answer.optString("sha8"))
                    }
                    landSwap(clipId, job)
                }
                "failed", "missing" ->
                    failSwap(clipId, answer.optString("err").ifBlank { t(R.string.swap_didNotWork) })
                else -> {
                    patchSwap(clipId) { it.copy(status = "running", progress = answer.optInt("progress", 0)) }
                    watchSwap(clipId, job)
                }
            }
        }
    }

    /** The shot exists; only placing it failed. Amber, retryable, and it costs nothing to try. */
    private fun failLand(clipId: String, reason: String) {
        swapLoops.remove(clipId)?.cancel()
        patchSwap(clipId) { it.copy(status = "landfailed", error = reason, fetched = null) }
    }

    /** Point that clip at those bytes: one undo step, and the phone remembers it landed here. */
    /** null＝贴上了；非 null＝顶回的人话（调用方决定自愈还是黄牌）。 */
    private suspend fun finishSwap(clipId: String, job: Long, file: File): String? {
        if (_ui.value.view?.clip(clipId) == null) {
            file.delete()
            dropSwap(clipId)
            return null                                     // 格子没了不是失败，是没必要
        }
        val refused = edits.withLock {
            _ui.update { it.copy(busy = true) }
            try {
                val view = api.clipsReplace(path, clipId, file.absolutePath)
                withContext(Dispatchers.IO) { preview?.refresh() }
                _ui.update { ui ->
                    ui.copy(
                        view = view,
                        selected = ui.selected?.takeIf { view.clip(it) != null },
                        position = ui.position.coerceAtMost(view.duration),
                        swaps = ui.swaps - clipId,
                        swapped = clipId,
                        message = t(R.string.swap_replaced),
                    )
                }
                markSwap(job, "landed")
                null
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "clips.replace failed", error)
                // 贴被顶回＝多半是那一格和产物差几帧：回人话让调用方走 0 元自愈
                // （平台重新对齐→重下→再贴），⛔一上来就把黄牌端给人看。
                (error as? ApiException)?.message ?: error.message ?: t(R.string.swap_noFile)
            } finally {
                _ui.update { it.copy(busy = false) }
                saveSoon()
            }
        }
        if (refused == null) swapLoops.remove(clipId)
        return refused
    }

    /** The top bar's 撤销 is the way back: the clip as it stood before the generated one landed. */
    fun undoSwap() {
        _ui.update { it.copy(swapped = null) }
        undo()
    }

    fun clearSwapped() = _ui.update { it.copy(swapped = null) }

    /** A job that will not come back: the clip's badge turns red and says why, and stays. */
    private fun failSwap(clipId: String, reason: String) {
        swapLoops.remove(clipId)?.cancel()
        patchSwap(clipId) { it.copy(status = "failed", error = reason, fetched = null) }
    }

    /** The person let the clip go, or deleted it: its job and its half-written file go with it. */
    fun dropSwap(clipId: String) {
        swapLoops.remove(clipId)?.cancel()
        val job = _ui.value.swaps[clipId]?.job ?: 0
        _ui.update { it.copy(swaps = it.swaps - clipId) }
        if (job > 0) {
            // The person let this one go: it must not walk back in the next time the project
            // opens (the ledger does not know they dismissed it).
            markSwap(job, "gone")
            File(app.mediaDir, "${shotBase(modeOf(clipId))}-$job.mp4.part").delete()
            // Nothing on the timeline points at it any more - a shot that landed left this map
            // before the person dismissed it - so its bytes go with it instead of squatting.
            File(app.mediaDir, "${shotBase(modeOf(clipId))}-$job.mp4").delete()
        }
    }

    /** The toolbar's label while a clip is being made: 生成中 42%, or 前面还有 2 个. */
    fun swapNote(clipId: String, mode: String = "swap"): String? {
        val job = _ui.value.swaps[clipId] ?: return null
        // 按钮后缀只报**自己这一档**的枪：去字幕跑着时「换人换背景」⛔跟着念「去字幕中」（12-20）
        // ⚠ 去字幕族有两档（detext＝下半屏白字 / detext-text＝整幅，12-20 晚人令「两个口子都开」）⇒
        //   问 "detext" 时两档都算自己人，⛔整幅枪跑着、按钮上却一声不吭
        val mine = if (mode == "detext") job.request.mode.startsWith("detext") else job.request.mode == mode
        if (!mine) return null
        return when {
            job.status == "failed" -> t(R.string.swap_failedBadge)
            job.status == "landfailed" -> t(R.string.swap_landFailBadge)
            job.status == "queued" && job.ahead > 0 -> t(R.string.swap_queued, job.ahead)
            job.status == "queued" -> t(R.string.swap_queuedOnly)
            job.status == "pulling" -> t(R.string.swap_pulling)
            else -> t(if (job.request.mode.startsWith("detext")) R.string.detext_running else R.string.swap_running, job.progress)
        }
    }

    /** Change one clip's job, if it is still being followed; false when it is not. */
    private fun patchSwap(clipId: String, patch: (SwapJob) -> SwapJob): Boolean {
        val now = _ui.value.swaps[clipId] ?: return false
        _ui.update { it.copy(swaps = it.swaps + (clipId to patch(now))) }
        return true
    }

    /** Jobs whose clip is no longer on the timeline are wrong to keep: their clip is gone. */
    private fun pruneSwaps(view: ProjectView) {
        for (clipId in _ui.value.swaps.keys.toList()) {
            if (view.clip(clipId) == null) dropSwap(clipId)
        }
    }

    private val reverses = JobTracker("reverse", ::onReverse)

    init {
        viewModelScope.launch { api.rawEvents.collect { reverses.offer(it) } }
    }

    /**
     * The selected clip's span written backwards (`clips.reverse`, a job),
     * then shown from the copy (`clips.useReversed`) as one undo step.
     */
    fun reverse() {
        val clip = selectedClip() ?: return
        if (_ui.value.reversing != null) return say(t(R.string.phoneEditor_reverseRunning))
        _ui.update { it.copy(reversing = clip.id to 0f) }
        reverses.expect()
        viewModelScope.launch {
            try {
                reverses.start(api.clipsReverse(path, clip.id))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                say(error.message ?: t(R.string.phoneEditor_reverseNotStarted))
            }
        }
    }

    fun cancelReverse() {
        val job = reverses.job ?: return
        viewModelScope.launch {
            try {
                api.reverseCancel(job)
            } catch (error: Exception) {
                Log.w(TAG, "reverse cancel failed", error)
            }
        }
    }

    private fun onReverse(event: JSONObject) {
        when (event.optString("event")) {
            "reverse.progress" -> _ui.update { ui ->
                ui.copy(reversing = ui.reversing?.copy(second = event.optDouble("fraction", 0.0).toFloat()))
            }
            "reverse.done" -> {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                change(t(R.string.common_reverse)) { api.clipsUseReversed(path, event) }
            }
            "reverse.failed" -> {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                if (!event.wasCancelled()) say(event.errorMessage(t(R.string.phoneJobs_didNotWork)))
            }
        }
    }

    fun setSpeed(speed: Double) {
        val clip = selectedClip() ?: return
        change(t(R.string.common_speed)) { apply(Commands.setClipSpeed(clip.id, speed)) }
    }

    fun setVolume(volume: Double) {
        val clip = selectedClip() ?: return
        change(t(R.string.phoneCommon_volume)) { apply(Commands.updateClip(clip.id, JSONObject().put("volume", volume))) }
    }

    fun setOpacity(opacity: Double) {
        val clip = selectedClip() ?: return
        change(t(R.string.common_opacity)) { apply(Commands.updateClip(clip.id, JSONObject().put("opacity", opacity.coerceIn(0.0, 1.0)))) }
    }

    fun setFades(fadeIn: Double, fadeOut: Double) {
        val clip = selectedClip() ?: return
        change(t(R.string.motion_fade)) { apply(Commands.updateClip(clip.id, JSONObject().put("fadeIn", fadeIn).put("fadeOut", fadeOut))) }
    }

    /** A crop, mask or animation patch ([ClipLook.kt]) onto the selected clip: one undo step. */
    fun setLook(@StringRes label: Int, patch: JSONObject) {
        val clip = selectedClip() ?: return
        change(t(label)) { apply(Commands.updateClip(clip.id, patch)) }
    }

    fun toggleMute() {
        val clip = selectedClip() ?: return
        change(t(if (clip.muted) R.string.phoneEditor_unmute else R.string.studio_mute)) { apply(Commands.updateClip(clip.id, JSONObject().put("muted", !clip.muted))) }
    }

    /** The main track's own sound off or on, every clip on it in one undo step. */
    fun setTrackSoundMuted(trackId: String, muted: Boolean) {
        val clips = _ui.value.view?.clips?.filter { it.trackId == trackId && it.kind == ClipKind.Video }.orEmpty()
        if (clips.isEmpty()) return
        change(t(if (muted) R.string.studio_mute else R.string.phoneEditor_unmute)) {
            apply(Commands.batch(clips.map { Commands.updateClip(it.id, JSONObject().put("muted", muted)) }))
        }
    }

    /** The selected clip's file made a template's slot, or back: the file a person's own replaces when the template is used. */
    fun toggleSlot() {
        val clip = selectedClip() ?: return
        val media = _ui.value.view?.media?.firstOrNull { it.id == clip.mediaId } ?: return
        change(t(R.string.phoneTemplates_slot)) { apply(Commands.setMediaPlaceholder(media.id, !media.placeholder)) }
    }

    fun flip() {
        val clip = selectedClip() ?: return
        change(t(R.string.motion_flip)) { apply(Commands.updateClip(clip.id, JSONObject().put("flipH", !clip.flipH))) }
    }

    /**
     * A picture placed on the preview: `setClipTransform`, one undo step
     * at the end of the gesture. Scale over the fitted size, offsets as
     * fractions of the frame, clockwise degrees.
     */
    fun setTransform(clipId: String, scale: Double, offsetX: Double, offsetY: Double, rotation: Double) {
        change(t(R.string.phoneEditor_move)) { apply(Commands.setClipTransform(clipId, scale, offsetX, offsetY, rotation)) }
    }

    fun resetTransform() {
        val clip = selectedClip() ?: return
        setTransform(clip.id, 1.0, 0.0, 0.0, 0.0)
    }

    /**
     * The keyframe diamond: the selected clip's placement and opacity keyed
     * where the playhead is, or those keys taken off when it already sits
     * on one.
     */
    fun toggleKeyframe() {
        val clip = selectedClip() ?: return
        if (clip.duration <= 0) return
        val at = ((_ui.value.position - clip.start) / clip.duration).coerceIn(0.0, 1.0)
        val tolerance = 0.5 / ((_ui.value.view?.fps ?: 30.0) * clip.duration)
        val properties = listOf(
            "scale" to clip.scale, "offsetX" to clip.offsetX, "offsetY" to clip.offsetY,
            "rotation" to clip.rotation, "opacity" to clip.opacity,
        )
        if (clip.keyedAt(at, tolerance)) {
            val commands = clip.keys.flatMap { (property, ats) ->
                ats.filter { kotlin.math.abs(it - at) <= tolerance }.map { Commands.clearClipKey(clip.id, property, it) }
            }
            change(t(R.string.phoneEditor_keyframe)) { apply(Commands.batch(commands)) }
        } else {
            change(t(R.string.phoneEditor_keyframe)) { apply(Commands.batch(properties.map { (name, value) -> Commands.setClipKey(clip.id, name, at, value) })) }
        }
    }

    /** The frame's shape: `project.setVideo`, the rate kept. */
    fun setAspect(width: Int, height: Int) {
        val view = _ui.value.view ?: return
        if (view.width == width && view.height == height) return
        change(t(R.string.phoneEditor_aspect)) { api.setVideo(path, width, height, view.rateNum, view.rateDen) }
    }

    fun setBackground(background: JSONObject) {
        val view = _ui.value.view ?: return
        change(t(R.string.clipInspector_background)) { apply(Commands.setTimelineBackground(view.timelineId, background)) }
    }

    fun rename(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        change(t(R.string.phoneCommon_rename)) {
            api.rename(path, clean)
            api.get(path)
        }
    }

    /** The clip under the playhead on [trackId], selected: the Edit tool. */
    fun selectAtPlayhead(trackId: String?) {
        val view = _ui.value.view ?: return
        val at = _ui.value.position
        val clip = view.clips.firstOrNull { (trackId == null || it.trackId == trackId) && at >= it.start && at < it.end }
            ?: view.clips.filter { trackId == null || it.trackId == trackId }.minByOrNull { kotlin.math.abs(it.start - at) }
        select(clip?.id)
    }

    /** A new title at the playhead, or the selected one restyled when [clipId] names it. */
    fun saveText(clipId: String?, content: String, fontSize: Double, color: String, fontWeight: Double? = null) {
        if (content.isBlank()) return
        val existing = _ui.value.view?.clip(clipId)
        val lane = existing?.let { clip -> _ui.value.view?.tracks?.firstOrNull { it.id == clip.trackId } }
        val captions = lane?.captions
        change(t(R.string.common_text)) {
            if (existing != null && lane != null && captions != null) {
                // A caption: its words are its own, its look is the lane's,
                // and the lane's look restyles every caption on it - one edit.
                val words = Commands.updateClip(existing.id, JSONObject().put("text", Commands.textStyle(content, fontSize, color, existing.text, fontWeight)))
                val style = Commands.textStyle("", fontSize, color, captions.optJSONObject("style"), fontWeight)
                val look = JSONObject(captions.toString()).put("style", style)
                apply(Commands.batch(listOf(words, Commands.setCaptionLook(lane.id, look))))
            } else if (existing != null) {
                apply(Commands.updateClip(existing.id, JSONObject().put("text", Commands.textStyle(content, fontSize, color, existing.text, fontWeight))))
            } else {
                val view = apply(Commands.addTextClip(_ui.value.position, Commands.textStyle(content, fontSize, color, fontWeight = fontWeight)))
                view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
                view
            }
        }
    }

    // -- cover --

    /** The frame under the playhead as the cover. */
    fun setCoverFrame() {
        val at = _ui.value.position
        change(t(R.string.phoneCover_title)) { apply(Commands.setCover(time = at)) }
    }

    /** A picture from the phone as the cover, copied in so the project keeps it. */
    fun setCoverPicture(uri: Uri?) {
        if (uri == null) return
        change(t(R.string.phoneCover_title)) {
            val file = withContext(Dispatchers.IO) { copyIn(uri) }
            apply(Commands.setCover(picture = file.absolutePath))
        }
    }

    /** Back to a frame early in the edit. */
    fun resetCover() {
        if (_ui.value.view?.cover == null) return
        change(t(R.string.phoneCover_title)) { apply(Commands.setCover()) }
    }

    /** A sticker from the Stickers page at the playhead, over the picture, and selected. */
    fun addSticker(card: ShapeCard, name: String) {
        change(t(R.string.phoneEditor_sticker)) {
            val view = apply(Commands.addShapeClip(_ui.value.position, card.style, name))
            view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
            view
        }
    }

    /**
     * Picked files copied into the app's storage (the engine reads paths),
     * imported one by one in the order picked, then laid down as one run:
     * pictures after the last picture, sound at the playhead.
     */
    fun import(uris: List<Uri>, audio: Boolean) {
        if (uris.isEmpty()) return
        change(t(R.string.mediaPane_import)) {
            var view: ProjectView? = null
            val ids = mutableListOf<String>()
            for (uri in uris) {
                val file = withContext(Dispatchers.IO) { copyIn(uri) }
                val after = api.import(path, file.absolutePath)
                view = after
                val id = after.createdId ?: after.media.firstOrNull { it.path == file.absolutePath || File(it.path).name == file.name }?.id
                if (id != null) ids += id
            }
            if (ids.isEmpty()) return@change view
            val start = if (audio) _ui.value.position else view?.pictureEnd ?: 0.0
            apply(Commands.addClipsInSequence(ids, start))
        }
    }

    /**
     * Picked pictures over the main track: each onto a new lane on top, at
     * the playhead.
     */
    fun importOverlay(uris: List<Uri>) {
        if (uris.isEmpty()) return
        change(t(R.string.phoneEditor_overlay)) {
            var view: ProjectView? = null
            for (uri in uris) {
                val file = withContext(Dispatchers.IO) { copyIn(uri) }
                val after = api.import(path, file.absolutePath)
                val id = after.createdId ?: after.media.firstOrNull { it.path == file.absolutePath || File(it.path).name == file.name }?.id
                    ?: continue
                val lane = apply(Commands.addTrack(bottom = false))
                val trackId = lane.createdId ?: lane.tracks.last().id
                view = apply(Commands.addClip(id, trackId, _ui.value.position, ripple = false))
                view.createdId?.let { created -> _ui.update { it.copy(selected = created) } }
            }
            view
        }
    }

    /** A picked SubRip file's subtitles as captions where it times them, one undo step (#918). */
    /** A SubRip file as captions, low on the frame at the middle size. */
    fun importSubtitles(uri: Uri) {
        change(t(R.string.captions_captions)) {
            val file = withContext(Dispatchers.IO) { copyIn(uri) }
            try {
                api.captionsImport(path, file.absolutePath, "bottom", "medium")
            } finally {
                file.delete()
            }
        }
    }

    private fun copyIn(uri: Uri): File {
        val resolver = getApplication<Application>().contentResolver
        var name = "picked-${System.currentTimeMillis()}"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        // Each pick its own file: two picks of one name are two files.
        val target = File(app.mediaDir, "${System.currentTimeMillis()}-${name.replace('/', '_')}")
        val input = resolver.openInputStream(uri) ?: throw IOException("The provider would not open $uri")
        input.use { stream -> target.outputStream().use { stream.copyTo(it, 1 shl 20) } }
        return target
    }

    // -- export --

    fun export(choice: ExportChoice) {
        val view = _ui.value.view ?: return
        pause()
        viewModelScope.launch {
            // The document on disk first: what renders is what was saved.
            try {
                api.save(path)
            } catch (error: Exception) {
                Log.w(TAG, "save before export failed", error)
            }
            exports.start(path, view.name.ifBlank { "Concat" }, view.width, view.height, choice)
                .onFailure { say(it.message ?: t(R.string.phoneEditor_exportNotStarted)) }
        }
    }

    // -- lifecycle --

    /**
     * The app gone out of sight (ON_STOP): the project written now, not
     * after the edits' pause. Once out of sight the process may be frozen
     * or killed at any moment - swiped away in the recent apps, or for
     * memory - so this may be the last write there is. It does not wait
     * for an edit still on its way (a file being copied in can take
     * seconds): that edit writes itself when it lands.
     */
    fun stopped() {
        hidden = true
        saving?.cancel()
        save()
    }

    /** The app back in sight (ON_START): edits are written at the next stop again. */
    fun started() {
        hidden = false
    }

    /**
     * An edit landed: written once the edits pause for [SAVE_PAUSE_MS], so
     * a crash with the app in use loses a moment's work and not everything
     * since it was last put away, and a slider dragged writes once; at once
     * when the app is out of sight.
     */
    private fun saveSoon() {
        saving?.cancel()
        if (hidden) return save()
        saving = viewModelScope.launch {
            delay(SAVE_PAUSE_MS)
            save()
        }
    }

    /**
     * Writes the project as the engine holds it, at once: straight onto an
     * IO thread, on the application's scope, so the screen going with the
     * app cannot cancel it. The engine writes before it replies, and keeps
     * the newest of two writes that cross.
     */
    private fun save() {
        if (closed) return
        app.scope.launch(Dispatchers.IO) {
            try {
                api.save(path)
            } catch (error: Exception) {
                Log.w(TAG, "save failed", error)
            }
        }
    }

    /** Back: save, close the project, let the preview go, then [done]. */
    fun close(done: () -> Unit) {
        if (closed) return done()
        closed = true
        val shown = preview
        preview = null
        viewModelScope.launch {
            withContext(NonCancellable + Dispatchers.IO) {
                try {
                    shown?.pause()
                    shown?.release()
                    writeCard()
                    api.close(path, save = true)
                } catch (error: Exception) {
                    Log.w(TAG, "close failed", error)
                }
            }
            done()
        }
    }

    /**
     * The projects screen's card for this project: a frame from the edit
     * (`preview.frame` to a PNG in the folder) and its length, written as
     * the editor closes.
     */
    private suspend fun writeCard() {
        val view = _ui.value.view ?: return
        val folder = File(path)
        try {
            File(folder, CARD).writeText(
                JSONObject().put("duration", view.duration).put("clips", view.clips.size)
                    .put("savedAt", System.currentTimeMillis()).toString(),
            )
        } catch (error: Exception) {
            Log.w(TAG, "no card for $path", error)
        }
        if (view.clips.isEmpty()) {
            File(folder, THUMBNAIL).delete()
            return
        }
        val tall = view.height >= view.width
        val width = if (tall) 270 else 480
        val height = (width * view.height.toDouble() / view.width.coerceAtLeast(1)).toInt()
        try {
            api.projectCover(path, File(folder, THUMBNAIL).absolutePath, width, height)
        } catch (error: Exception) {
            Log.w(TAG, "no thumbnail for $path: ${error.message}")
        }
    }

    override fun onCleared() {
        val shown = preview
        preview = null
        if (shown != null) app.scope.launch(Dispatchers.IO) { shown.release() }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }
    /** 固定按钮条（12-22）：不满足条件的功能点击＝预览上一句轻提示（⛔弹框、⛔禁用变灰）。 */
    fun hint(message: String) = _ui.update { it.copy(message = message) }
    private fun t(@StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)
    private fun say(message: String) = _ui.update { it.copy(message = message) }
    private fun selectedClip() = _ui.value.view?.clip(_ui.value.selected)

    companion object {
        private const val TAG = "concat-editor"
        /** A window shorter than this is a slip of the finger, not a cut (a word is ~0.2 s). */
        private const val MIN_WINDOW = 0.05
        /** Vulkan, falling back to OpenGL ES inside the engine. */
        private const val MODE = "vulkan"
        /** The projects screen's card for a project: its frame and its facts, in its folder. */
        const val THUMBNAIL = ".concat-thumb.png"
        const val CARD = ".concat-card.json"
        /** The timeline's cover square, painted at this many pixels a side. */
        private const val COVER_SIDE = 160
        /** How long the edits pause before they are written, as on the desktop. */
        private const val SAVE_PAUSE_MS = 1500L
        /** A generation is minutes long: ask often enough to feel live, rarely enough to be free. */
        private const val SWAP_POLL_MS = 2500L
        /** A job that has not answered in half an hour is not coming; say so rather than spin. */
        private const val SWAP_MAX_WAIT = 1800.0
        /** What the platform calls a shot that is not over yet (`pulling` is the phone's own word). */
        private val ONGOING = setOf("queued", "running", "pulling")
    }
}
