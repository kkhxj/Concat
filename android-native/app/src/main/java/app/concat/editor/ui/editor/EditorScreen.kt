// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import androidx.compose.ui.res.stringResource
import app.concat.editor.R
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.concat
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.components.ToolButton
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.shortTimecode
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Dimens
import app.concat.editor.ui.theme.Motion
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.delay

/**
 * 12-22 人令（v2 原型拍板）：按钮条**固定一排 10 枚**，进时间轴永远同一排，
 * 不随选没选片段变化 ⇒ 原来那套「三态菜单（Root/Audio/Text）」整个撤掉。
 * needs＝这一枚对片段的要求，不满足点击→预览上一句轻提示（⛔弹框）。
 */
private enum class Needs { None, Clip, Video, Sound }

/** A tool's options, open above the toolbar. */
private enum class Panel { Speed, Volume, Opacity, Fade, Crop, Mask, Animation, TextNew, TextEdit, Effects, Filters, Transitions, Aspect, Background, Captions, Speech, Voiceover, AiDub, Stickers, Cover, MediaChoice, Grab, WordTrim, SwapScene, Detext, Oral, Wiz }

/** The panels that belong to the selected clip, closed when it is let go. */
private val CLIP_PANELS = setOf(Panel.Speed, Panel.Volume, Panel.Opacity, Panel.Fade, Panel.Crop, Panel.Mask, Panel.Animation, Panel.TextEdit, Panel.Effects, Panel.Filters, Panel.WordTrim, Panel.SwapScene, Panel.Detext, Panel.Oral)

/**
 * One tool of the bottom toolbar. submenu 非空＝这一枚点开是二级浮层（配音/更多），
 * 浮层里的每一枚自己带条件（12-22 固定按钮条：一级永远 10 枚）。
 */
private class Tool(
    val icon: ImageVector,
    val label: String,
    val enabled: Boolean = true,
    val active: Boolean = false,
    val submenu: List<Tool> = emptyList(),
    val onClick: () -> Unit,
)

