package com.xnotes.ui

import com.xnotes.ui.glass.glassHere
import com.xnotes.ui.glass.drawGlassBead
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.R
import com.xnotes.core.model.Rgba
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolbarItem
import com.xnotes.platform.ImageDecoder
import com.xnotes.settings.ToolbarPosition
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ToolbarSubRow { NONE, PEN, HIGHLIGHTER, MORE_TOOLS }

internal val PEN_TOOLS = listOf(Tool.PEN, Tool.DASHED, Tool.CALLIGRAPHY, Tool.SPEED, Tool.TAPER)

@Composable
internal fun strokeToolIcons(): Map<Tool, ImageVector> = mapOf(
    Tool.PEN to ImageVector.vectorResource(R.drawable.ic_stroke_regular),
    Tool.DASHED to ImageVector.vectorResource(R.drawable.ic_stroke_dashed),
    Tool.CALLIGRAPHY to ImageVector.vectorResource(R.drawable.ic_stroke_calligraphy),
    Tool.SPEED to ImageVector.vectorResource(R.drawable.ic_stroke_speed),
    Tool.TAPER to ImageVector.vectorResource(R.drawable.ic_stroke_taper),
    Tool.HIGHLIGHTER to ImageVector.vectorResource(R.drawable.ic_stroke_highlighter),
)

