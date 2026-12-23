package com.xnotes.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import com.xnotes.R
import com.xnotes.core.tools.Tool
import com.xnotes.settings.ToolbarPosition
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette

/**
 * The infinite canvas's chrome, unified with the paged [Toolbar]'s 2-row NoteWise-style design:
 * a calm main bar (Home, Quick File Switcher, Pen, Highlighter, Eraser, Undo/Redo, Write Lock,
 * Theme, Expand) plus an expandable [ToolbarSubRow] pill for Pen/Highlighter styles, widths,
 * swatches, and More Tools (canvas tools, Insert, Waypoints, AI Study, Export MD, Canvas Settings).
 */
@Composable
fun InfiniteToolbar(
    editor: InfiniteEditor,
    fullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onOpenBackstage: () -> Unit,
    onInsertImage: () -> Unit = {},
    onAddStickers: (() -> Unit)? = null,
    onClosePane: (() -> Unit)? = null,
    onInsertAudio: () -> Unit = {},
    onRecordAudio: () -> Unit = {},
    onTakePhoto: () -> Unit = {},
    tabs: OpenTabs? = null,
    onToggleTheme: (() -> Unit)? = null,
    onExportMarkdown: (() -> Unit)? = null,
    onExportPdf: (() -> Unit)? = null,
    onAiStudy: (() -> Unit)? = null,
    onMcqExam: (() -> Unit)? = null,
    parentEditor: Editor? = null,
    onOpenFile: (String) -> Unit = {},
    inSplit: Boolean = false,
    isSameFileSplit: Boolean = false,
    onOpenSameFileSplit: () -> Unit = {},
    onOpenSecondFile: (String) -> Unit = {},
    onSwapSplitPanes: () -> Unit = {},
    onCloseSecondPane: () -> Unit = {},
) {
    val toolIcons: Map<Tool, ImageVector> = strokeToolIcons() + mapOf(
        Tool.PAN to XnotesIcons.pan,
        Tool.ERASER to XnotesIcons.eraser,
        Tool.SHAPE to XnotesIcons.shape,
        Tool.SELECT to XnotesIcons.select,
        Tool.LASSO to XnotesIcons.lasso,
        Tool.TAPE to XnotesIcons.tape,
        Tool.SCREENSHOT to XnotesIcons.scissors,
    )
    var configForTool by remember { mutableStateOf<Tool?>(null) }
    var switcherIndex by remember { mutableStateOf<Int?>(null) }
    var subRow by remember { mutableStateOf(ToolbarSubRow.NONE) }
    var lastWriteTool by remember { mutableStateOf(Tool.PEN) }
    var lastPenTool by remember { mutableStateOf(Tool.PEN) }
    val activePenTool = if (editor.tool in PEN_TOOLS) editor.tool else lastPenTool
    val writeLocked = editor.tool == Tool.PAN

    LaunchedEffect(editor.tool) {
        if (editor.tool != Tool.PAN) lastWriteTool = editor.tool
        if (editor.tool in PEN_TOOLS) lastPenTool = editor.tool
    }

    // Auto-hide Pen / Highlighter sub-row once the user starts writing on the infinite canvas.
    var lastPressSeq by remember { mutableStateOf(editor.canvasPressSeq) }
    LaunchedEffect(editor.canvasPressSeq) {
        if (editor.canvasPressSeq != lastPressSeq) {
            lastPressSeq = editor.canvasPressSeq
            if (subRow == ToolbarSubRow.PEN || subRow == ToolbarSubRow.HIGHLIGHTER) {
                subRow = ToolbarSubRow.NONE
                switcherIndex = null
                configForTool = null
            }
        }
    }

    val look = LocalToolbarLook.current
    val mainBar: @Composable () -> Unit = {
        ToolbarFrame(
            leading = {
                if (parentEditor != null) {
                    BarEndGap()
                    SplitViewToolbarButton(
                        editor = parentEditor,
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
                }
            },
            trailing = {
                onClosePane?.let {
                    ClosePaneButton(it)
                    BarEndGap()
                }
            },
        ) {
            ToolbarIcon(XnotesIcons.prev, stringResource(R.string.toolbar_home)) { onOpenBackstage() }
            if (parentEditor != null) {
                QuickFileSwitcherButton(parentEditor, onOpenFile)
            }
            Separator()
            ToolbarIcon(
                icon = toolIcons[activePenTool] ?: XnotesIcons.edit,
                contentDescription = stringResource(activePenTool.labelRes),
                active = editor.tool in PEN_TOOLS,
            ) {
                configForTool = null
                switcherIndex = null
                if (editor.tool in PEN_TOOLS) {
                    subRow = if (subRow == ToolbarSubRow.PEN) ToolbarSubRow.NONE else ToolbarSubRow.PEN
                } else {
                    editor.armTool(activePenTool)
                    subRow = ToolbarSubRow.PEN
                }
            }
            ToolbarIcon(
                icon = toolIcons[Tool.HIGHLIGHTER] ?: XnotesIcons.highlight,
                contentDescription = stringResource(Tool.HIGHLIGHTER.labelRes),
                active = editor.tool == Tool.HIGHLIGHTER,
            ) {
                configForTool = null
                switcherIndex = null
                if (editor.tool == Tool.HIGHLIGHTER) {
                    subRow = if (subRow == ToolbarSubRow.HIGHLIGHTER) ToolbarSubRow.NONE else ToolbarSubRow.HIGHLIGHTER
                } else {
                    editor.armTool(Tool.HIGHLIGHTER)
                    subRow = ToolbarSubRow.HIGHLIGHTER
                }
            }
            Box {
                ToolbarIcon(
                    icon = toolIcons[Tool.ERASER] ?: XnotesIcons.eraser,
                    contentDescription = stringResource(Tool.ERASER.labelRes),
                    active = editor.tool == Tool.ERASER,
                    hint = if (editor.tool == Tool.ERASER) stringResource(R.string.tip_tap_for_settings) else null,
                ) {
                    subRow = ToolbarSubRow.NONE
                    switcherIndex = null
                    if (editor.tool == Tool.ERASER) {
                        configForTool = if (configForTool == Tool.ERASER) null else Tool.ERASER
                    } else {
                        editor.armTool(Tool.ERASER)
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
                    editor.armTool(lastWriteTool)
                } else {
                    editor.armTool(Tool.PAN)
                }
            }
            onToggleTheme?.let {
                ThemeToggleToolbarIcon(isDark = LocalPalette.current.isDark, onToggle = it)
            }
            ToolbarIcon(
                icon = if (subRow == ToolbarSubRow.MORE_TOOLS) XnotesIcons.chevronUp else XnotesIcons.chevronDown,
                contentDescription = stringResource(if (subRow == ToolbarSubRow.MORE_TOOLS) R.string.collapse_toolbar else R.string.expand_toolbar),
                active = subRow == ToolbarSubRow.MORE_TOOLS,
            ) {
                configForTool = null
                switcherIndex = null
                subRow = if (subRow == ToolbarSubRow.MORE_TOOLS) ToolbarSubRow.NONE else ToolbarSubRow.MORE_TOOLS
            }
            if (!LocalBar.current.vertical) editor.renderFailure?.let {
                Separator()
                Label(stringResource(R.string.gl_unavailable))
            }
            if (!LocalBar.current.vertical && editor.outOfMemory) {
                Separator()
                Label(stringResource(R.string.canvas_out_of_memory))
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
                        onSelectTool = { editor.armTool(it) },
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
                        onSelectTool = { editor.armTool(it) },
                        onPickColor = { editor.pickColor(it) },
                        switcherIndex = switcherIndex,
                        setSwitcherIndex = { switcherIndex = it },
                        configForTool = configForTool,
                        setConfigForTool = { configForTool = it },
                    )

                    ToolbarSubRow.MORE_TOOLS -> {
                        val extraTools = listOf(Tool.SELECT, Tool.LASSO, Tool.SHAPE, Tool.TAPE, Tool.SCREENSHOT)
                        extraTools.forEach { t ->
                            CanvasToolButton(editor, t, toolIcons[t], configForTool) { configForTool = it }
                        }
                        Separator()
                        ToolbarIcon(
                            XnotesIcons.magicWand,
                            stringResource(R.string.tool_wand),
                            active = editor.wandEnabled,
                        ) { editor.toggleWand() }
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
                                    userStickers = parentEditor?.stickers.orEmpty(),
                                    onInsertBuiltIn = { editor.insertBuiltInSticker(it) },
                                    onInsertUserSticker = { editor.insertStickerFile(it) },
                                    onRemoveUserSticker = parentEditor?.let { pe -> { f -> pe.removeSticker(f) } },
                                    onAddStickers = onAddStickers,
                                    onDismiss = { stickersOpen = false },
                                )
                            }
                            if (stickyColorOpen) {
                                val prefs = parentEditor?.let { pe -> remember(pe.prefsVersion) { pe.preferences } }
                                StickyNotePicker(
                                    initialKind = com.xnotes.core.model.StickyKind.fromId(prefs?.lastStickyKind),
                                    initialStyle = com.xnotes.core.model.StickyStyle.fromId(prefs?.lastStickyStyle),
                                    initialColor = prefs?.lastStickyColor ?: com.xnotes.core.model.StickyNoteItem.DEFAULT_COLOR,
                                    onPick = { kind, style, color ->
                                        parentEditor?.rememberStickyDefaults(kind, style, color)
                                        editor.insertStickyNote(color = color, kind = kind, style = style)
                                    },
                                    onDismiss = { stickyColorOpen = false },
                                )
                            }
                        }
                        Separator()
                        WaypointsToolbarButton(editor)
                        onAiStudy?.let { ToolbarIcon(XnotesIcons.sparkles, stringResource(R.string.study_action)) { it() } }
                        onMcqExam?.let { ToolbarIcon(XnotesIcons.mcqExam, stringResource(R.string.mcq_exam_action)) { it() } }
                        onExportMarkdown?.let { ToolbarIcon(XnotesIcons.exportDoc, stringResource(R.string.md_export_action)) { it() } }
                        CanvasSettingsButton(editor, fullscreen, onToggleFullscreen, tabs, onExportPdf = onExportPdf)
                    }

                    ToolbarSubRow.NONE -> Unit
                }
            }
        }
    }

    ToolbarWithSubRowLayout(position = look.position, mainBar = mainBar, subBar = subBar)
}