/**
 * The editor: a top bar, the preview (at most about 42% of
 * the height: the timeline is the product), the transport, the timeline,
 * and a scrollable toolbar whose tools open their options in a panel
 * above it. [startTool] opens a panel at once ("captions", "speech").
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditorScreen(path: String, session: Int, onClosed: () -> Unit, startTool: String? = null) {
    val application = LocalContext.current.applicationContext as Application
    val model: EditorViewModel = viewModel(
        key = "$path#$session",
        factory = viewModelFactory { initializer { EditorViewModel(application, path) } },
    )
    // The panels' own models, one each per open project: their jobs outlive the panel.
    val captions: CaptionsViewModel = viewModel(
        key = "$path#$session#captions",
        factory = viewModelFactory { initializer { CaptionsViewModel(application, path) } },
    )
    val speech: SpeechViewModel = viewModel(
        key = "$path#$session#speech",
        factory = viewModelFactory { initializer { SpeechViewModel(application, path) } },
    )
    val voiceover: VoiceoverViewModel = viewModel(
        key = "$path#$session#voiceover",
        factory = viewModelFactory { initializer { VoiceoverViewModel(application) } },
    )
    val aiDub: AiDubViewModel = viewModel(
        key = "$path#$session#aidub",
        factory = viewModelFactory { initializer { AiDubViewModel(application) } },
    )
    // The platform's link fetcher has a job of its own: closing the sheet must not
    // lose a clip that is still being fetched, and the person must still see why a
    // link was refused.
    val grab: ZxGrabViewModel = viewModel(
        key = "$path#$session#grab",
        factory = viewModelFactory { initializer { ZxGrabViewModel(application) } },
    )
    // 按词裁剪的词表是从平台拉来的，一次识别几十秒：抽屉关了也不该把活丢掉（12-18）。
    val wordTrim: WordTrimViewModel = viewModel(
        key = "$path#$session#wordtrim",
        factory = viewModelFactory { initializer { WordTrimViewModel(application) } },
    )
    // 换人换背景：抽屉里的选项可以丢，跑着的那一枪不能丢（12-19）。
    val swapScene: SwapSceneViewModel = viewModel(
        key = "$path#$session#swapscene",
        factory = viewModelFactory { initializer { SwapSceneViewModel(application) } },
    )
    // AI口播二创（12-22）：跑着的枪在项目机器里，抽屉状态丢了不丢枪（同换人换背景）。
    val oralSheet: OralSheetViewModel = viewModel(
        key = "$path#$session#oralsheet",
        factory = viewModelFactory { initializer { OralSheetViewModel(application) } },
    )
    // 数字人口播向导（12-26 六步）：单子在平台服务端跑，抽屉关了枪照开（同口播二创）。
    val wizSheet: WizSheetViewModel = viewModel(
        key = "$path#$session#wiz",
        factory = viewModelFactory { initializer { WizSheetViewModel(application) } },
    )
    val catalogue: CatalogueViewModel = viewModel(
        key = "catalogue",
        factory = viewModelFactory { initializer { CatalogueViewModel(application) } },
    )
    val ui by model.ui.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    var panel by remember {
        mutableStateOf(
            when (startTool) {
                "captions" -> Panel.Captions
                "speech" -> Panel.Speech
                "wiz" -> Panel.Wiz
                else -> null
            },
        )
    }
    var shownPanel by remember { mutableStateOf(panel) }
    if (panel != null) shownPanel = panel
    // 12-26 人令：加素材入口先选路（0=链接 1=手机视频 2=手写稿），进向导直达该模式的清爽界面。
    var wizMode by remember { mutableStateOf(0) }
    var catalogueShelf by remember { mutableStateOf<Shelf?>(null) }
    var catalogueAdjust by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var inlineEdit by remember { mutableStateOf<String?>(null) }

    // Pause when the app is covered; save when it is no longer seen.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> model.pause()
                Lifecycle.Event.ON_STOP -> model.stopped()
                Lifecycle.Event.ON_START -> model.started()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    BackHandler {
        when {
            inlineEdit != null -> inlineEdit = null
            fullscreen -> fullscreen = false
            panel != null -> panel = null
            ui.selected != null -> model.select(null)
            else -> model.close(onClosed)
        }
    }

    val pickVisual = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        model.import(uris, audio = false)
    }
    val pickOverlay = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        model.importOverlay(uris)
    }
    val pickAudio = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        model.import(uris, audio = true)
    }
    val pickReplacement = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        model.replace(uri)
    }
    val pickCover = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        model.setCoverPicture(uri)
    }
    val pickReplacementSound = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        model.replace(uri)
    }
    fun addMedia() = pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    // The 媒体 tool asks which way first (12-18): the phone's own files, or a link the
    // platform fetches - the web page's two entries, in the order a person expects them.
    fun askMedia() { panel = Panel.MediaChoice }

    val view = ui.view
    // Opened for captions on a project with nothing in it to caption (the
    // home's Auto captions): the video is asked for first, then the
    // captions open on it. Cancelling the pick still opens the captions.
    var askedForVideo by remember { mutableStateOf(startTool != "captions") }
    val pickForCaptions = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) model.import(listOf(uri), audio = false)
        panel = Panel.Captions
    }
    LaunchedEffect(view != null) {
        if (askedForVideo || view == null) return@LaunchedEffect
        askedForVideo = true
        if (view.clips.none { it.kind.hasSound }) {
            panel = null
            pickForCaptions.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
    }
    val coverImage = remember(ui.cover) { ui.cover?.asImageBitmap() }
    val selected = view?.clip(ui.selected)
    val mainTrackId = view?.let { v -> v.tracks.getOrNull(mainTrackIndex(v))?.id }

    // A clip's panels go when the clip does.
    LaunchedEffect(selected?.id) {
        if (selected == null && panel in CLIP_PANELS) panel = null
        if (selected != null && panel == Panel.TextNew) panel = null
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        val total = maxHeight
        val imeVisible = WindowInsets.isImeVisible
        val previewHeight: Dp = if (fullscreen) total - Dimens.topBar - Dimens.transport else total * Dimens.PREVIEW_SHARE
        Column(Modifier.fillMaxSize()) {
            TopBar(
                name = view?.name ?: "",
                resolution = view?.let { resolutionLabel(it) } ?: "",
                canExport = view != null && view.clips.isNotEmpty(),
                swapped = ui.swapped != null,
                onUndoSwap = { model.undoSwap() },
                onClose = { model.close(onClosed) },
                onRename = { renaming = true },
                onExport = { exporting = true },
            )

            // The preview, letterboxed on the page.
            BoxWithConstraints(
                Modifier.fillMaxWidth().height(previewHeight).padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (view != null) {
                    val aspect = if (view.height > 0) view.width.toFloat() / view.height else 9f / 16f
                    val roomW = maxWidth - 24.dp
                    val roomH = maxHeight
                    val (w, h) = if (roomW / roomH > aspect) Pair(roomH * aspect, roomH) else Pair(roomW, roomW / aspect)
                    Box(Modifier.size(w, h).background(Color.Black)) {
                        PreviewSurface(model, Modifier.fillMaxSize())
                        if (ui.previewSlower) SlowerPreviewNote(Modifier.align(Alignment.BottomCenter))
                        PreviewOverlay(
                            view = view,
                            position = ui.position,
                            selected = if (inlineEdit != null) null else ui.selected,
                            mainTrackId = mainTrackId,
                            bounds = ui.bounds,
                            onSelect = {
                                model.select(it)
                            },
                            onCommit = { id, p -> model.setTransform(id, p.scale, p.offsetX, p.offsetY, p.rotation) },
                            onEditText = {
                                model.pause()
                                inlineEdit = it
                            },
                        )
                        inlineEdit?.let { id ->
                            view.clip(id)?.let { clip ->
                                InlineTextEditor(clip, w, h, onDone = { content ->
                                    val style = clip.text
                                    model.saveText(
                                        clip.id, content,
                                        style?.optDouble("fontSize", 0.07) ?: 0.07,
                                        style?.optString("color", "#ffffff") ?: "#ffffff",
                                    )
                                    inlineEdit = null
                                })
                            }
                        }
                    }
                }
            }

            Transport(
                position = ui.position,
                duration = view?.duration ?: 0.0,
                playing = ui.playing,
                canUndo = view?.canUndo == true,
                canRedo = view?.canRedo == true,
                keyframe = selected?.takeIf { it.placeable }?.let { clip ->
                    val at = ((ui.position - clip.start) / clip.duration.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
                    clip.keyedAt(at, 0.5 / ((view?.fps ?: 30.0) * clip.duration.coerceAtLeast(1e-6)))
                },
                fullscreen = fullscreen,
                onPlay = model::togglePlay,
                onUndo = model::undo,
                onRedo = model::redo,
                onKeyframe = model::toggleKeyframe,
                onFullscreen = { fullscreen = !fullscreen },
            )

            if (!fullscreen) {
                // Clipped, so a panel sliding up never draws over the toolbar.
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
                    val room = maxHeight
                    if (view != null) {
                        Timeline(
                            view = view,
                            projectPath = path,
                            media = application.concat.media,
                            position = ui.position,
                            selected = ui.selected,
                            onScrub = model::scrubTo,
                            onSelect = {
                                model.select(it)
                            },
                            onMove = model::move,
                            onTrim = model::trim,
                            onTransition = { next ->
                                model.select(next)
                                panel = Panel.Transitions
                            },
                            onMuteTrack = model::setTrackSoundMuted,
                            onCover = {
                                model.select(null)
                                panel = Panel.Cover
                            },
                            cover = coverImage,
                            swaps = ui.swaps,
                        )
                    }
                    // 加素材的浮标：钉在屏幕右边，⛔跟着时间轴滑走（人和剪映的心智都是"随时能加"）。
                    // 点它和按底部的「媒体」是同一件事：先问本地还是网上链接。
                    if (panel == null && view != null) {
                        val tip = stringResource(R.string.phoneTimeline_addMedia)
                        Box(
                            Modifier.align(Alignment.CenterEnd).padding(end = 12.dp).size(46.dp)
                                .clip(CircleShape).background(ConcatColors.accent)
                                .clickable(onClickLabel = tip, onClick = { askMedia() }),
                            contentAlignment = Alignment.Center,
                        ) {
                            ConcatIcon(ConcatIcons.Plus, tint = ConcatColors.onAccent, size = 24.dp, label = tip)
                        }
                    }
                    PanelSlot(visible = panel != null, modifier = Modifier.align(Alignment.BottomCenter)) {
                        Box(Modifier.fillMaxWidth().heightIn(max = room)) {
                            val close = { panel = null }
                            when (shownPanel) {
                                Panel.Speed -> selected?.let { SpeedPanel(it, model::setSpeed, close) }
                                Panel.Volume -> selected?.let { VolumePanel(it, model::setVolume, model::toggleMute, close) }
                                Panel.Opacity -> selected?.let { OpacityPanel(it, model::setOpacity, close) }
                                Panel.Fade -> selected?.let { FadePanel(it, model::setFades, close) }
                                Panel.Crop -> selected?.let { CropPanel(it, { patch -> model.setLook(R.string.clipInspector_crop, patch) }, close) }
                                Panel.Mask -> selected?.let { MaskPanel(it, { patch -> model.setLook(R.string.mask_title, patch) }, close) }
                                Panel.Animation -> selected?.let { AnimationPanel(it, { patch -> model.setLook(R.string.phoneClipLook_animation, patch) }, close) }
                                Panel.TextNew -> TextPanel(null, { c, s, col, wt -> model.saveText(null, c, s, col, wt) }, close)
                                Panel.TextEdit -> selected?.let { clip ->
                                    TextPanel(
                                        clip,
                                        { c, s, col, wt -> model.saveText(clip.id, c, s, col, wt) },
                                        close,
                                        caption = view?.tracks?.firstOrNull { it.id == clip.trackId }?.captions != null,
                                    )
                                }
                                Panel.Effects -> PackagePanel(Shelf.Effects, catalogue, model, onMore = {
                                    catalogueAdjust = false
                                    catalogueShelf = Shelf.Effects
                                }, onClose = close)
                                Panel.Filters -> PackagePanel(Shelf.Filters, catalogue, model, onMore = {
                                    catalogueAdjust = false
                                    catalogueShelf = Shelf.Filters
                                }, onClose = close)
                                Panel.Transitions -> PackagePanel(Shelf.Transitions, catalogue, model, onMore = {
                                    catalogueAdjust = false
                                    catalogueShelf = Shelf.Transitions
                                }, onClose = close)
                                Panel.Aspect -> view?.let { v -> AspectPanel(v, { model.setAspect(it.width, it.height) }, close) }
                                Panel.Background -> BackgroundPanel(model::setBackground, close)
                                Panel.Cover -> CoverPanel(
                                    ui.cover,
                                    named = view?.cover != null,
                                    onFrame = model::setCoverFrame,
                                    onPicture = { pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                                    onReset = model::resetCover,
                                    onClose = close,
                                )
                                Panel.Stickers -> StickersPanel(ui.stickers, { card -> model.addSticker(card, stickerName(application, card)) }, close)
                                Panel.Captions -> CaptionsSheet(captions, model, preferClip = selected?.id, onDismiss = close)
                                Panel.Speech -> SpeechSheet(speech, model, onDismiss = close)
                                Panel.Voiceover -> VoiceoverSheet(voiceover, model, onDismiss = close)
                                Panel.AiDub -> AiDubSheet(aiDub, model, onDismiss = close)
                                Panel.MediaChoice -> MediaChoiceSheet(
                                    onLocal = { panel = null; addMedia() },
                                    onLink = { panel = Panel.Grab },
                                    onClose = close,
                                    // 口播类型的项目（12-26 新建时盖章）：加素材＝三选一先选路，选完进向导。
                                    onWizMode = if (WizProject.kind(application, path) == "oral") {
                                        { m -> wizMode = m; panel = Panel.Wiz }
                                    } else {
                                        null
                                    },
                                )
                                Panel.Grab -> LinkGrabSheet(grab, model, onDismiss = close)
                                Panel.WordTrim -> selected?.let { clip -> view?.let { v -> WordTrimSheet(wordTrim, model, v, clip, onDismiss = close) } }
                                Panel.SwapScene -> selected?.let { clip -> view?.let { v -> SwapSceneSheet(swapScene, model, v, clip, ui.swaps[clip.id], onDismiss = close) } }
                                Panel.Detext -> selected?.let { clip -> view?.let { v -> DetextSheet(swapScene, model, v, clip, ui.swaps[clip.id], onDismiss = close) } }
                                Panel.Oral -> selected?.let { clip -> view?.let { v -> OralSheet(oralSheet, model, v, clip, ui.swaps[clip.id]?.takeIf { it.request.mode == "oral" }, onDismiss = close) } }
                                // 项目级向导：不挑素材、不选片段，进来就是六步（12-26 人令）。
                                Panel.Wiz -> WizSheet(wizSheet, model, path, startMode = wizMode, onDismiss = close)
                                null -> Unit
                            }
                        }
                    }
                }

                // 12-26 人令：向导抽屉出来就只展示抽屉，底部那一排按钮同屏太挤（⛔两排都要）。
                if (!imeVisible && panel != Panel.Wiz) {
                    val tools = toolsFor(
                        selected = selected,
                        mainTrackId = mainTrackId,
                        panel = panel,
                        actions = ToolActions(
                            openPanel = { panel = if (panel == it) null else it },
                            addMedia = ::addMedia,
                            askMedia = ::askMedia,
                            addOverlay = { pickOverlay.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                            addAudio = { pickAudio.launch(arrayOf("audio/*")) },
                            replace = { sound ->
                                if (sound) pickReplacementSound.launch(arrayOf("audio/*"))
                                else pickReplacement.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            },
                            reversing = ui.reversing,
                            swaps = ui.swaps,
                            view = view,
                            selectMain = { model.selectAtPlayhead(mainTrackId) },
                            split = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                model.split()
                            },
                            catalogue = { shelf, adjust ->
                                catalogueAdjust = adjust
                                catalogueShelf = shelf
                            },
                            model = model,
                        ),
                    )
                    Toolbar(tools)
                }
            }
        }

        // What the editor has to say, for a moment, over the bottom of the preview.
        ui.message?.let { message ->
            LaunchedEffect(message) {
                delay(3500)
                model.dismissMessage()
            }
            Box(
                Modifier.align(Alignment.TopCenter).padding(top = Dimens.topBar + previewHeight - 52.dp).padding(horizontal = Spacing.xl)
                    .clip(RoundedCornerShape(Radii.lg)).background(ConcatColors.raised).clickable { model.dismissMessage() }
                    .padding(horizontal = Spacing.lg, vertical = 10.dp),
            ) { Text(message, style = ConcatType.label, color = ConcatColors.fg, textAlign = TextAlign.Center) }
        }
    }

    catalogueShelf?.let { shelf ->
        CatalogueSheet(shelf, catalogue, model, catalogueAdjust, onDismiss = { catalogueShelf = null })
    }
    if (exporting) ExportSheet(model, onDismiss = { exporting = false })
    if (renaming && view != null) {
        RenameDialog(view.name, onDismiss = { renaming = false }) {
            model.rename(it)
            renaming = false
        }
    }
}

/** Where a tool's panel slides up from the toolbar, and back down. */
@Composable
private fun PanelSlot(visible: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(Motion.tweenMedium()) { it } + fadeIn(Motion.tweenShort()),
        exit = slideOutVertically(Motion.tweenShort()) { it } + fadeOut(Motion.tweenShort()),
    ) { content() }
}