@Composable
fun Toolbar(
    editor: Editor,
    fullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onOpenBackstage: () -> Unit,
    onInsertImage: () -> Unit,
    onAddStickers: () -> Unit,
    onClosePane: (() -> Unit)? = null,
    onImportTemplate: () -> Unit = {},
    onInsertAudio: () -> Unit = {},
    onRecordAudio: () -> Unit = {},
    onTakePhoto: () -> Unit = {},
    onOpenFile: (String) -> Unit = {},
    inSplit: Boolean = false,
    isSameFileSplit: Boolean = false,
    onOpenSameFileSplit: () -> Unit = {},
    onOpenSecondFile: (String) -> Unit = {},
    onSwapSplitPanes: () -> Unit = {},
    onCloseSecondPane: () -> Unit = {},
    onExportMarkdown: () -> Unit = {},
    onExportPdf: (() -> Unit)? = null,
    onAiStudy: () -> Unit = {},
    onMcqExam: () -> Unit = {},
    onAiVisualMargin: () -> Unit = {},
) {
    // The five stroke tools use the designed vector drawables (res/drawable/ic_stroke_*),
    // tinted at the call site like every other icon; the rest use the built-in line set.
    val toolIcons: Map<Tool, ImageVector> = mapOf(
        Tool.PEN to ImageVector.vectorResource(R.drawable.ic_stroke_regular),
        Tool.DASHED to ImageVector.vectorResource(R.drawable.ic_stroke_dashed),
        Tool.CALLIGRAPHY to ImageVector.vectorResource(R.drawable.ic_stroke_calligraphy),
        Tool.SPEED to ImageVector.vectorResource(R.drawable.ic_stroke_speed),
        Tool.TAPER to ImageVector.vectorResource(R.drawable.ic_stroke_taper),
        Tool.HIGHLIGHTER to ImageVector.vectorResource(R.drawable.ic_stroke_highlighter),
        Tool.ERASER to XnotesIcons.eraser,
        Tool.PAN to XnotesIcons.pan,
        Tool.SELECT to XnotesIcons.select,
        Tool.LASSO to XnotesIcons.lasso,
        Tool.SCREENSHOT to XnotesIcons.scissors,
        Tool.SHAPE to XnotesIcons.shape,
        Tool.TEXT to XnotesIcons.text,
        Tool.TEXT_BOX to XnotesIcons.textBox,
        Tool.MARKUP to XnotesIcons.markup,
        Tool.TAPE to XnotesIcons.tape,
        Tool.INSERT_SPACE to XnotesIcons.insertSpace,
    )
    var configForTool by remember { mutableStateOf<Tool?>(null) }
    var switcherIndex by remember { mutableStateOf<Int?>(null) }
    var subRow by remember { mutableStateOf(ToolbarSubRow.NONE) }
    var lastWriteTool by remember { mutableStateOf(Tool.PEN) }
    var lastPenTool by remember { mutableStateOf(Tool.PEN) }
    val penTools = PEN_TOOLS
    val activePenTool = if (editor.tool in penTools) editor.tool else lastPenTool
    val writeLocked = editor.tool == Tool.PAN

    LaunchedEffect(editor.tool) {
        if (editor.tool != Tool.PAN) lastWriteTool = editor.tool
        if (editor.tool in penTools) lastPenTool = editor.tool
    }

    // Auto-hide Pen / Highlighter sub-row and tool popups once the user starts writing on the canvas.
    var lastPressSeq by remember { mutableStateOf(editor.canvasPressSeq) }
    LaunchedEffect(editor.canvasPressSeq) {
        if (editor.canvasPressSeq != lastPressSeq) {
            lastPressSeq = editor.canvasPressSeq
            configForTool = null
            if (subRow == ToolbarSubRow.PEN || subRow == ToolbarSubRow.HIGHLIGHTER) {
                subRow = ToolbarSubRow.NONE
                switcherIndex = null
            }
        }
    }

    val look = LocalToolbarLook.current
    val mainBar: @Composable () -> Unit = {
        // Sidebar + Side-by-Side pinned at far left (always 1-tap away even when collapsed); close-pane pinned at far right.
        ToolbarFrame(
            leading = {
                BarEndGap()
                ToolbarIcon(
                    icon = XnotesIcons.sidebar,
                    contentDescription = stringResource(R.string.side_panel),
                    active = editor.sidebarVisible,
                    shortcut = Keys.SIDEBAR,
                ) {
                    configForTool = null
                    switcherIndex = null
                    editor.toggleSidebar()
                }
                SplitViewToolbarButton(
                    editor = editor,
                    inSplit = inSplit,
                    isSameFileSplit = isSameFileSplit,
                    onOpenSameFile = onOpenSameFileSplit,
                    onOpenSecondFile = onOpenSecondFile,
                    onSwapPanes = onSwapSplitPanes,
                    onCloseSecondPane = onCloseSecondPane,
                    onOpenMenu = {
                        configForTool = null
                        switcherIndex = null
                    },
                )
                Rule()
            },
            trailing = {
                onClosePane?.let {
                    ClosePaneButton(it)
                    BarEndGap()
                }
            },
        ) {
            // Minimal, calm NoteWise-style top bar:
            // Back, Files | Pen, Highlighter, Eraser | Undo, Redo | Write Lock, Theme, Expand
            ToolbarIcon(XnotesIcons.prev, stringResource(R.string.toolbar_home)) { onOpenBackstage() }
            QuickFileSwitcherButton(editor, onOpenFile)
            Separator()
            ToolbarIcon(
                icon = toolIcons[activePenTool] ?: XnotesIcons.edit,
                contentDescription = stringResource(activePenTool.labelRes),
                active = editor.tool in penTools,
                shortcut = PAGED_TOOL_KEYS[activePenTool],
            ) {
                configForTool = null
                switcherIndex = null
                if (editor.tool in penTools) {
                    subRow = if (subRow == ToolbarSubRow.PEN) ToolbarSubRow.NONE else ToolbarSubRow.PEN
                } else {
                    editor.selectTool(activePenTool)
                    subRow = ToolbarSubRow.PEN
                }
            }
            ToolbarIcon(
                icon = toolIcons[Tool.HIGHLIGHTER] ?: XnotesIcons.highlight,
                contentDescription = stringResource(Tool.HIGHLIGHTER.labelRes),
                active = editor.tool == Tool.HIGHLIGHTER,
                shortcut = PAGED_TOOL_KEYS[Tool.HIGHLIGHTER],
            ) {
                configForTool = null
                switcherIndex = null
                if (editor.tool == Tool.HIGHLIGHTER) {
                    subRow = if (subRow == ToolbarSubRow.HIGHLIGHTER) ToolbarSubRow.NONE else ToolbarSubRow.HIGHLIGHTER
                } else {
                    editor.selectTool(Tool.HIGHLIGHTER)
                    subRow = ToolbarSubRow.HIGHLIGHTER
                }
            }
            Box {
                ToolbarIcon(
                    icon = toolIcons[Tool.ERASER] ?: XnotesIcons.eraser,
                    contentDescription = stringResource(Tool.ERASER.labelRes),
                    active = editor.tool == Tool.ERASER,
                    hint = if (editor.tool == Tool.ERASER) stringResource(R.string.tip_tap_for_settings) else null,
                    shortcut = PAGED_TOOL_KEYS[Tool.ERASER],
                ) {
                    subRow = ToolbarSubRow.NONE
                    switcherIndex = null
                    if (editor.tool == Tool.ERASER) {
                        configForTool = if (configForTool == Tool.ERASER) null else Tool.ERASER
                    } else {
                        editor.selectTool(Tool.ERASER)
                        configForTool = null
                    }
                }
                if (configForTool == Tool.ERASER) {
                    EraserConfigPopup(editor) { configForTool = null }
                }
            }
            Separator()
            ToolbarIcon(XnotesIcons.undo, stringResource(R.string.undo), enabled = editor.canUndo, shortcut = Keys.UNDO) { editor.undo() }
            ToolbarIcon(XnotesIcons.redo, stringResource(R.string.redo), enabled = editor.canRedo, shortcut = Keys.REDO) { editor.redo() }
            Separator()
            ToolbarIcon(
                icon = if (writeLocked) XnotesIcons.lock else XnotesIcons.unlock,
                contentDescription = stringResource(if (writeLocked) R.string.write_lock_on else R.string.write_lock_off),
                active = writeLocked,
            ) {
                configForTool = null
                switcherIndex = null
                subRow = ToolbarSubRow.NONE
                if (writeLocked) {
                    editor.selectTool(lastWriteTool)
                } else {
                    editor.selectTool(Tool.PAN)
                }
            }
            ThemeToggleToolbarIcon(isDark = editor.palette.isDark) { editor.toggleLightDarkMode() }
            ToolbarIcon(
                icon = if (subRow == ToolbarSubRow.MORE_TOOLS) XnotesIcons.chevronUp else XnotesIcons.chevronDown,
                contentDescription = stringResource(if (subRow == ToolbarSubRow.MORE_TOOLS) R.string.collapse_toolbar else R.string.expand_toolbar),
                active = subRow == ToolbarSubRow.MORE_TOOLS,
            ) {
                configForTool = null
                switcherIndex = null
                subRow = if (subRow == ToolbarSubRow.MORE_TOOLS) ToolbarSubRow.NONE else ToolbarSubRow.MORE_TOOLS
            }
        }
    }

    val isVerticalSubBar = look.position == ToolbarPosition.LEFT || look.position == ToolbarPosition.RIGHT
    val subBar: @Composable () -> Unit = {
        AnimatedVisibility(
            visible = subRow != ToolbarSubRow.NONE,
            enter = (if (isVerticalSubBar) expandHorizontally(tween(170)) else expandVertically(tween(170))) + fadeIn(tween(150)),
            exit = (if (isVerticalSubBar) shrinkHorizontally(tween(150)) else shrinkVertically(tween(150))) + fadeOut(tween(120)),
        ) {
            ToolbarSubRowPill(position = look.position) {
                when (subRow) {
                    ToolbarSubRow.PEN -> PenSubRowContent(
                        host = editor,
                        drag = editor,
                        activeTool = editor.tool,
                        activePenTool = activePenTool,
                        toolIcons = toolIcons,
                        toolbarColors = editor.toolbarColors,
                        toolbarColorCount = editor.toolbarColorCount,
                        activeColorIndex = editor.activeColorIndex,
                        onSelectTool = { editor.selectTool(it) },
                        onPickColor = { editor.pickColor(it) },
                        switcherIndex = switcherIndex,
                        setSwitcherIndex = { switcherIndex = it },
                        configForTool = configForTool,
                        setConfigForTool = { configForTool = it },
                    )

                    ToolbarSubRow.HIGHLIGHTER -> HighlighterSubRowContent(
                        host = editor,
                        drag = editor,
                        toolbarColors = editor.toolbarColors,
                        toolbarColorCount = editor.toolbarColorCount,
                        activeColorIndex = editor.activeColorIndex,
                        onSelectTool = { editor.selectTool(it) },
                        onPickColor = { editor.pickColor(it) },
                        switcherIndex = switcherIndex,
                        setSwitcherIndex = { switcherIndex = it },
                        configForTool = configForTool,
                        setConfigForTool = { configForTool = it },
                    )

                    ToolbarSubRow.MORE_TOOLS -> {
                        val extraTools = listOf(
                            Tool.SELECT, Tool.LASSO, Tool.SHAPE, Tool.TEXT, Tool.TEXT_BOX,
                            Tool.MARKUP, Tool.TAPE, Tool.INSERT_SPACE, Tool.SCREENSHOT,
                        )
                        extraTools.forEach { t ->
                            if (t == Tool.MARKUP && !editor.hasPdf) return@forEach
                            ToolButton(editor, t, toolIcons[t], configForTool) { configForTool = it }
                        }
                        Separator()
                        ToolbarIcon(XnotesIcons.magicWand, stringResource(R.string.tool_wand), active = editor.wandEnabled) { editor.toggleWand() }
                        ToolbarIcon(XnotesIcons.ruler, stringResource(R.string.tool_ruler), active = editor.rulerVisible) { editor.toggleRuler() }
                        NoteInsertMenu(editor, onInsertImage, onTakePhoto, onAddStickers, onInsertAudio, onRecordAudio)
                        Separator()
                        ToolbarIcon(XnotesIcons.search, stringResource(R.string.search), active = editor.searchOpen, shortcut = Keys.SEARCH) { editor.toggleSearch() }
                        ToolbarIcon(XnotesIcons.sparkles, stringResource(R.string.study_action)) { onAiStudy() }
                        ToolbarIcon(XnotesIcons.mcqExam, stringResource(R.string.mcq_exam_action)) { onMcqExam() }
                        if (!editor.readOnly) {
                            ToolbarIcon(XnotesIcons.visualMargin, stringResource(R.string.margin_action)) { onAiVisualMargin() }
                        }
                        ToolbarIcon(XnotesIcons.exportDoc, stringResource(R.string.md_export_action)) { onExportMarkdown() }
                        NoteSettingsButton(
                            editor,
                            fullscreen,
                            onToggleFullscreen,
                            onImportTemplate,
                            onExportMarkdown = onExportMarkdown,
                            onExportPdf = onExportPdf,
                            onAiStudy = onAiStudy,
                            onAiVisualMargin = if (!editor.readOnly) onAiVisualMargin else null,
                        )
                    }

                    ToolbarSubRow.NONE -> Unit
                }
            }
        }
    }

    ToolbarWithSubRowLayout(position = look.position, mainBar = mainBar, subBar = subBar)
}