/** A canvas tool button inside [InfiniteToolbar]'s More Tools sub-row, opening its config popup on re-tap. */
@Composable
private fun CanvasToolButton(
    editor: InfiniteEditor,
    tool: Tool,
    icon: ImageVector?,
    configForTool: Tool?,
    setConfigForTool: (Tool?) -> Unit,
) {
    if (icon == null) return
    val armed = editor.tool == tool
    val configurable = tool == Tool.SHAPE || tool == Tool.SELECT || tool == Tool.TAPE || tool == Tool.ERASER || tool.isStroke
    Box {
        ToolbarIcon(
            icon = icon,
            contentDescription = stringResource(tool.labelRes),
            active = armed,
            hint = if (armed && configurable) stringResource(R.string.tip_tap_for_settings) else null,
        ) {
            if (armed && configurable) {
                setConfigForTool(if (configForTool == tool) null else tool)
            } else {
                editor.armTool(tool)
                setConfigForTool(null)
            }
        }
        if (configForTool == tool) {
            when (tool) {
                Tool.SHAPE -> ShapeConfigPopup(editor) { setConfigForTool(null) }
                Tool.SELECT -> SelectConfigPopup(editor) { setConfigForTool(null) }
                Tool.TAPE -> TapeConfigPopup(editor) { setConfigForTool(null) }
                Tool.ERASER -> EraserConfigPopup(editor) { setConfigForTool(null) }
                else -> ToolConfigPopup(editor, tool) { setConfigForTool(null) }
            }
        }
    }
}