private fun resolutionLabel(view: ProjectView): String = when (minOf(view.width, view.height)) {
    in 2000..Int.MAX_VALUE -> "4K"
    in 1300..1999 -> "2K"
    in 1000..1299 -> "1080P"
    in 700..999 -> "720P"
    else -> "${minOf(view.width, view.height)}P"
}

@Composable
private fun TopBar(
    name: String,
    resolution: String,
    canExport: Boolean,
    /** A generated clip just went onto the timeline: 撤销 is offered while nothing else moved. */
    swapped: Boolean,
    onUndoSwap: () -> Unit,
    onClose: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(Dimens.topBar).padding(horizontal = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(ConcatIcons.Close, stringResource(R.string.phoneEditor_saveAndClose), onClose)
        Box(Modifier.weight(1f).fillMaxHeight().clickable(onClickLabel = stringResource(R.string.phoneCommon_rename), onClick = onRename), contentAlignment = Alignment.Center) {
            Text(name, style = ConcatType.heading, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = Spacing.sm))
        }
        if (resolution.isNotEmpty()) {
            Box(
                Modifier.height(28.dp).clip(RoundedCornerShape(Radii.sm)).border(1.dp, ConcatColors.lineStrong, RoundedCornerShape(Radii.sm))
                    .clickable(onClickLabel = stringResource(R.string.phoneEditor_exportSettings), onClick = onExport).padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(resolution, style = ConcatType.badge.copy(fontSize = 11.sp), color = ConcatColors.fg)
                    ConcatIcon(ConcatIcons.ChevronDown, tint = ConcatColors.fgMuted, size = 14.dp)
                }
            }
        }
        if (swapped) {
            // A 顶栏 chip rather than a toast that vanishes: the way back is offered as long as
            // it is still the way back (any other edit takes it away, see EditorViewModel.change).
            Box(
                Modifier.height(28.dp).clip(RoundedCornerShape(Radii.sm)).background(ConcatColors.accentSoft)
                    .clickable(onClickLabel = stringResource(R.string.swap_replaced), onClick = onUndoSwap).padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ConcatIcon(ConcatIcons.Check, tint = ConcatColors.accent, size = 14.dp)
                    Text(stringResource(R.string.swap_swappedChip), style = ConcatType.badge.copy(fontSize = 11.sp), color = ConcatColors.fg)
                }
            }
        }
        Spacer(Modifier.width(Spacing.sm))
        AccentButton(stringResource(R.string.common_export), onExport, enabled = canExport, height = 32.dp, modifier = Modifier.padding(end = Spacing.xs))
    }
}