/** Arranges the primary toolbar and its expandable sub-row according to [position]. */
@Composable
internal fun ToolbarWithSubRowLayout(
    position: ToolbarPosition,
    mainBar: @Composable () -> Unit,
    subBar: @Composable () -> Unit,
) {
    when (position) {
        ToolbarPosition.BOTTOM -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
            subBar()
            mainBar()
        }
        ToolbarPosition.LEFT -> Row(verticalAlignment = Alignment.CenterVertically) {
            mainBar()
            subBar()
        }
        ToolbarPosition.RIGHT -> Row(verticalAlignment = Alignment.CenterVertically) {
            subBar()
            mainBar()
        }
        ToolbarPosition.TOP -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
            mainBar()
            subBar()
        }
    }
}

/** Shared Pen sub-row: pen styles, quick width presets, color swatches, and detailed sliders popup. */
@Composable
internal fun PenSubRowContent(
    host: ToolPopupHost,
    drag: ColorDropHost,
    activeTool: Tool,
    activePenTool: Tool,
    toolIcons: Map<Tool, ImageVector>,
    toolbarColors: List<Rgba>,
    toolbarColorCount: Int,
    activeColorIndex: Int,
    onSelectTool: (Tool) -> Unit,
    onPickColor: (Int) -> Unit,
    switcherIndex: Int?,
    setSwitcherIndex: (Int?) -> Unit,
    configForTool: Tool?,
    setConfigForTool: (Tool?) -> Unit,
) {
    val currentConfig = host.toolConfig(activePenTool)
    val penWidths = remember { listOf(2.0, 3.0, 5.0, 8.0, 12.0) }
    PEN_TOOLS.forEach { t ->
        val icon = toolIcons[t] ?: return@forEach
        ToolbarIcon(
            icon = icon,
            contentDescription = stringResource(t.labelRes),
            active = activeTool == t,
        ) { onSelectTool(t) }
    }
    Separator()
    penWidths.forEach { w ->
        WidthDotButton(
            width = w,
            selected = abs(currentConfig.baseWidth - w) < 0.5,
            dotDp = (w.toFloat() * 1.25f + 3f).coerceIn(4f, 16f),
        ) {
            onSelectTool(activePenTool)
            host.updateToolConfig(activePenTool, host.toolConfig(activePenTool).copy(baseWidth = w))
        }
    }
    Separator()
    val swatchCount = maxOf(toolbarColorCount, 8).coerceAtMost(toolbarColors.size)
    toolbarColors.take(swatchCount).forEachIndexed { i, color ->
        Box {
            Swatch(
                color = color.toComposeColor(),
                active = i == activeColorIndex,
                drag = drag,
                ink = color,
                onClick = { if (i == activeColorIndex) setSwitcherIndex(i) else onPickColor(i) },
            )
            if (switcherIndex == i) ColorSwitcherPopup(host, i) { setSwitcherIndex(null) }
        }
    }
    Separator()
    Box {
        ToolbarIcon(
            icon = XnotesIcons.sliders,
            contentDescription = stringResource(R.string.more_tool_settings),
            active = configForTool == activePenTool,
        ) {
            setConfigForTool(if (configForTool == activePenTool) null else activePenTool)
        }
        if (configForTool == activePenTool) {
            ToolConfigPopup(host, activePenTool) { setConfigForTool(null) }
        }
    }
}