@Composable
private fun Transport(
    position: Double,
    duration: Double,
    playing: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    keyframe: Boolean?,
    fullscreen: Boolean,
    onPlay: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onKeyframe: () -> Unit,
    onFullscreen: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(Dimens.transport).padding(horizontal = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = ConcatColors.fg)) { append(shortTimecode(position)) }
                withStyle(SpanStyle(color = ConcatColors.fgDim)) { append(" / " + shortTimecode(duration)) }
            },
            style = ConcatType.timecode,
            modifier = Modifier.weight(1f),
        )
        IconAction(if (playing) ConcatIcons.Pause else ConcatIcons.Play, stringResource(if (playing) R.string.previewPane_pause else R.string.previewPane_play), onPlay, enabled = duration > 0, size = 24.dp, box = 44.dp)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (keyframe != null) {
                IconAction(
                    if (keyframe) ConcatIcons.KeyframeFilled else ConcatIcons.Keyframe,
                    stringResource(R.string.phoneEditor_keyframe),
                    onKeyframe,
                    tint = if (keyframe) ConcatColors.accent else ConcatColors.fg,
                    size = 18.dp,
                    box = 36.dp,
                )
            }
            IconAction(ConcatIcons.Undo, stringResource(R.string.studio_undo), onUndo, enabled = canUndo, size = 20.dp, box = 36.dp)
            IconAction(ConcatIcons.Redo, stringResource(R.string.studio_redo), onRedo, enabled = canRedo, size = 20.dp, box = 36.dp)
            IconAction(ConcatIcons.Maximize, stringResource(if (fullscreen) R.string.phoneEditor_leaveFullScreen else R.string.phoneEditor_fullScreen), onFullscreen, size = 18.dp, box = 36.dp,
                tint = if (fullscreen) ConcatColors.accent else ConcatColors.fg)
        }
    }
}

/**
 * 固定一排（12-22 人令）：进时间轴永远同一排 10 枚，不随选片段换排、⛔返回箭头。
 * submenu 非空的枚（配音 / 更多）点开＝二级浮层，浮层向上长。
 */
@Composable
private fun Toolbar(tools: List<Tool>) {
    Box(Modifier.fillMaxWidth().height(Dimens.toolbar).background(ConcatColors.launchPanel)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(ConcatColors.line))
        Row(
            Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(horizontal = Spacing.xs, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (tool in tools) {
                if (tool.submenu.isNotEmpty()) {
                    var expanded by remember(tool.label) { mutableStateOf(false) }
                    Box {
                        ToolButton(tool.icon, tool.label, { expanded = !expanded }, active = tool.active || expanded, enabled = tool.enabled)
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            modifier = Modifier.widthIn(max = 320.dp),
                            containerColor = ConcatColors.raised,
                        ) {
                            for (sub in tool.submenu) {
                                DropdownMenuItem(
                                    text = { Text(sub.label, style = ConcatType.label, color = ConcatColors.fg) },
                                    leadingIcon = { ConcatIcon(sub.icon, size = 20.dp, tint = ConcatColors.fgMuted) },
                                    onClick = { expanded = false; sub.onClick() },
                                )
                            }
                        }
                    }
                } else {
                    ToolButton(tool.icon, tool.label, tool.onClick, active = tool.active, enabled = tool.enabled)
                }
            }
        }
    }
}