/** Shared Highlighter sub-row: straight-line toggle, quick width presets, swatches, and sliders popup. */
@Composable
internal fun HighlighterSubRowContent(
    host: ToolPopupHost,
    drag: ColorDropHost,
    toolbarColors: List<Rgba>,
    toolbarColorCount: Int,
    activeColorIndex: Int,
    onSelectTool: (Tool) -> Unit,
    onPickColor: (Int) -> Unit,
    switcherIndex: Int?,
    setSwitcherIndex: (Int?) -> Unit,
    configForTool: Tool?,
    setConfigForTool: (Tool?) -> Unit,
) {
    val hlConfig = host.toolConfig(Tool.HIGHLIGHTER)
    val hlWidths = remember { listOf(10.0, 16.0, 22.0, 30.0, 42.0) }
    ToolbarIcon(
        icon = XnotesIcons.minus,
        contentDescription = stringResource(R.string.highlighter_straight_line),
        active = hlConfig.straightLine,
    ) {
        val latest = host.toolConfig(Tool.HIGHLIGHTER)
        onSelectTool(Tool.HIGHLIGHTER)
        host.updateToolConfig(Tool.HIGHLIGHTER, latest.copy(straightLine = !latest.straightLine))
    }
    Separator()
    hlWidths.forEach { w ->
        WidthDotButton(
            width = w,
            selected = abs(hlConfig.baseWidth - w) < 2.0,
            dotDp = (w.toFloat() * 0.34f + 4f).coerceIn(6f, 18f),
        ) {
            onSelectTool(Tool.HIGHLIGHTER)
            host.updateToolConfig(Tool.HIGHLIGHTER, host.toolConfig(Tool.HIGHLIGHTER).copy(baseWidth = w))
        }
    }
    Separator()
    val swatchCount = maxOf(toolbarColorCount, 8).coerceAtMost(toolbarColors.size)
    toolbarColors.take(swatchCount).forEachIndexed { i, color ->
        Box {
            Swatch(
                color = color.toComposeColor(),
                active = i == activeColorIndex,
                drag = drag,
                ink = color,
                onClick = { if (i == activeColorIndex) setSwitcherIndex(i) else onPickColor(i) },
            )
            if (switcherIndex == i) ColorSwitcherPopup(host, i) { setSwitcherIndex(null) }
        }
    }
    Separator()
    Box {
        ToolbarIcon(
            icon = XnotesIcons.sliders,
            contentDescription = stringResource(R.string.more_tool_settings),
            active = configForTool == Tool.HIGHLIGHTER,
        ) {
            setConfigForTool(if (configForTool == Tool.HIGHLIGHTER) null else Tool.HIGHLIGHTER)
        }
        if (configForTool == Tool.HIGHLIGHTER) {
            ToolConfigPopup(host, Tool.HIGHLIGHTER) { setConfigForTool(null) }
        }
    }
}