private class ToolActions(
    val openPanel: (Panel) -> Unit,
    val addMedia: () -> Unit,
    /** The 媒体 tool: the choice of where the material comes from, not the picker itself. */
    val askMedia: () -> Unit,
    val addOverlay: () -> Unit,
    val addAudio: () -> Unit,
    /** A file picked to stand in for the selected clip's: a sound file when true. */
    val replace: (Boolean) -> Unit,
    /** The clip a reverse is being written for, and how far it is. */
    val reversing: Pair<String, Float>?,
    /** The clips whose 换人换背景 shot is in flight, by clip: the tool says so on its label. */
    val swaps: Map<String, SwapJob>,
    /** The project as it stands: which files are a template's slots. */
    val view: ProjectView?,
    val selectMain: () -> Unit,
    val split: () -> Unit,
    val catalogue: (Shelf, Boolean) -> Unit,
    val model: EditorViewModel,
)

/**
 * 固定一排 10 枚（12-22 人令，v3 原型拍板）：AI换人 · AI重拍 · 按词裁剪 · 分割 · 配音 ·
 * 去字幕 · 加素材 · 文字 · 特效 · 更多。一级不随选片段变化；条件不满足点击＝预览上一句轻提示
 * （⛔弹框、⛔禁用变灰）。原来「选片段才露出」的普通件全部收进「更多」二级，功能零倒退。
 * 三把平台枪（换人/重拍/去字幕）名字永远不变，状态只做后缀（12-20 夜人令那把尺照守）。
 */