/** Sleek NoteWise-style secondary pill rendered below (or beside) the main toolbar. */
@Composable
internal fun ToolbarSubRowPill(
    position: ToolbarPosition,
    content: @Composable () -> Unit,
) {
    val look = LocalToolbarLook.current
    val vertical = position == ToolbarPosition.LEFT || position == ToolbarPosition.RIGHT
    val subBar = barMetrics(look.size).copy(vertical = vertical)
    val tipSide = when (position) {
        ToolbarPosition.BOTTOM -> TipSide.ABOVE
        ToolbarPosition.LEFT -> TipSide.RIGHT
        ToolbarPosition.RIGHT -> TipSide.LEFT
        ToolbarPosition.TOP -> TipSide.BELOW
    }
    val pad = when (position) {
        ToolbarPosition.BOTTOM -> PaddingValues(bottom = 6.dp, start = 10.dp, end = 10.dp)
        ToolbarPosition.LEFT -> PaddingValues(start = 6.dp, top = 10.dp, bottom = 10.dp)
        ToolbarPosition.RIGHT -> PaddingValues(end = 6.dp, top = 10.dp, bottom = 10.dp)
        ToolbarPosition.TOP -> PaddingValues(top = 6.dp, start = 10.dp, end = 10.dp)
    }
    CompositionLocalProvider(
        LocalBar provides subBar,
        LocalMenuOffset provides DpOffset.Zero,
        LocalTipSide provides tipSide,
    ) {
        if (vertical) {
            Column(
                modifier = Modifier
                    .padding(pad)
                    .barPill()
                    .width(subBar.thickness)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) { content() }
        } else {
            Row(
                modifier = Modifier
                    .padding(pad)
                    .barPill()
                    .height(subBar.thickness)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) { content() }
        }
    }
}

/** Quick circular thickness preset button for the Pen / Highlighter sub-row. */
@Composable
internal fun WidthDotButton(
    width: Double,
    selected: Boolean,
    dotDp: Float,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val bar = LocalBar.current
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(bar.button)
            .clickable(interaction, indication = null, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(bar.circle)
                .clip(CircleShape)
                .background(if (selected) palette.selectionBackground.toComposeColor() else androidx.compose.ui.graphics.Color.Transparent),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(dotDp.dp)
                    .clip(CircleShape)
                    .background((if (selected) palette.selectionForeground else palette.text).toComposeColor()),
            )
        }
    }
}

/** One-tap Sun / Moon button for switching between Light and Dark modes on the toolbar. */
@Composable
internal fun ThemeToggleToolbarIcon(isDark: Boolean, onToggle: () -> Unit) {
    ToolbarIcon(
        icon = if (isDark) XnotesIcons.sun else XnotesIcons.moon,
        contentDescription = stringResource(if (isDark) R.string.switch_to_light else R.string.switch_to_dark),
        onClick = onToggle,
    )
}

/** A stroke/edit tool button: arms the tool, and re-clicking an armed config tool toggles its popup. */
@Composable
private fun ToolButton(
    editor: Editor,
    tool: Tool,
    icon: ImageVector?,
    configForTool: Tool?,
    setConfigForTool: (Tool?) -> Unit,
) {
    if (icon == null) return
    val armed = editor.tool == tool
    val configurable = tool.isStroke || tool == Tool.SHAPE || tool == Tool.ERASER || tool == Tool.SELECT || tool == Tool.TEXT || tool == Tool.TEXT_BOX || tool == Tool.MARKUP || tool == Tool.TAPE || tool == Tool.INSERT_SPACE
    Box {
        ToolbarIcon(
            icon,
            stringResource(tool.labelRes),
            active = armed,
            hint = if (armed && configurable) stringResource(R.string.tip_tap_for_settings) else null,
            shortcut = PAGED_TOOL_KEYS[tool],
        ) {
            if (armed && configurable) {
                setConfigForTool(if (configForTool == tool) null else tool)
            } else {
                editor.selectTool(tool)
                setConfigForTool(null)
            }
        }
        if (configForTool == tool) {
            when {
                tool == Tool.SHAPE -> ShapeConfigPopup(editor) { setConfigForTool(null) }
                tool == Tool.ERASER -> EraserConfigPopup(editor) { setConfigForTool(null) }
                tool == Tool.SELECT -> SelectConfigPopup(editor) { setConfigForTool(null) }
                tool == Tool.TEXT -> TextToolConfigPopup(editor) { setConfigForTool(null) }
                tool == Tool.TEXT_BOX -> TextBoxConfigPopup(editor) { setConfigForTool(null) }
                tool == Tool.MARKUP -> MarkupToolPopup(editor) { setConfigForTool(null) }
                tool == Tool.TAPE -> TapeConfigPopup(editor) { setConfigForTool(null) }
                tool == Tool.INSERT_SPACE -> InsertSpaceConfigPopup(editor) { setConfigForTool(null) }
                else -> ToolConfigPopup(editor, tool) { setConfigForTool(null) }
            }
        }
    }
}

/** The single keys that arm a tool in a note (see [Editor.handleKeyDown]). */
private val PAGED_TOOL_KEYS = mapOf(
    Tool.PEN to "P",
    Tool.CALLIGRAPHY to "C",
    Tool.HIGHLIGHTER to "H",
    Tool.ERASER to "E",
    Tool.SELECT to "V",
    Tool.LASSO to "L",
    Tool.SHAPE to "S",
    Tool.TEXT to "T",
)

/** Renames a note from its tab's menu: a small prefilled text field; the ".xnote" suffix is implicit. */
@Composable
internal fun RenameDialog(initial: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val rename = { if (text.isBlank()) onDismiss() else onConfirm(text) }
    SheetDialog(
        title = stringResource(R.string.rename_note),
        onDismiss = onDismiss,
        foot = { ConfirmButtons(stringResource(R.string.rename), onDismiss, onConfirm = rename) },
    ) {
        DialogField(text, { text = it }, autoFocus = true, onDone = rename, onEscape = onDismiss)
    }
}

private const val SELECT_FADE_MS = 150

/** One hop of the glide along the bar: where it set out from and is headed, and how far it may stretch. */
internal class GlideTrip {
    var from = 0f
    var to = 0f
    var stretch = 0f
    /** Stretch left over from a hop cut short, let go of over the new one. */
    var carry = 0f

    /** Where the circle's centre is at [t] of the way: eased in and out along a half cosine. */
    fun x(t: Float) = from + (to - from) * (1 - cos(PI * t).toFloat()) / 2

    /** How drawn out it is at [t]: in step with its speed, so it swells and settles smoothly. */
    fun drawnOut(t: Float) = stretch * sin(PI * t).toFloat() + carry * (1 + cos(PI * t).toFloat()) / 2
}

/** A mark gliding along one axis, read while drawing: how faded in, where its centre is and how drawn out. */
internal class Glide internal constructor(
    private val trip: GlideTrip,
    private val progress: Animatable<Float, *>,
    private val shown: Animatable<Float, *>,
) {
    val visible: Float get() = shown.value
    val center: Float get() = trip.x(progress.value)
    val stretch: Float get() = trip.drawnOut(progress.value)

    /** Where the mark starts along the axis, [length] long before stretching; the leading side takes most of the stretch, so the tail trails. */
    fun start(length: Float): Float {
        val ahead = if (trip.to >= trip.from) GLIDE_LEAD else 1 - GLIDE_LEAD
        return center - length / 2 - stretch * (1 - ahead)
    }
}

/**
 * Glides to [along] (px) whenever it changes, drawn out in proportion to its speed: the stretch
 * builds slowly, peaks midway and gathers back as it lands. Null fades the mark out.
 */
@Composable
internal fun rememberGlide(along: Float?): Glide {
    val density = LocalDensity.current
    val trip = remember { GlideTrip() }
    val progress = remember { Animatable(1f) }
    val shown = remember { Animatable(0f) }
    LaunchedEffect(along) {
        if (along == null) {
            shown.animateTo(0f, tween(SELECT_FADE_MS))
            return@LaunchedEffect
        }
        val t = progress.value
        trip.carry = if (shown.value == 0f) 0f else trip.drawnOut(t)
        trip.from = if (shown.value == 0f) along else trip.x(t)
        trip.to = along
        val hopDp = abs(trip.to - trip.from) / density.density
        // Longer hops stretch further, levelling off towards the cap rather than hitting it.
        trip.stretch = with(density) { GLIDE_MAX_STRETCH.toPx() } * (1 - exp(-hopDp / GLIDE_REACH_DP))
        launch { shown.animateTo(1f, tween(SELECT_FADE_MS)) }
        progress.snapTo(0f)
        progress.animateTo(1f, tween((GLIDE_BASE_MS + hopDp * GLIDE_MS_PER_DP).toInt().coerceAtMost(GLIDE_MAX_MS), easing = LinearEasing))
    }
    return remember { Glide(trip, progress, shown) }
}

/** How long a gliding mark's icon takes to turn, so it changes with the mark's arrival rather than ahead of it. */
internal const val GLIDE_TINT_MS = 2 * SELECT_FADE_MS