@Composable
private fun toolsFor(selected: Clip?, mainTrackId: String?, panel: Panel?, actions: ToolActions): List<Tool> {
    val a = actions
    val m = a.model
    fun open(which: Panel) = { a.openPanel(which) }
    val hintClip = stringResource(R.string.editor_needClip)
    val hintVideo = stringResource(R.string.editor_needVideoClip)
    val hintSound = stringResource(R.string.editor_needSoundClip)
    val isVideo = selected?.kind == ClipKind.Video
    val isAudio = selected?.kind == ClipKind.Audio
    val isText = selected?.kind == ClipKind.Text
    val isTrans = selected?.kind == ClipKind.Transition
    val picture = selected != null && (isVideo || selected.kind == ClipKind.Image)
    val sound = selected != null && (isVideo || isAudio)
    val moved = selected != null &&
        (selected.scale != 1.0 || selected.offsetX != 0.0 || selected.offsetY != 0.0 || selected.rotation != 0.0)
    // 每一枚的点击都先过片段条件闸：不满足只说人话，动作不落地（转场条不是片段意义上的"画面"）。
    fun guard(needs: Needs, then: () -> Unit): () -> Unit = {
        when {
            needs == Needs.None -> then()
            selected == null || isTrans -> m.hint(hintClip)
            needs == Needs.Video && !isVideo -> m.hint(hintVideo)
            needs == Needs.Sound && !sound -> m.hint(hintSound)
            else -> then()
        }
    }
    // 三把平台枪的后缀：只有选中视频格时才算（没选/选错时名字干干净净，不挂状态）。
    val swapName = stringResource(R.string.swap_title)
    val swapNote = if (isVideo) m.swapNote(selected!!.id) else null
    val oralName = stringResource(R.string.oral_title)
    val oralNote = if (isVideo) m.swapNote(selected.id, "oral") else null
    val detextName = stringResource(R.string.detext_title)
    val detextNote = if (isVideo) m.swapNote(selected.id, "detext") else null
    val speechItems = listOf(
        Tool(ConcatIcons.Sparkle, stringResource(R.string.aiDub_title), active = panel == Panel.AiDub, onClick = open(Panel.AiDub)),
        Tool(ConcatIcons.Mic, stringResource(R.string.editor_recOwn), active = panel == Panel.Voiceover, onClick = open(Panel.Voiceover)),
        Tool(ConcatIcons.Import, stringResource(R.string.editor_pickDry), onClick = a.addAudio),
    )
    val moreItems = buildList {
        if (selected != null) {
            add(Tool(ConcatIcons.Copy, stringResource(R.string.studio_duplicate), onClick = m::duplicate))
            add(Tool(ConcatIcons.Trash, stringResource(R.string.common_delete), onClick = m::delete))
            if (isTrans) {
                add(Tool(ConcatIcons.Transition, stringResource(R.string.phoneEditor_change), active = panel == Panel.Transitions, onClick = open(Panel.Transitions)))
            } else {
                if (isText) add(Tool(ConcatIcons.TextMark, stringResource(R.string.titleBar_edit), active = panel == Panel.TextEdit, onClick = open(Panel.TextEdit)))
                if (!isText) add(Tool(ConcatIcons.SpeedConstant, stringResource(R.string.common_speed), active = panel == Panel.Speed, onClick = open(Panel.Speed)))
                if (sound) add(Tool(ConcatIcons.Volume, stringResource(R.string.phoneCommon_volume), active = panel == Panel.Volume, onClick = open(Panel.Volume)))
                if (sound) add(Tool(ConcatIcons.Curves, stringResource(R.string.motion_fade), active = panel == Panel.Fade, onClick = open(Panel.Fade)))
                if (!isAudio) add(Tool(ConcatIcons.Filter, stringResource(R.string.mediaPane_filters), active = panel == Panel.Filters, onClick = open(Panel.Filters)))
                if (!isAudio) add(Tool(ConcatIcons.Eye, stringResource(R.string.common_opacity), active = panel == Panel.Opacity, onClick = open(Panel.Opacity)))
                if (picture) add(Tool(ConcatIcons.FlipH, stringResource(R.string.motion_flip), active = selected.flipH, onClick = m::flip))
                if (selected.placeable) add(Tool(ConcatIcons.Wand, stringResource(R.string.phoneClipLook_animation), active = panel == Panel.Animation, onClick = open(Panel.Animation)))
                if (picture) add(Tool(ConcatIcons.Frame, stringResource(R.string.clipInspector_crop), active = panel == Panel.Crop, onClick = open(Panel.Crop)))
                if (picture) add(Tool(ConcatIcons.MaskCircle, stringResource(R.string.mask_title), active = panel == Panel.Mask, onClick = open(Panel.Mask)))
                if (picture) add(Tool(ConcatIcons.Pause, stringResource(R.string.timelinePane_freeze), onClick = m::freeze))
                if (sound && !isText) {
                    val running = a.reversing
                    when {
                        running?.first == selected.id ->
                            add(Tool(ConcatIcons.Reverse, stringResource(R.string.phoneEditor_reversing, (running.second * 100).toInt()), active = true, onClick = m::cancelReverse))
                        else -> add(Tool(ConcatIcons.Reverse, stringResource(R.string.common_reverse), enabled = running == null, onClick = m::reverse))
                    }
                }
                if (picture || isAudio) add(Tool(ConcatIcons.Import, stringResource(R.string.export_replace)) { a.replace(isAudio) })
                if (picture || isAudio) {
                    val slot = a.view?.media?.firstOrNull { it.id == selected.mediaId }?.placeholder == true
                    add(Tool(ConcatIcons.Slot, stringResource(R.string.phoneTemplates_slot), active = slot, onClick = m::toggleSlot))
                }
                if (isVideo) add(Tool(if (selected.muted) ConcatIcons.VolumeOff else ConcatIcons.Volume, stringResource(if (selected.muted) R.string.phoneEditor_unmute else R.string.studio_mute), onClick = m::toggleMute))
                if (selected.placeable) add(Tool(ConcatIcons.Reset, stringResource(R.string.phoneCommon_reset), enabled = moved, onClick = m::resetTransform))
                if (selected.kind.hasSound) add(Tool(ConcatIcons.Rows, stringResource(R.string.captions_captions), active = panel == Panel.Captions, onClick = open(Panel.Captions)))
            }
        }
        // 项目级常件：原来散在没选片段那一排的，全在这（选着片段时一样点得到）。
        if (selected == null || isTrans) {
            add(Tool(ConcatIcons.Razor, stringResource(R.string.editor_frame), onClick = a.selectMain))
            add(Tool(ConcatIcons.Sliders, stringResource(R.string.common_adjust)) {
                if (selected == null) a.selectMain()
                a.catalogue(if (isTrans) Shelf.Transitions else Shelf.Effects, true)
            })
            add(Tool(ConcatIcons.Rows, stringResource(R.string.captions_captions), active = panel == Panel.Captions, onClick = open(Panel.Captions)))
            add(Tool(ConcatIcons.Filter, stringResource(R.string.mediaPane_filters), active = panel == Panel.Filters, onClick = open(Panel.Filters)))
        }
        add(Tool(ConcatIcons.Sticker, stringResource(R.string.mediaPane_stickers), active = panel == Panel.Stickers, onClick = open(Panel.Stickers)))
        add(Tool(ConcatIcons.Image, stringResource(R.string.phoneEditor_overlay), onClick = a.addOverlay))
        add(Tool(ConcatIcons.Waveform, stringResource(R.string.speech_textToSpeech), active = panel == Panel.Speech, onClick = open(Panel.Speech)))
        add(Tool(ConcatIcons.Transition, stringResource(R.string.mediaPane_transitions), active = panel == Panel.Transitions, onClick = open(Panel.Transitions)))
        add(Tool(ConcatIcons.Fit, stringResource(R.string.phoneEditor_aspect), active = panel == Panel.Aspect, onClick = open(Panel.Aspect)))
        add(Tool(ConcatIcons.Slot, stringResource(R.string.clipInspector_background), active = panel == Panel.Background, onClick = open(Panel.Background)))
    }
    return listOf(
        Tool(ConcatIcons.Wand, if (swapNote == null) swapName else "$swapName · $swapNote",
            active = panel == Panel.SwapScene, onClick = guard(Needs.Video, open(Panel.SwapScene))),
        Tool(ConcatIcons.Mic, if (oralNote == null) oralName else "$oralName · $oralNote",
            active = panel == Panel.Oral, onClick = guard(Needs.Video, open(Panel.Oral))),
        Tool(ConcatIcons.TrimFollow, stringResource(R.string.wordTrim_title),
            active = panel == Panel.WordTrim, onClick = guard(Needs.Sound, open(Panel.WordTrim))),
        Tool(ConcatIcons.Split, stringResource(R.string.phoneEditor_split), onClick = guard(Needs.Clip, a.split)),
        Tool(ConcatIcons.Music, stringResource(R.string.editor_dub),
            active = panel == Panel.AiDub || panel == Panel.Voiceover, submenu = speechItems) {},
        Tool(ConcatIcons.EyeOff, if (detextNote == null) detextName else "$detextName · $detextNote",
            active = panel == Panel.Detext, onClick = guard(Needs.Video, open(Panel.Detext))),
        Tool(ConcatIcons.Import, stringResource(R.string.editor_addMedia),
            active = panel == Panel.MediaChoice || panel == Panel.Grab, onClick = a.askMedia),
        Tool(ConcatIcons.TextMark, stringResource(R.string.editor_word),
            active = panel == Panel.TextNew, onClick = open(Panel.TextNew)),
        Tool(ConcatIcons.Sparkle, stringResource(R.string.editor_fx), active = panel == Panel.Effects) {
            if (selected == null) a.selectMain()
            a.openPanel(Panel.Effects)
        },
        Tool(ConcatIcons.More, stringResource(R.string.editor_more), submenu = moreItems) {},
    )
}

/** A title's words edited where they sit: the keyboard up, the words over a dimmed frame. */
@Composable
private fun InlineTextEditor(clip: Clip, frameWidth: Dp, frameHeight: Dp, onDone: (String) -> Unit) {
    var content by remember(clip.id) { mutableStateOf(clip.text?.optString("content") ?: clip.name) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(clip.id) { focus.requestFocus() }
    val colour = colourOf(clip.text?.optString("color", "#ffffff") ?: "#ffffff")
    val size = ((clip.text?.optDouble("fontSize", 0.07) ?: 0.07) * frameHeight.value * clip.scale).coerceIn(14.0, 40.0)
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f))
            .clickable(remember { MutableInteractionSource() }, indication = null) { onDone(content) },
    ) {
        BasicTextField(
            value = content,
            onValueChange = { content = it },
            textStyle = ConcatType.title.copy(color = colour, fontSize = size.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
            cursorBrush = SolidColor(ConcatColors.accent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            // Where the title sits on the frame, upright, so the words are edited in place.
            modifier = Modifier.align(Alignment.Center)
                .offset(x = frameWidth * clip.offsetX.toFloat(), y = frameHeight * clip.offsetY.toFloat())
                .fillMaxWidth().padding(horizontal = Spacing.lg).focusRequester(focus),
        )
        Box(
            Modifier.align(Alignment.TopEnd).padding(Spacing.sm).size(34.dp).clip(CircleShape).background(ConcatColors.accent)
                .clickable(onClickLabel = stringResource(R.string.phoneCommon_done)) { onDone(content) },
            contentAlignment = Alignment.Center,
        ) { ConcatIcon(ConcatIcons.Check, tint = ConcatColors.onAccent, size = 20.dp, label = stringResource(R.string.phoneCommon_done)) }
    }
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ConcatColors.launchRaised,
        title = { Text(stringResource(R.string.phoneProjects_renameProject), style = ConcatType.title) },
        text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onRename(name) }, enabled = name.isNotBlank()) { Text(stringResource(R.string.phoneCommon_rename)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

/**
 * Said over the preview once it draws the slower way: this phone's graphics
 * failed under it, so playback may stutter. Exports are not affected.
 */
@Composable
private fun SlowerPreviewNote(modifier: Modifier) {
    Text(
        stringResource(R.string.phoneEditor_slowerPreview),
        modifier = modifier
            .padding(6.dp)
            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        style = ConcatType.caption,
        color = ConcatColors.fgMuted,
    )
}

/** The engine's picture: a SurfaceView it draws on, attached and detached with the surface's life. */
@Composable
private fun PreviewSurface(model: EditorViewModel, modifier: Modifier) {
    // Before Android 12 a SurfaceView makes its hole in the window by
    // clearing the whole clip it is drawn under, and Compose does not clip a
    // view to its own bounds: the hole took in the top bar, which then took
    // taps while showing nothing (#924). Clipped, the hole is the preview's.
    AndroidExternalSurface(modifier = modifier.clipToBounds()) {
        onSurface { surface, width, height ->
            model.surfaceChanged(surface, width, height)
            surface.onChanged { w, h -> model.surfaceChanged(this, w, h) }
            surface.onDestroyed { model.surfaceDestroyed() }
        }
    }
}