private val GLIDE_MAX_STRETCH = 48.dp
private const val GLIDE_REACH_DP = 120f
private const val GLIDE_LEAD = 0.65f
private const val GLIDE_MS_PER_DP = 0.6f
private const val GLIDE_BASE_MS = 80f
private const val GLIDE_MAX_MS = 300

/**
 * A toolbar button, named by a tooltip when the pen hovers it. While [active] it sits in a circle,
 * which comes and goes at once.
 */
@Composable
internal fun ToolbarIcon(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean = false,
    enabled: Boolean = true,
    hint: String? = null,
    shortcut: String? = null,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val bar = LocalBar.current
    val tint = when {
        !enabled -> palette.disabled.toComposeColor()
        active -> palette.selectionForeground.toComposeColor()
        else -> palette.textDim.toComposeColor()
    }
    val circle = palette.selectionBackground.toComposeColor()
    // As glass a button's own mark is the same bead the gliding one is.
    val bead = glassHere()
    // No ripple: the circle is the feedback, and a white flash over it reads as a glitch.
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(if (pressed) 0.85f else 1f, spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium), label = "toolPress")
    Tooltip(contentDescription, hint = hint, shortcut = shortcut) {
        Box(
            Modifier.size(bar.button).clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(bar.circle)
                    .drawBehind {
                        if (!active) return@drawBehind
                        if (bead) drawGlassBead(Offset.Zero, size, circle, palette.isDark) else drawCircle(circle)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(bar.icon).graphicsLayer { scaleX = press; scaleY = press })
            }
        }
    }
}

/** What a pane's ✕ says it does: with tabs it takes the pane's tab out of the split, without it closes the pane. */
internal val LocalClosePaneLabel = androidx.compose.runtime.staticCompositionLocalOf { R.string.close_pane }

/** Closes this pane of a split, or takes its tab out of it, leaving the other to fill the window. Shown on both toolbars. */
@Composable
internal fun ClosePaneButton(onClose: () -> Unit) {
    Rule()
    ToolbarIcon(XnotesIcons.close, stringResource(LocalClosePaneLabel.current), onClick = onClose)
}

/** The air after the pinned end of a bar, matching the scrolling strip's own. */
@Composable
internal fun BarEndGap() {
    androidx.compose.foundation.layout.Spacer(if (LocalBar.current.vertical) Modifier.height(4.dp) else Modifier.width(4.dp))
}

/** A toolbar ink swatch; given a [drag] host and its [ink], it can also be pulled off the bar onto the page to fill. */
@Composable
internal fun Swatch(
    color: androidx.compose.ui.graphics.Color,
    active: Boolean,
    drag: ColorDropHost? = null,
    ink: Rgba? = null,
    onClick: () -> Unit,
) {
    val bar = LocalBar.current
    Box(
        modifier = Modifier
            .then(if (bar.vertical) Modifier.padding(vertical = 4.dp) else Modifier.padding(horizontal = 4.dp))
            .size(bar.swatch)
            .then(if (drag != null && ink != null) Modifier.colorDragSource(drag, ink, bar.vertical) else Modifier)
            // The selection ring takes the swatch's own colour, not the theme accent.
            .then(if (active) Modifier.border(2.dp, color, CircleShape) else Modifier)
            .padding(4.dp)
            .clip(CircleShape)
            .background(color)
            .clickable(onClick = onClick),
    )
}

@Composable
internal fun Label(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = LocalPalette.current.textDim.toComposeColor(),
        fontSize = LocalBar.current.label,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(horizontal = 4.dp),
    )
}

@Composable
internal fun Separator() {
    Box(Modifier.padding(if (LocalBar.current.vertical) PaddingValues(vertical = 6.dp) else PaddingValues(horizontal = 6.dp))) { Rule() }
}

/** A hairline across the bar. */
@Composable
internal fun Rule() {
    val bar = LocalBar.current
    Box(
        Modifier
            .then(if (bar.vertical) Modifier.height(1.dp).width(bar.rule) else Modifier.width(1.dp).height(bar.rule))
            .background(LocalPalette.current.border.toComposeColor()),
    )
}

@Composable
private fun NoteInsertMenu(editor: Editor, onInsertImage: () -> Unit, onTakePhoto: () -> Unit, onAddStickers: () -> Unit, onInsertAudio: () -> Unit, onRecordAudio: () -> Unit) {
    var stickersOpen by remember { mutableStateOf(false) }
    var stickyColorOpen by remember { mutableStateOf(false) }
    InsertButton(
        owner = editor,
        imageRows = listOf(
            InsertRow(XnotesIcons.image, stringResource(R.string.insert_image_ellipsis)) { onInsertImage() },
            InsertRow(XnotesIcons.camera, stringResource(R.string.take_photo)) { onTakePhoto() },
            InsertRow(XnotesIcons.paste, stringResource(R.string.paste_image)) { editor.pasteImage() },
            InsertRow(XnotesIcons.sticker, stringResource(R.string.stickers), more = true) { stickersOpen = true },
            InsertRow(XnotesIcons.note, stringResource(R.string.insert_sticky_note), more = true) { stickyColorOpen = true },
        ),
        onAudioFromFile = onInsertAudio,
        onRecord = onRecordAudio,
    ) {
        if (stickersOpen) {
            StickersMenu(
                userStickers = editor.stickers,
                onInsertBuiltIn = { editor.insertBuiltInSticker(it) },
                onInsertUserSticker = { editor.insertSticker(it) },
                onRemoveUserSticker = { editor.removeSticker(it) },
                onAddStickers = onAddStickers,
                onDismiss = { stickersOpen = false },
            )
        }
        if (stickyColorOpen) {
            val prefs = remember(editor.prefsVersion) { editor.preferences }
            StickyNotePicker(
                initialKind = com.xnotes.core.model.StickyKind.fromId(prefs.lastStickyKind),
                initialStyle = com.xnotes.core.model.StickyStyle.fromId(prefs.lastStickyStyle),
                initialColor = prefs.lastStickyColor,
                onPick = { kind, style, color ->
                    editor.rememberStickyDefaults(kind, style, color)
                    editor.insertStickyNote(color = color, kind = kind, style = style)
                },
                onDismiss = { stickyColorOpen = false },
            )
        }
    }
}

/**
 * The shared sticker library popup for both paged notes and infinite canvases:
 * displays lightweight built-in study stickers first, followed by the user's custom stickers.
 */
@Composable
internal fun StickersMenu(
    userStickers: List<java.io.File>,
    onInsertBuiltIn: (com.xnotes.platform.BuiltInStickers.Kind) -> Unit,
    onInsertUserSticker: (java.io.File) -> Unit,
    onRemoveUserSticker: ((java.io.File) -> Unit)?,
    onAddStickers: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val palette = LocalPalette.current
    val builtIn = com.xnotes.platform.BuiltInStickers.all
    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        MenuCaption(stringResource(R.string.stickers_builtin))
        val builtInRows = ((builtIn.size + 3) / 4).coerceAtMost(4)
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .padding(horizontal = 10.dp, vertical = 4.dp)
                .width(56.dp * 4 + 6.dp * 3)
                .height(56.dp * builtInRows + 6.dp * (builtInRows - 1)),
        ) {
            items(builtIn, key = { it.id }) { kind ->
                BuiltInStickerTile(
                    kind = kind,
                    onInsert = { onInsertBuiltIn(kind); onDismiss() },
                )
            }
        }
        MenuDivider()
        MenuCaption(stringResource(R.string.stickers_custom))
        onAddStickers?.let { add ->
            DropdownMenuItem(
                text = { Text(stringResource(R.string.add_stickers)) },
                leadingIcon = { Icon(XnotesIcons.plus, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = { onDismiss(); add() },
            )
        }
        if (userStickers.isEmpty()) {
            Text(
                stringResource(R.string.no_stickers),
                color = palette.textDim.toComposeColor(),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        } else {
            // Both dimensions must be fixed: the menu measures its content by intrinsics, which a
            // lazy grid cannot answer (it crashes) — a fixed size short-circuits the query.
            val rows = ((userStickers.size + 2) / 3).coerceAtMost(3)
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .width(72.dp * 3 + 6.dp * 2)
                    .height(72.dp * rows + 6.dp * (rows - 1)),
            ) {
                items(userStickers, key = { it.name }) { file ->
                    StickerTile(
                        file = file,
                        onInsert = { onInsertUserSticker(file); onDismiss() },
                        onRemove = { onRemoveUserSticker?.invoke(file) },
                    )
                }
            }
            if (onRemoveUserSticker != null) {
                Text(
                    stringResource(R.string.stickers_hint),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun BuiltInStickerTile(
    kind: com.xnotes.platform.BuiltInStickers.Kind,
    onInsert: () -> Unit,
) {
    val palette = LocalPalette.current
    val thumbPx = with(LocalDensity.current) { 52.dp.roundToPx() }
    val thumb by produceState<ImageBitmap?>(null, kind, thumbPx) {
        value = withContext(Dispatchers.IO) {
            com.xnotes.platform.BuiltInStickers.getOrRenderPreview(kind, thumbPx).asImageBitmap()
        }
    }
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(MaterialTheme.shapes.small)
            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
            .clickable(onClick = onInsert),
        contentAlignment = Alignment.Center,
    ) {
        thumb?.let {
            Image(
                bitmap = it,
                contentDescription = stringResource(R.string.sticker),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(4.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerTile(file: java.io.File, onInsert: () -> Unit, onRemove: () -> Unit) {
    val palette = LocalPalette.current
    val thumbPx = with(LocalDensity.current) { 72.dp.roundToPx() }
    val thumb by produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) {
            ImageDecoder.decodeSampledFile(file.path, thumbPx, thumbPx)?.asImageBitmap()
        }
    }
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(MaterialTheme.shapes.small)
            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
            .combinedClickable(onClick = onInsert, onLongClick = onRemove),
        contentAlignment = Alignment.Center,
    ) {
        thumb?.let {
            Image(
                bitmap = it,
                contentDescription = stringResource(R.string.sticker),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(3.dp),
            )
        }
    }
}


