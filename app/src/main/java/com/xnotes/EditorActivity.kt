package com.xnotes

import com.xnotes.ui.glass.glassSource
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.focusable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.IntentCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.xnotes.R
import com.xnotes.canvas.StylusButtonLatch
import com.xnotes.ui.DialogButton
import com.xnotes.ui.Editor
import com.xnotes.ui.Toolbar
import com.xnotes.ui.ReadingIslands
import com.xnotes.ui.ToolbarAround
import com.xnotes.ui.SmartPageScrollbar
import com.xnotes.ui.ZoomPill
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.XnotesTheme
import com.xnotes.ui.theme.toComposeColor
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Minimum time the Classic icon's launch loader stays up, so its animation is seen even when the session restores at once. */
private const val MIN_LOADER_MS = 600L

/** How long the maths waits for the font bytes it measures with before going without. */
private const val MATH_FONT_WAIT_MS = 1500L

/** Whether the display has a camera cutout (notch/hole-punch). False below API 29, which has no
 *  cutout API; such devices fall back to fullscreen by default. Also false for a context with no
 *  display of its own, which cannot answer the question. */
internal fun deviceHasDisplayCutout(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    val display = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) context.display
        else @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
    }.getOrNull()
    return display?.cutout != null
}

/** The whole screen's shorter side in dp, the same in any orientation, window or split; 0 if unknown. */
internal fun deviceShortSideDp(context: Context): Double {
    val metrics = runCatching {
        DisplayMetrics().also {
            @Suppress("DEPRECATION")
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it)
        }
    }.getOrNull() ?: return 0.0
    return minOf(metrics.widthPixels, metrics.heightPixels) / metrics.density.toDouble()
}

/** The standard touch action an old One UI S-Pen-button code stands in for, or -1 for anything else. */
private fun standardPenAction(action: Int): Int = when (action) {
    211 -> MotionEvent.ACTION_DOWN
    212 -> MotionEvent.ACTION_UP
    213 -> MotionEvent.ACTION_MOVE
    else -> -1
}

class EditorActivity : ComponentActivity() {

    // The editor owns the fullscreen state (persisted preference, default depends on the display
    // cutout); this activity just applies it to the window. Fullscreen draws edge to edge and lets
    // the swipe-in transient bars overlay (no resize), non-fullscreen insets under the bars.
    private var editor: Editor? = null
    // A PDF or markdown file handed to us by another app ("Open with" / Share); consumed once the editor is ready.
    private var pendingImport by mutableStateOf<Uri?>(null)
    // Whether the editor has composed; the first frame, and with it the system splash, waits for it.
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.xnotes.platform.FontCatalog.init(this)
        com.xnotes.platform.TemplateLibrary.init(this)
        com.xnotes.ui.AudioPlayback.init(this)
        com.xnotes.ui.AudioRecording.init(this)
        setTheme(com.xnotes.R.style.Theme_Xnotes) // leave the launch theme behind
        applyFullscreen(!deviceHasDisplayCutout(this)) // provisional; reconciled once the editor loads prefs
        // The intent that started the task comes back whenever Android rebuilds it, from a saved state
        // or from Recents after the process died or the app was updated; it was handled the first time.
        val rebuilt = savedInstanceState != null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (!rebuilt) pendingImport = importUri(intent)
        // An editor that a destroyed activity left behind may still be saving. This activity's is
        // built once that is done; on a cold start nothing is pending and the content is set at once.
        lifecycleScope.launch {
            com.xnotes.ui.RetiredEditors.inProcess.await()
            compose()
        }
        val content = findViewById<View>(android.R.id.content)
        content.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (launched) content.viewTreeObserver.removeOnPreDrawListener(this)
                return launched
            }
        })
    }

    private fun compose() {
        setContent {
            val context = LocalContext.current
            // The tabs hear of every document the panes show, the restored session's included.
            val ed = remember { Editor(context).also { editor = it; it.tabs } }
            LaunchedEffect(ed.fullscreen) { applyFullscreen(ed.fullscreen) }
            LaunchedEffect(ed.palette.desk, ed.palette.isDark) { tintSystemBars(ed.palette.desk.toComposeColor().toArgb(), light = !ed.palette.isDark) }
            var ready by remember { mutableStateOf(false) }
            // The Classic icon launches on its glitch loader instead of holding the system splash.
            val glitch = remember { com.xnotes.platform.AppIcons.shows(context, com.xnotes.platform.AppIcon.CLASSIC) }
            if (glitch) SideEffect { launched = true }
            LaunchedEffect(Unit) {
                val start = android.os.SystemClock.uptimeMillis()
                ed.tabs.restore() // every tab back unloaded, under Home
                ed.adoptLaunchSession(ed.tabs::adoptSession) // unsaved edits left on screen wait in their tab
                ed.tabs.restored()
                com.xnotes.platform.PdfExports.resume() // PDFs the last run left with pages behind, or half copied
                val elapsed = android.os.SystemClock.uptimeMillis() - start
                if (glitch && elapsed < MIN_LOADER_MS) delay(MIN_LOADER_MS - elapsed)
                ready = true
                ed.prewarmBackstage() // warm recents/explorer caches so the first backstage open is instant
            }
            XnotesTheme(ed.palette, ed.cornerStyle) {
                CompositionLocalProvider(com.xnotes.ui.LocalToolbarLook provides ed.toolbarLook, com.xnotes.ui.glass.LocalGlassLook provides ed.glassLook) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        if (ready) {
                            EditorScreen(
                                ed,
                                fullscreen = ed.fullscreen,
                                onToggleFullscreen = ed::toggleFullscreen,
                                importUri = pendingImport,
                                onImportConsumed = { pendingImport = null },
                            )
                            SideEffect { launched = true }
                        }
                        if (glitch) {
                            androidx.compose.animation.AnimatedVisibility(
                                visible = !ready,
                                enter = androidx.compose.animation.EnterTransition.None,
                                exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(280)),
                            ) {
                                com.xnotes.ui.XnotesLoader()
                            }
                        }
                        com.xnotes.ui.EyedropperOverlay()
                    }
                }
            }
        }
    }

    // Stylus side-button keys (Bluetooth/USI pens report the button only this way) are caught here,
    // before Compose focus routing, so the controller sees both press and release regardless of
    // which view holds focus. Other keys fall through to the normal dispatch.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // The pen writes in whichever pane has the focus, so its button keys go to that pane too.
        if (editor?.active?.onStylusButtonKey(event) == true) return true
        if (editor?.active?.onVolumeKey(event) == true) return true
        // Ctrl+Shift+T brings back the tab closed last, wherever the keyboard is.
        val tabs = editor?.tabs
        if (tabs != null && tabs.enabled && event.keyCode == KeyEvent.KEYCODE_T && event.isCtrlPressed && event.isShiftPressed) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) tabs.reopenClosed()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private val eyedropperTouch by lazy { com.xnotes.ui.EyedropperTouch(window) }
    private val superTouch: (MotionEvent) -> Boolean = { super.dispatchTouchEvent(it) }

    // Older Samsung builds (seen on a Tab S6 Lite, Android 13; gone by Android 15) tag a stylus
    // stroke made with the S-Pen button held with proprietary action codes instead of DOWN/MOVE/UP,
    // so the view tree never opens a touch target and the whole stroke is dropped. Rewrite them
    // here, the last point they are intact, and dispatch normally. A no-op on every other device.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        StylusButtonLatch.clicks.onTouch(ev) // a side-button press with the pen tip down is a hold, never a click
        val standard = standardPenAction(ev.actionMasked)
        if (standard < 0 || ev.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) {
            return eyedropperTouch.dispatch(ev, superTouch)
        }
        val rewritten = MotionEvent.obtain(ev)
        rewritten.action = standard
        try {
            return eyedropperTouch.dispatch(rewritten, superTouch)
        } finally {
            rewritten.recycle()
        }
    }

    // A file arriving while we're already running: singleTask reuses this instance via onNewIntent.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        importUri(intent)?.let { pendingImport = it }
    }

    // The PDF or markdown uri carried by an inbound VIEW ("Open with") or SEND ("Share") intent, else null.
    private fun importUri(intent: Intent?): Uri? = when (intent?.action) {
        // Only the import filters take VIEW, but a task started by another build's filters keeps its intent.
        Intent.ACTION_VIEW -> intent.data?.takeIf { (intent.type ?: runCatching { contentResolver.getType(it) }.getOrNull()) in IMPORT_TYPES }
        Intent.ACTION_SEND ->
            if (intent.type in IMPORT_TYPES)
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            else null
        else -> null
    }

    // uiMode is in configChanges, so a system dark/light flip lands here instead of recreating us.
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val night = newConfig.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        editor?.onSystemDarkModeChanged(night == android.content.res.Configuration.UI_MODE_NIGHT_YES)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) StylusButtonLatch.releaseKey() // a held pen key's key-up may not come back to this window
        if (hasFocus && editor?.fullscreen == true) applyFullscreen(true) // re-hide transient bars after they swipe in
    }

    override fun onPause() {
        super.onPause()
        editor?.persist()
    }

    override fun onDestroy() {
        editor?.retire() // the next activity waits for the saves this one began on pause
        super.onDestroy()
    }

    // Playback never goes on with xnotes off screen; a split window that only lost focus is still on it.
    override fun onStart() {
        super.onStart()
        editor?.returnedToApp()
    }

    override fun onStop() {
        super.onStop()
        com.xnotes.ui.AudioPlayback.pause()
        // The last moment Android lets a foreground service start, which a PDF's export runs under.
        editor?.leftApp()
    }

    @Suppress("DEPRECATION") // RUNNING_* still arrive below Android 14
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // The canvas keeps its rendered pages, so PDFium's pages and glyph caches and the decoded
        // images can go while the UI is hidden; they load again when something new is drawn.
        if (level >= TRIM_MEMORY_UI_HIDDEN || level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            com.xnotes.platform.PdfiumDocument.trimAll()
            com.xnotes.platform.ImageDecoder.trim()
            com.xnotes.platform.MathRendering.trim()
            com.xnotes.platform.BuiltInStickers.trimPreviewCache()
        }
        // Hiding the UI is no reason to unload a tab; only memory running low is.
        if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE) {
            editor?.tabs?.trim()
        }
    }

    /** The status and navigation bars in the theme's desk colour, which Android 15 and later already show behind them. */
    private fun tintSystemBars(color: Int, light: Boolean) {
        @Suppress("DEPRECATION")
        window.statusBarColor = color
        @Suppress("DEPRECATION")
        window.navigationBarColor = color
        WindowInsetsControllerCompat(window, window.decorView).run {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    private fun applyFullscreen(fullscreen: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (fullscreen) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun EditorScreen(
    editor: Editor,
    fullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    importUri: Uri? = null,
    onImportConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    // The LaTeX renderer resolves its fonts through the composition, so this is the
    // only place it can be built; the flow reaches it through MathRendering after.
    val mathDensity = LocalDensity.current
    // A formula is set one glyph run at a time, and runs like "x" and "=" recur across a note, so
    // the text measurer keeps far more layouts than its default eight.
    val mathText = androidx.compose.ui.text.rememberTextMeasurer(cacheSize = 256)
    val mathFonts = com.xnotes.platform.LatexInternals.defaultFonts()
    LaunchedEffect(mathDensity, mathText, mathFonts) {
        // The fonts come a moment before the bytes that measure them exactly; setting formulas between would set them twice.
        if (mathFonts.mainBytes == null) kotlinx.coroutines.delay(MATH_FONT_WAIT_MS)
        com.xnotes.platform.MathRendering.install(mathDensity, mathText, mathFonts)
        editor.refreshFlowMath()
    }
    // Backstage is the root of the stack; the editor is pushed on top only when a note is open
    // (editor.noteOpen). Every launch starts on backstage.
    var backstageView by remember { mutableStateOf(com.xnotes.ui.BackstageView.HOME) }
    var showShareChooser by remember { mutableStateOf(false) }
    var guardAction by remember { mutableStateOf<GuardRequest?>(null) }
    var pendingAfterSave by remember { mutableStateOf<(() -> Unit)?>(null) }
    // The pane an image was picked for, and where a long-press menu asked it to land. Held together
    // so the picker's result lands in the pane that opened it, whatever the focus does meanwhile.
    var pendingInsert by remember { mutableStateOf<PendingInsert?>(null) }
    // The same, for the infinite canvas.
    var pendingCanvasInsert by remember { mutableStateOf<PendingInsert?>(null) }
    // The pane and page a side-panel "Insert PDF" picked a file for.
    var pendingPdfInsert by remember { mutableStateOf<PendingPdfInsert?>(null) }
    var pendingShareUri by remember { mutableStateOf<String?>(null) }
    var pendingSaveCopyUri by remember { mutableStateOf<String?>(null) }
    // A finished PDF render awaiting a SAF "Save as" destination (open-note / file / pages export).
    var pendingExportTemp by remember { mutableStateOf<java.io.File?>(null) }
    // A generated Markdown (.md) file awaiting a SAF "Save Copy" destination (outside workspace).
    var pendingSaveMdFile by remember { mutableStateOf<java.io.File?>(null) }
    // Sources selected for Markdown (.md) export/merge (dialog open when non-null).
    var mdExportLaunch by remember { mutableStateOf<com.xnotes.ui.MarkdownExportLaunch?>(null) }
    // Launch payload for AI Summary / Mind Map options dialog (Stage 4).
    var studyDialogLaunch by remember { mutableStateOf<com.xnotes.ui.StudyDialogLaunch?>(null) }
    var mcqSetupLaunch by remember { mutableStateOf<McqSetupLaunch?>(null) }
    var showMcqHub by remember { mutableStateOf(false) }
    var mcqRunnerLaunch by remember { mutableStateOf<McqRunnerLaunch?>(null) }
    var mcqReturnToHub by remember { mutableStateOf(false) }
    var mcqRunnerQuestions by remember { mutableStateOf<List<com.xnotes.platform.McqQuestion>>(emptyList()) }
    var marginSetupLaunch by remember { mutableStateOf<MarginSetupLaunch?>(null) }
    var applyingVisualMargin by remember { mutableStateOf(false) }
    // Item 29: Active Quick Ask AI floating sheet (bound to the pane that captured the region).
    var quickAskSession by remember { mutableStateOf<Pair<Editor, com.xnotes.ui.QuickAskSessionState>?>(null) }
    // Whether an AI Study Summary / Mind Map is currently being rendered & saved to an editable .pdf (XnotesPdf).
    var savingStudyPdf by remember { mutableStateOf(false) }
    // Item 21: Use rememberSaveable so hiding the running AI job dialog survives tablet rotation.
    var hideAiJobDialog by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    // Item 3 & 26: Minimize completed AI Result dialog to a draggable floating pill instead of losing results.
    var minimizeStudyResult by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    // Item 26: Persisted draggable pill edge/vertical fraction (auto-clamped on screen rotation) + quick cancel confirm.
    var aiPillFracX by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(1f) }
    var aiPillFracY by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0.10f) }
    var confirmCancelBgPill by remember { mutableStateOf(false) }
    var lastBgCompletedNotifiedJobId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(-1L) }
    // Item 27 (Option A1): Direct formatted Markdown (.md) reader state (survives rotation).
    var openMarkdownUri by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var openMarkdownName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var mdReaderBusy by remember { mutableStateOf(false) }
    // Item 2: Per-tab saved/inserted state keyed by jobId so StudyResultDialog stays open after saving one tab in BOTH mode.
    var savedSummaryJobId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(-1L) }
    var savedSummaryUri by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var savedSummaryName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var savedMindMapJobId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(-1L) }
    var savedMindMapUri by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var savedMindMapName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var insertedSummaryJobId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(-1L) }
    var insertedMindMapJobId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(-1L) }
    // In-flight PDF render; drives the progress dialog, null hides it.
    var exportProgress by remember { mutableStateOf<ExportProgress?>(null) }
    // The running export's coroutine and its own cancel flag. Each export gets a fresh flag so a new
    // export can abort the previous one (set its flag, then join it) without un-cancelling itself.
    var exportJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var exportCancel by remember { mutableStateOf<java.util.concurrent.atomic.AtomicBoolean?>(null) }
    // The pane whose page indices await a SAF "Save as" destination (side-panel page export).
    var pendingExportPages by remember { mutableStateOf<PendingPages?>(null) }
    val scope = rememberCoroutineScope()
    val resolver = context.contentResolver
    val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    // Which pane a "Save as" writes: the focused one at the moment the picker opened.
    var savePane by remember { mutableStateOf(editor) }
    val createLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        uri?.let {
            runCatching { resolver.takePersistableUriPermission(it, rwFlags) }
            val name = displayNameOf(resolver, it)
            runCatching { resolver.openOutputStream(it, "wt")?.use { o -> savePane.save(o, it.toString(), name) } }
                .onSuccess { val p = pendingAfterSave; pendingAfterSave = null; p?.invoke() }
                .onFailure { editor.message = context.getString(R.string.err_save_note); pendingAfterSave = null }
        }
    }

    // "Save as" for a note that is a PDF: the copy is an xnotes PDF too, exported off the main thread.
    val createPdfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf"),
    ) { uri ->
        uri?.let {
            runCatching { resolver.takePersistableUriPermission(it, rwFlags) }
            savePane.savePdfAs(it.toString(), displayNameOf(resolver, it)) { ok ->
                val p = pendingAfterSave
                pendingAfterSave = null
                if (ok) p?.invoke()
            }
        }
    }

    // "Import PDF" takes one file or many. One keeps the old flow: remember the pick and show the name
    // dialog at once, with the (possibly large) copy happening at Save under the "Importing PDF…" loader.
    // Many skips naming altogether (each note takes its source file's name) and the explorer imports
    // them one at a time, so the picked list never becomes a list of open PDFs.
    val importPdfLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        fun stemOf(u: android.net.Uri) = com.xnotes.core.util.Paths.stem(displayNameOf(resolver, u) ?: "Document")
        fun isDocx(u: android.net.Uri): Boolean {
            val name = displayNameOf(resolver, u)
            val mime = runCatching { resolver.getType(u) }.getOrNull()
            return mime in DOCX_TYPES || name?.substringAfterLast('.', "")?.lowercase() == "docx"
        }
        fun isMarkdown(u: android.net.Uri): Boolean {
            val name = displayNameOf(resolver, u)
            val mime = runCatching { resolver.getType(u) }.getOrNull()
            val ext = name?.substringAfterLast('.', "")?.lowercase()
            return mime in MARKDOWN_TYPES || ext in MARKDOWN_EXTENSIONS
        }
        fun isPdf(u: android.net.Uri): Boolean {
            val name = displayNameOf(resolver, u)
            val mime = runCatching { resolver.getType(u) }.getOrNull()
            return mime == "application/pdf" || name?.substringAfterLast('.', "")?.lowercase() == "pdf"
        }
        val accepted = uris.filter { isPdf(it) || isDocx(it) || isMarkdown(it) }
        when {
            accepted.isEmpty() -> {
                if (uris.isNotEmpty()) editor.message = context.getString(R.string.err_import_unsupported)
            }
            accepted.size == 1 -> editor.requestImport(
                stemOf(accepted[0]),
                accepted[0].toString(),
                markdown = isMarkdown(accepted[0]),
                docx = isDocx(accepted[0]),
            )
            else -> editor.requestImports(
                accepted.map {
                    com.xnotes.ui.PendingImport(
                        stemOf(it),
                        it.toString(),
                        markdown = isMarkdown(it),
                        docx = isDocx(it),
                    )
                },
            )
        }
        if (accepted.isNotEmpty()) {
            backstageView = com.xnotes.ui.BackstageView.HOME
            editor.tabs.showHome() // land on backstage to name the single pick, or to run the batch
        }
    }
    // A PDF "Save as" destination. The note is already rendered into [pendingExportTemp]
    // (off-thread, behind the progress dialog), so the picker just chooses where to copy it —
    // shared by the open-note export, the explorer-file export, and side-panel page saves.
    val savePdfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf"),
    ) { uri ->
        val temp = pendingExportTemp; pendingExportTemp = null
        if (temp != null) {
            if (uri != null) {
                val ok = runCatching { resolver.openOutputStream(uri)?.use { o -> temp.inputStream().use { it.copyTo(o) } } != null }.getOrDefault(false)
                editor.message = if (ok) context.getString(R.string.exported_pdf) else context.getString(R.string.err_export_pdf)
            }
            temp.delete() // discard the temp whether saved or the picker was dismissed
        }
    }

    // Save a copy of an exported Markdown (.md) file anywhere outside the workspace via streaming copy.
    val saveMarkdownLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        val src = pendingSaveMdFile; pendingSaveMdFile = null
        if (src != null && uri != null) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val ok = runCatching {
                    resolver.openOutputStream(uri)?.use { out ->
                        java.io.FileInputStream(src).use { input -> input.copyTo(out, 64 * 1024) }
                    } != null
                }.getOrDefault(false)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    editor.message = if (ok) context.getString(R.string.md_result_saved) else context.getString(R.string.md_result_err_save)
                }
            }
        }
    }

    // Explorer picks waiting on their destination, chosen first so a big zip streams straight to it rather than through the cache.
    var pendingPdfs by remember { mutableStateOf<PendingPdfs?>(null) }
    var pendingPdfAnnotations by remember { mutableStateOf<PendingPdfAnnotations?>(null) }
    fun askPdfAnnotations(title: String, onChoose: (Boolean) -> Unit) {
        pendingPdfAnnotations = PendingPdfAnnotations(title, onChoose)
    }
    fun exportPicked(uri: Uri?) {
        val pending = pendingPdfs; pendingPdfs = null
        val root = editor.browseRoot
        if (uri == null || pending == null || root == null) return
        pending.onStarted()
        scope.launch {
            val r = editor.exportPdfsAsync(root, pending.picked, uri.toString(), pending.includeAnnotations)
            when {
                r.cancelled -> null
                r.found == 0 -> context.getString(R.string.no_notes_to_export)
                !r.kept -> context.getString(R.string.err_export_pdf)
                com.xnotes.ui.lonePdf(pending.picked) != null -> context.getString(R.string.exported_pdf)
                r.written < r.found -> context.getString(R.string.exported_some_pdfs, r.written, r.found)
                else -> context.resources.getQuantityString(R.plurals.exported_pdfs, r.written, r.written)
            }?.let { editor.message = it }
        }
    }
    val exportPdfLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { exportPicked(it) }
    val exportZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { exportPicked(it) }

    // Save a copy of an explorer file (a note or a canvas) elsewhere.
    val saveCopyLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val src = pendingSaveCopyUri; pendingSaveCopyUri = null
        if (uri != null && src != null) {
            runCatching { resolver.openOutputStream(uri)?.use { o -> editor.copyFileTo(src, o) } }
                .onFailure { editor.message = context.getString(R.string.err_save_copy) }
        }
    }

    // Save a single selected page as a PNG.
    val savePageImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/png"),
    ) { uri ->
        val pending = pendingExportPages; pendingExportPages = null
        val index = pending?.pages?.firstOrNull()
        if (uri != null && pending != null && index != null) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val ok = runCatching {
                    val png = pending.editor.pageImagePng(index) ?: return@runCatching false
                    resolver.openOutputStream(uri)?.use { it.write(png) } != null
                }.getOrDefault(false)
                if (!ok) editor.message = context.getString(R.string.err_save_image)
            }
        }
    }

    // Save several selected pages as individual PNGs into a folder the user picks.
    val savePagesImagesTreeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        val pending = pendingExportPages; pendingExportPages = null
        if (treeUri != null && pending != null && pending.pages.isNotEmpty()) {
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val stem = pending.editor.title
                val saved = runCatching {
                    val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                        treeUri, android.provider.DocumentsContract.getTreeDocumentId(treeUri),
                    )
                    var n = 0
                    for (index in pending.pages) {
                        val png = pending.editor.pageImagePng(index) ?: continue
                        val name = "%s-p%02d.png".format(stem, index + 1)
                        val file = android.provider.DocumentsContract.createDocument(resolver, parent, "image/png", name) ?: continue
                        resolver.openOutputStream(file)?.use { it.write(png) }
                        n++
                    }
                    n
                }.getOrDefault(0)
                editor.message = if (saved > 0) context.resources.getQuantityString(R.plurals.saved_images, saved, saved) else context.getString(R.string.err_save_images)
            }
        }
    }

    val insertImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pending = pendingInsert; pendingInsert = null
        if (uri != null && pending != null) {
            runCatching {
                resolver.openInputStream(uri)?.use { s -> pending.editor.insertImageAt(s.readBytes(), pending.at) }
            }.onFailure { editor.message = context.getString(R.string.err_read_image) }
        }
    }

    // Recording asks for the microphone the first time, and on Android 13 and later for notifications
    // too, since the recording shows one while xnotes is off screen. Refusing notifications still records.
    // A PDF's pages are drawn again after xnotes leaves the screen, under a notification that Android 13
    // and later only show when allowed. Asked once, for the first PDF edited, and not before that note is
    // closed: a system dialog over the page would take the pen mid-stroke.
    val pdfNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { editor.pdfNotificationsAsked() }
    LaunchedEffect(editor.askPdfNotifications, editor.noteOpen, editor.tabs.home) {
        if (!editor.askPdfNotifications || (editor.noteOpen && !editor.tabs.home)) return@LaunchedEffect
        val missing = android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (missing) pdfNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS) else editor.pdfNotificationsAsked()
    }
    var pendingRecordPane by remember { mutableStateOf<Editor?>(null) }
    // Notifications are asked for once a run when only they are missing; the system stops asking after two refusals anyway.
    var askedNotifications by remember { mutableStateOf(false) }
    val activity = context as? android.app.Activity
    val recordPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val pane = pendingRecordPane
        pendingRecordPane = null
        if (pane == null) return@rememberLauncherForActivityResult
        if (grants[android.Manifest.permission.RECORD_AUDIO] == true) {
            pane.startRecording()
        } else {
            // Once Android stops asking, only Settings can grant it, so the message offers the way there.
            val asks = activity?.let { androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(it, android.Manifest.permission.RECORD_AUDIO) } == true
            val settings = context.getString(R.string.mic_settings) to {
                runCatching {
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
                Unit
            }
            pane.say(context.getString(R.string.err_mic_needed), if (asks) null else settings)
        }
    }

    // A recording saved out of the note: its file copied as it is, off the main thread.
    var pendingSaveAudio by remember { mutableStateOf<Pair<Editor, com.xnotes.core.model.AudioItem>?>(null) }
    val saveAudioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pending = pendingSaveAudio
        pendingSaveAudio = null
        if (uri == null || pending == null) return@rememberLauncherForActivityResult
        val (pane, item) = pending
        val file = item.audio.file
        scope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null }.getOrDefault(false)
            }
            pane.say(context.getString(if (ok) R.string.audio_saved else R.string.err_save_audio))
        }
    }

    // An audio file to attach, for the pane that asked; the editor copies it off the main thread.
    var pendingAudioPane by remember { mutableStateOf<Editor?>(null) }
    val attachAudioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pane = pendingAudioPane
        pendingAudioPane = null
        if (uri != null && pane != null) pane.attachAudio(uri)
    }

    // A PDF picked from a page's menu in the side panel; its pages go in right after that page.
    val insertPdfLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val pending = pendingPdfInsert; pendingPdfInsert = null
        if (uri != null && pending != null) scope.launch { pending.editor.insertPdfAfter(pending.after, uri.toString()) }
    }

    // Images picked for the sticker library (multi-select), stored on disk by the editor.
    val addStickersLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { uri ->
            runCatching { resolver.openInputStream(uri)?.use { s -> editor.addSticker(s.readBytes()) } }
                .onFailure { editor.message = context.getString(R.string.err_read_image) }
        }
    }

    // A user Helix code theme (.toml), parsed + stored by the editor.
    val importCodeThemeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }
                .getOrNull()
                ?.let { editor.importCodeTheme(it, displayNameOf(resolver, uri)) }
                ?: run { editor.message = context.getString(R.string.err_read_file) }
        }
    }

    // A user page template (.xtemplate, plain or packaged), checked and stored in the template library.
    val importTemplateLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) editor.importTemplate(uri)
    }

    // A picture made into a one-image cover or page template, whichever the New note screen asked for.
    var pendingTemplateKind by remember { mutableStateOf(com.xnotes.core.template.TemplateKind.PAGE) }
    val templateFromImageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) editor.templateFromImage(uri, pendingTemplateKind)
    }

    // A user font (.ttf/.otf), stored + registered by the editor.
    val importFontLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { resolver.openInputStream(uri)?.use { it.readBytes() } }
                .getOrNull()
                ?.let { editor.importFont(it, displayNameOf(resolver, uri)) }
                ?: run { editor.message = context.getString(R.string.err_read_file) }
        }
    }

    // Grant a folder for the in-app explorer (a one-time system folder picker).
    val pickRootLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            runCatching { resolver.takePersistableUriPermission(it, rwFlags) }
            editor.updateBrowseRoot(it.toString())
        }
    }

    /** Open the "Save as" picker for [target], remembering which pane its result belongs to. */
    fun launchSaveAs(target: Editor) {
        savePane = target
        if (target.openIsPdf) createPdfLauncher.launch("${target.title}.pdf") else createLauncher.launch("${target.title}.xnote")
    }

    fun saveOrPrompt() {
        val target = editor.active
        val uri = target.currentUri
        if (uri == null) { launchSaveAs(target); return }
        // The write is off the main thread now, so the Save-As fallback fires from its callback.
        target.saveToThen(uri) { ok -> if (!ok) launchSaveAs(target) }
    }

    // The prompt is about one pane's note, so it asks about — and saves — the pane being acted on.
    fun guarded(target: Editor = editor.active, action: () -> Unit) {
        when {
            // A canvas keeps its own autosave, and dirty/autosaveUri describe the paged buffer
            // underneath it, so asking about those here would prompt over a note nobody is looking at.
            target.canvasOpen -> action()
            target.autosaveUri != null -> action() // autosaved notes are flushed on doc-swap; no prompt
            target.dirty -> guardAction = GuardRequest(target, action)
            else -> action()
        }
    }

    /** Run [action] once every open pane has settled its unsaved changes, prompting one at a time. */
    fun guardedAll(action: () -> Unit) {
        val panes = editor.openPanes
        fun step(i: Int) {
            if (i >= panes.size) action() else guarded(panes[i]) { step(i + 1) }
        }
        step(0)
    }

    // A settings backup written where the user picks, or read and held for the go-ahead to apply it.
    val exportSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { resolver.openOutputStream(uri, "wt")?.use { editor.exportSettings(it) } != null }.getOrDefault(false)
            }
            editor.message = context.getString(if (ok) R.string.settings_exported else R.string.err_export_settings)
        }
    }
    var pendingBackup by remember { mutableStateOf<Editor.SettingsBackup?>(null) }
    val importSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val backup = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { resolver.openInputStream(uri)?.use { editor.readSettingsBackup(it) } }.getOrNull()
            }
            if (backup == null) editor.message = context.getString(R.string.err_import_settings) else pendingBackup = backup
        }
    }

    // A photo the camera app is taking, into a cache file handed to it, for the pane that asked.
    var pendingPhoto by remember { mutableStateOf<Pair<Editor, java.io.File>?>(null) }
    val takePhotoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val (pane, file) = pendingPhoto ?: return@rememberLauncherForActivityResult
        pendingPhoto = null
        scope.launch {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                (if (taken) runCatching { file.readBytes() }.getOrNull() else null).also { file.delete() }
            }
            if (bytes == null || bytes.isEmpty()) return@launch
            if (pane.canvasOpen) pane.infinite.insertImage(bytes) else pane.insertImageAt(bytes, null)
        }
    }

    fun takePhoto(pane: Editor) {
        val file = runCatching {
            val dir = java.io.File(context.cacheDir, "camera").apply { mkdirs() }
            java.io.File(dir, "photo-${System.currentTimeMillis()}.jpg")
        }.getOrNull() ?: return
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        pendingPhoto = pane to file
        try {
            takePhotoLauncher.launch(uri)
        } catch (_: android.content.ActivityNotFoundException) {
            pendingPhoto = null
            pane.message = context.getString(R.string.err_no_camera)
        }
    }

    // An image picked for the infinite canvas: read the bytes and hand them straight over.
    val insertCanvasImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val pending = pendingCanvasInsert; pendingCanvasInsert = null
        if (uri == null || pending == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { resolver.openInputStream(uri)?.use { input -> input.readBytes() } }.getOrNull()
            }
            if (bytes != null) pending.editor.infinite.insertImage(bytes, pending.at)
        }
    }

    val tabs = editor.tabs

    fun startMcqGeneration(request: com.xnotes.platform.AiMcqGenerator.McqRequest) {
        if (request.sources.isEmpty()) return
        if (com.xnotes.platform.AiStudyJobManager.isRunning) {
            editor.message = context.getString(R.string.md_job_already_running)
            return
        }
        val appContext = context.applicationContext
        val aiConfigs = editor.preferences.aiApiConfigs.toList()
        val executionMode = editor.preferences.aiExecutionMode
        hideAiJobDialog = editor.preferences.aiStartInBackground
        minimizeStudyResult = false
        confirmCancelBgPill = false
        scope.launch {
            editor.flushOpenIfMatching(request.sources.map { it.uri })
            val started = launchDetachedMcqGenerationJob(
                appContext = appContext,
                request = request,
                aiConfigs = aiConfigs,
                executionMode = executionMode,
                title = request.title,
            )
            if (!started) editor.message = context.getString(R.string.md_job_already_running)
        }
    }

    fun resumeMcqJob(job: com.xnotes.platform.McqJob) {
        val sources = com.xnotes.platform.AiMcqGenerator.deserializeSources(job.sourcesJson)
        if (sources.isEmpty()) {
            editor.message = context.getString(R.string.mcq_resume_sources_missing)
            return
        }
        startMcqGeneration(
            com.xnotes.platform.AiMcqGenerator.McqRequest(
                jobId = job.jobId,
                title = job.title,
                subjectKey = job.subjectKey,
                mode = job.mode,
                sources = sources,
                extractionMode = com.xnotes.platform.DocumentMarkdownExtractor.ExtractionMode.SMART_HYBRID,
                language = job.language,
            ),
        )
    }

    fun startVisualMarginGeneration(request: com.xnotes.platform.AiVisualMarginGenerator.MarginRequest) {
        if (com.xnotes.platform.AiStudyJobManager.isRunning) {
            editor.message = context.getString(R.string.md_job_already_running)
            return
        }
        val appContext = context.applicationContext
        val aiConfigs = editor.preferences.aiApiConfigs.toList()
        val executionMode = editor.preferences.aiExecutionMode
        hideAiJobDialog = editor.preferences.aiStartInBackground
        minimizeStudyResult = false
        confirmCancelBgPill = false
        val title = com.xnotes.core.util.DocumentKind.stripSuffix(request.source.name)
        scope.launch {
            editor.flushOpenIfMatching(listOf(request.source.uri))
            val started = launchDetachedVisualMarginJob(
                appContext = appContext,
                request = request,
                aiConfigs = aiConfigs,
                executionMode = executionMode,
                title = title,
            )
            if (!started) editor.message = context.getString(R.string.md_job_already_running)
        }
    }

    fun resumeVisualMarginJob(job: com.xnotes.platform.AiMarginJob) {
        val pageRange = if (job.startPage >= 1 && job.endPage >= job.startPage) {
            com.xnotes.platform.DocumentMarkdownExtractor.PageRange(job.startPage, job.endPage)
        } else {
            null
        }
        startVisualMarginGeneration(
            com.xnotes.platform.AiVisualMarginGenerator.MarginRequest(
                jobId = job.jobId,
                source = com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec(
                    uri = job.docUri,
                    name = job.docName,
                ),
                side = job.side,
                marginFraction = job.marginFraction,
                extractionMode = job.extractionMode,
                pageRange = pageRange,
                language = job.language,
                stickyKind = job.stickyKind,
                totalPagesHint = job.totalPages,
            ),
        )
    }

    fun findEditableOpenPaneForDoc(docUri: String): Editor? {
        if (tabs.home) return null
        val candidates = listOfNotNull(editor.active, editor, editor.secondary).distinct()
        return candidates.firstOrNull { pane ->
            if (!pane.noteOpen || pane.canvasOpen || pane.readOnly) return@firstOrNull false
            val openUri = pane.currentOpenSourceSpec()?.uri ?: return@firstOrNull false
            openUri == docUri || editor.isSameDocument(openUri, docUri)
        }
    }

    fun applyVisualMarginToPane(
        pane: Editor,
        job: com.xnotes.platform.AiMarginJob,
        dismissJobId: Long? = null,
    ) {
        if (applyingVisualMargin) return
        applyingVisualMargin = true
        scope.launch {
            val summary = runCatching {
                com.xnotes.platform.AiMarginApplier.applyJobToOpenEditor(
                    context = context,
                    editor = pane,
                    job = job,
                )
            }.getOrNull()
            applyingVisualMargin = false
            marginSetupLaunch = null
            if (dismissJobId != null) {
                minimizeStudyResult = false
                com.xnotes.platform.AiStudyJobManager.dismiss(dismissJobId)
            }
            editor.message = when {
                summary == null -> context.getString(R.string.margin_apply_error)
                summary.appliedPages > 0 && summary.skippedPages > 0 ->
                    context.getString(R.string.margin_applied_with_skipped, summary.appliedPages, summary.skippedPages)
                summary.appliedPages > 0 ->
                    context.getString(R.string.margin_applied_success, summary.appliedPages)
                summary.skippedPages > 0 ->
                    context.getString(R.string.margin_all_skipped, summary.skippedPages)
                else -> context.getString(R.string.margin_apply_error)
            }
        }
    }

    /**
     * The kind of the stored document at [uriStr], read from its file name, falling back to a note
     * for anything unrecognizable. Every place that has to name a copy of that file goes through
     * here: spelling an extension at the call site is how an `.xcanvas` ended up shared as `.xnote`.
     */
    fun kindOf(uriStr: String): com.xnotes.core.util.DocumentKind =
        com.xnotes.core.util.DocumentKind.ofName(displayNameOf(resolver, Uri.parse(uriStr)).orEmpty())
            ?: com.xnotes.core.util.DocumentKind.NOTE

    /** Open a stored file in a tab; with tabs off it takes the place of what was open, asked about first.
     *  Word (.docx) files automatically ensure a sibling `.pdf` copy (leaving the `.docx` untouched) and open that PDF.
     *  Markdown (.md) files open directly in the formatted read-only Markdown + LaTeX reader without creating duplicates. */
    fun openTreeFile(uriStr: String) {
        val kind = kindOf(uriStr)
        if (kind == com.xnotes.core.util.DocumentKind.MARKDOWN) {
            val resolvedName = displayNameOf(resolver, Uri.parse(uriStr)) ?: "Notes.md"
            openMarkdownUri = uriStr
            openMarkdownName = resolvedName
            editor.recordOpenedDocument(uriStr, resolvedName)
            return
        }
        if (kind == com.xnotes.core.util.DocumentKind.DOCX) {
            scope.launch {
                val pdfUri = editor.ensurePdfForDocx(uriStr) ?: return@launch
                if (tabs.enabled) tabs.open(pdfUri) else guardedAll { tabs.openOnly(pdfUri) }
            }
            return
        }
        openMarkdownUri = null
        openMarkdownName = null
        if (tabs.enabled) tabs.open(uriStr) else guardedAll { tabs.openOnly(uriStr) }
    }

    /** Open two picked files together as a split pair, focused on the first. Supports same-file live sync. */
    fun openSplit(firstUri: String, secondUri: String) {
        if (kindOf(firstUri) == com.xnotes.core.util.DocumentKind.MARKDOWN || kindOf(secondUri) == com.xnotes.core.util.DocumentKind.MARKDOWN) {
            editor.message = context.getString(R.string.md_split_unsupported)
            return
        }
        if (kindOf(firstUri) == com.xnotes.core.util.DocumentKind.DOCX || kindOf(secondUri) == com.xnotes.core.util.DocumentKind.DOCX) {
            scope.launch {
                val f = if (kindOf(firstUri) == com.xnotes.core.util.DocumentKind.DOCX) editor.ensurePdfForDocx(firstUri) ?: return@launch else firstUri
                val s = if (editor.isSameDocument(firstUri, secondUri)) f
                else if (kindOf(secondUri) == com.xnotes.core.util.DocumentKind.DOCX) editor.ensurePdfForDocx(secondUri) ?: return@launch else secondUri
                editor.splitRatio = 0.5f
                if (tabs.enabled) tabs.openPair(f, s) else guardedAll { tabs.openPair(f, s, only = true) }
            }
            return
        }
        editor.splitRatio = 0.5f
        if (tabs.enabled) tabs.openPair(firstUri, secondUri) else guardedAll { tabs.openPair(firstUri, secondUri, only = true) }
    }

    /** Open [uri] in the second pane alongside the current primary document (supports same-file sync and .docx). */
    fun openInSecondPane(uri: String) {
        if (kindOf(uri) == com.xnotes.core.util.DocumentKind.MARKDOWN) {
            editor.message = context.getString(R.string.md_split_unsupported)
            return
        }
        if (kindOf(uri) == com.xnotes.core.util.DocumentKind.DOCX) {
            scope.launch {
                val pdfUri = editor.ensurePdfForDocx(uri) ?: return@launch
                editor.splitRatio = 0.5f
                tabs.openInSecondPane(pdfUri)
            }
            return
        }
        editor.splitRatio = 0.5f
        tabs.openInSecondPane(uri)
    }

    /** Closes the tabs [ids], asking about each that would lose edits, shown first so the user sees what is asked about. */
    fun closeTabs(ids: List<Long>) {
        val ask = ids.filter { tabs.needsSaving(it) }
        tabs.close(ids - ask.toSet())
        val first = ask.firstOrNull() ?: return
        tabs.reveal(first) { pane -> guarded(pane) { tabs.close(listOf(first)); closeTabs(ask.drop(1)) } }
    }

    val tabBar = remember { com.xnotes.ui.TabBarState() }

    /** Home, every tab set aside; with tabs off in place of what was open, asked about first. */
    fun goHome() {
        if (tabs.enabled) tabs.showHome() else guardedAll { tabs.closeAll() }
    }

    fun stemOf(uriStr: String): String =
        com.xnotes.core.util.Paths.stem(displayNameOf(resolver, Uri.parse(uriStr)) ?: "Note")

    /** What the export dialog counts for the stored document at [uriStr]: a note's pages, a canvas's items. */
    fun countingOf(uriStr: String): String = ExportProgress.countingFor(kindOf(uriStr))

    // Render a PDF off the main thread into a temp file behind a cancellable progress dialog;
    // only once it finishes does [onReady] run — opening the SAF picker or a share sheet.
    // Dismissing the dialog flips this export's cancel flag, which aborts the page loop AND the
    // write stream, so the half-written temp is discarded. A fresh export first aborts and joins any
    // previous one, so they never overlap. [shareDir] picks the cache subdir: FileProvider only
    // exposes cache/share, so shares render there; plain "save" exports use cache/export.
    fun runPdfExport(
        stem: String,
        shareDir: Boolean,
        counting: String = "page",
        flushUris: List<String> = emptyList(),
        render: (java.io.OutputStream, (Int, Int) -> Unit, () -> Boolean) -> Unit,
        onReady: (java.io.File) -> Unit,
    ) {
        val prevJob = exportJob
        val prevCancel = exportCancel
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        exportCancel = cancel // the dialog's Cancel flips THIS export's flag
        exportProgress = ExportProgress(0, 0, counting) // show the dialog at once; the render fills in the real total
        exportJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // Abort any still-running previous export (its write stream throws on the next buffer) and
            // wait for it to fully unwind before we touch the shared temp dir — no overlapping saves.
            prevCancel?.set(true)
            prevJob?.join()
            if (!cancel.get() && flushUris.isNotEmpty()) {
                editor.flushOpenIfMatching(flushUris)
            }
            val dir = java.io.File(context.cacheDir, if (shareDir) "share" else "export").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() } // keep only the file this export produces
            val temp = java.io.File(dir, "$stem.pdf")
            val err = runCatching {
                java.io.FileOutputStream(temp).use { fo ->
                    // Abort the (otherwise uninterruptible) PdfBox save the moment Cancel is tapped.
                    val o = com.xnotes.platform.CancellableOutputStream(fo) { cancel.get() }
                    render(o, { done, total -> if (!cancel.get()) exportProgress = ExportProgress(done, total, counting) }, { cancel.get() })
                }
            }.exceptionOrNull()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (exportCancel === cancel) exportProgress = null // only the latest export owns the dialog
                when {
                    cancel.get() -> temp.delete()
                    err == null -> onReady(temp)
                    err is com.xnotes.platform.EmptyCanvasPdfException -> {
                        temp.delete()
                        if (exportCancel === cancel) editor.message = context.getString(R.string.canvas_export_pdf_empty)
                    }
                    else -> {
                        temp.delete()
                        if (exportCancel === cancel) editor.message = context.getString(R.string.err_export_pdf)
                    }
                }
            }
        }
    }

    fun exportOpenPaneToPdf(from: Editor) {
        if (from.canvasOpen) {
            if (!com.xnotes.platform.CanvasPdfExporter.hasExportableContent(from.infinite.document)) {
                from.say(context.getString(R.string.canvas_export_pdf_empty))
                return
            }
            runPdfExport(
                from.title,
                shareDir = false,
                counting = "item",
                render = { o, prog, cancel -> from.exportPdf(o, prog, cancel, includeAnnotations = true) },
                onReady = { temp -> pendingExportTemp = temp; savePdfLauncher.launch("${from.title}.pdf") },
            )
            return
        }
        if (from.hasPdf) {
            askPdfAnnotations(context.getString(R.string.export_pdf)) { includeAnnotations ->
                runPdfExport(
                    from.title,
                    shareDir = false,
                    render = { o, prog, cancel -> from.exportPdf(o, prog, cancel, includeAnnotations) },
                    onReady = { temp -> pendingExportTemp = temp; savePdfLauncher.launch("${from.title}.pdf") },
                )
            }
        } else {
            runPdfExport(
                from.title,
                shareDir = false,
                render = { o, prog, cancel -> from.exportPdf(o, prog, cancel, includeAnnotations = true) },
                onReady = { temp -> pendingExportTemp = temp; savePdfLauncher.launch("${from.title}.pdf") },
            )
        }
    }

    fun launchShare(file: java.io.File, stem: String, mime: String) {
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, context.getString(R.string.share_named, stem)))
    }

    fun shareMarkdownFile(file: java.io.File, stem: String) {
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val shared = runCatching { com.xnotes.platform.ShareFiles.markdown(context, file, stem) }.getOrNull()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (shared == null || runCatching { launchShare(shared, stem, "text/markdown") }.isFailure) {
                    editor.message = context.getString(R.string.md_result_err_share)
                }
            }
        }
    }

    fun shareMcqPdf(title: String, subject: String?, questions: List<com.xnotes.platform.McqQuestion>) {
        if (questions.isEmpty()) return
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val tmp = runCatching { java.io.File.createTempFile("mcq_export_", ".pdf", context.cacheDir) }.getOrNull()
            val shared = try {
                if (tmp == null) null
                else {
                    com.xnotes.platform.McqPdfExporter.exportToPdfFile(title, subject, questions, tmp)
                    com.xnotes.platform.ShareFiles.pdf(context, tmp, title)
                }
            } catch (_: Throwable) {
                null
            } finally {
                tmp?.delete()
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (shared == null || runCatching { launchShare(shared, title, "application/pdf") }.isFailure) {
                    editor.message = context.getString(R.string.mcq_pdf_err_share)
                }
            }
        }
    }

    fun saveMcqPdfToWorkspace(title: String, subject: String?, questions: List<com.xnotes.platform.McqQuestion>) {
        if (questions.isEmpty()) return
        scope.launch {
            val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val tmp = runCatching { java.io.File.createTempFile("mcq_save_", ".pdf", context.cacheDir) }.getOrNull()
                    ?: return@withContext null
                try {
                    com.xnotes.platform.McqPdfExporter.exportToPdfFile(title, subject, questions, tmp)
                    editor.saveRawPdfToCurrentFolder(title, tmp)
                } catch (_: Throwable) {
                    null
                } finally {
                    tmp.delete()
                }
            }
            editor.message = if (saved != null) {
                context.getString(R.string.mcq_pdf_saved, saved.second)
            } else {
                context.getString(R.string.mcq_pdf_err_save)
            }
        }
    }

    fun startMarkdownExtraction(
        sources: List<com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec>,
        mode: com.xnotes.platform.DocumentMarkdownExtractor.ExtractionMode,
        pageRange: com.xnotes.platform.DocumentMarkdownExtractor.PageRange? = null,
    ) {
        if (sources.isEmpty()) return
        if (com.xnotes.platform.AiStudyJobManager.isRunning) {
            editor.message = context.getString(R.string.md_job_already_running)
            return
        }
        val title = if (sources.size == 1) {
            com.xnotes.core.util.DocumentKind.stripSuffix(sources[0].name)
        } else {
            context.getString(R.string.md_merge_title, sources.size)
        }
        val appContext = context.applicationContext
        val configs = editor.preferences.aiApiConfigs.toList()
        val initialPhase = context.getString(R.string.preparing)
        val alreadyRunningMsg = context.getString(R.string.md_job_already_running)
        hideAiJobDialog = editor.preferences.aiStartInBackground
        minimizeStudyResult = false
        confirmCancelBgPill = false
        // Item 15 (2 GB RAM): Flush dirty open docs BEFORE starting AiStudyJobManager so the
        // long-lived applicationScope lambda captures ZERO references to Editor or Activity!
        scope.launch {
            editor.flushOpenIfMatching(sources.map { it.uri })
            val started = launchDetachedMarkdownExtractionJob(
                appContext = appContext,
                sources = sources,
                mode = mode,
                pageRange = pageRange,
                aiConfigs = configs,
                title = title,
                initialPhase = initialPhase,
            )
            if (!started) {
                editor.message = alreadyRunningMsg
            }
        }
    }

    fun startStudyGeneration(request: com.xnotes.platform.AiStudyGenerator.StudyRequest) {
        if (request.sources.isEmpty() && request.preExtractedReport == null) return
        // Item 8: Remember the user's chosen StudyOutputKind across sessions.
        if (editor.preferences.lastStudyOutputKind != request.outputKind.id) {
            editor.applyHomePreferences(editor.preferences.copy(lastStudyOutputKind = request.outputKind.id))
        }
        if (com.xnotes.platform.AiStudyJobManager.isRunning) {
            editor.message = context.getString(R.string.md_job_already_running)
            return
        }
        val title = when {
            request.sources.size == 1 -> com.xnotes.core.util.DocumentKind.stripSuffix(request.sources[0].name)
            request.preExtractedReport != null -> request.preExtractedReport.title
            else -> context.getString(R.string.study_options_multi_title, request.sources.size)
        }
        val appContext = context.applicationContext
        val prefsNow = editor.preferences
        val aiConfigs = prefsNow.aiApiConfigs.toList()
        val execMode = prefsNow.aiExecutionMode
        val initialPhase = context.getString(R.string.preparing)
        val alreadyRunningMsg = context.getString(R.string.md_job_already_running)
        hideAiJobDialog = editor.preferences.aiStartInBackground
        minimizeStudyResult = false
        confirmCancelBgPill = false
        // Item 15 (2 GB RAM): Flush dirty open docs BEFORE starting AiStudyJobManager so the
        // long-lived applicationScope lambda captures ZERO references to Editor or Activity!
        scope.launch {
            if (request.preExtractedReport == null) {
                editor.flushOpenIfMatching(request.sources.map { it.uri })
            }
            val started = launchDetachedStudyGenerationJob(
                appContext = appContext,
                request = request,
                aiConfigs = aiConfigs,
                executionMode = execMode,
                title = title,
                initialPhase = initialPhase,
            )
            if (!started) {
                editor.message = alreadyRunningMsg
            }
        }
    }

    /**
     * Bring the pages of the PDFs among [uris] level with their notes, behind the export dialog
     * when any is behind, then run [then] off the main thread: what leaves xnotes as a PDF shows
     * what the note holds. Cancelling the dialog, or an export that fails, stops short of [then].
     */
    fun freshenThen(uris: List<String>, then: suspend () -> Unit) {
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val behind = uris.filter { runCatching { editor.pdfNeedsExport(it) }.getOrDefault(false) }
            var level = true
            if (behind.isNotEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    exportCancel = cancel
                    exportProgress = ExportProgress(0, -1, "page")
                }
                for (u in behind) {
                    if (cancel.get()) break
                    val shown = { f: Float -> if (!cancel.get()) exportProgress = ExportProgress((f * 1000).toInt().coerceIn(0, 999), -1, "page") }
                    level = editor.freshenPdf(u, shown) { cancel.get() } && level
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (exportCancel === cancel) exportProgress = null
                }
            }
            when {
                cancel.get() -> Unit
                !level -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { editor.message = context.getString(R.string.err_share_note) }
                else -> then()
            }
        }
    }

    fun shareFile(uriStr: String, asPdf: Boolean, includeAnnotations: Boolean = true) {
        val stem = stemOf(uriStr)
        // A PDF goes out as the file it is when annotations are included (its pages drawn again
        // first when behind its note); without annotations we export the clean original PDF.
        if (kindOf(uriStr) == com.xnotes.core.util.DocumentKind.PDF) {
            if (!includeAnnotations) {
                runPdfExport(stem, shareDir = true, counting = countingOf(uriStr),
                    render = { o, prog, cancel -> editor.exportFileToPdf(uriStr, o, prog, cancel, includeAnnotations = false) },
                    onReady = { temp -> runCatching { launchShare(temp, stem, "application/pdf") }.onFailure { editor.message = context.getString(R.string.err_share_note) } })
                return
            }
            freshenThen(listOf(uriStr)) {
                val file = runCatching {
                    val dir = java.io.File(context.cacheDir, "share").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    java.io.File(dir, "$stem.pdf").also { f -> java.io.FileOutputStream(f).use { o -> editor.copyFileTo(uriStr, o) } }
                }.getOrNull()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (file == null || runCatching { launchShare(file, stem, "application/pdf") }.isFailure) {
                        editor.message = context.getString(R.string.err_share_note)
                    }
                }
            }
            return
        }
        if (asPdf) {
            // Render with progress, then share the finished PDF (writes into cache/share for FileProvider).
            runPdfExport(stem, shareDir = true, counting = countingOf(uriStr), flushUris = listOf(uriStr),
                render = { o, prog, cancel -> editor.exportFileToPdf(uriStr, o, prog, cancel, includeAnnotations) },
                onReady = { temp -> runCatching { launchShare(temp, stem, "application/pdf") }.onFailure { editor.message = context.getString(R.string.err_share_note) } })
        } else {
            // Sharing the bundle itself is just a fast byte copy — flush any open edits first.
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                editor.flushOpenIfMatching(listOf(uriStr))
                val file = runCatching {
                    val dir = java.io.File(context.cacheDir, "share").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() } // keep only the file we're about to share
                    val kind = kindOf(uriStr)
                    java.io.File(dir, "$stem${kind.suffix}").also { f ->
                        java.io.FileOutputStream(f).use { o -> editor.copyFileTo(uriStr, o) }
                    }
                }.getOrNull()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    val kind = kindOf(uriStr)
                    val shareMime = when (kind) {
                        com.xnotes.core.util.DocumentKind.DOCX -> DOCX_MIME
                        com.xnotes.core.util.DocumentKind.MARKDOWN -> "text/markdown"
                        else -> "application/octet-stream"
                    }
                    if (file == null || runCatching { launchShare(file, stem, shareMime) }.isFailure) {
                        editor.message = context.getString(R.string.err_share_note)
                    }
                }
            }
        }
    }

    // Share several stored files at once, each as the bundle it is (no PDF render for a batch).
    fun shareFiles(uris: List<String>) {
        if (uris.isEmpty()) return
        // The PDFs among them have their pages drawn again first, where they are behind.
        freshenThen(uris) {
            val intent = runCatching {
                val dir = java.io.File(context.cacheDir, "share").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val auth = "${context.packageName}.fileprovider"
                val taken = HashSet<String>()
                val out = ArrayList<Uri>()
                var allPdf = true
                for (u in uris) {
                    val stem = stemOf(u)
                    val kind = kindOf(u)
                    if (kind != com.xnotes.core.util.DocumentKind.PDF) allPdf = false
                    val suffix = kind.suffix
                    var name = "$stem$suffix"
                    var n = 2
                    while (!taken.add(name.lowercase())) name = "$stem (${n++})$suffix"
                    val file = java.io.File(dir, name)
                    java.io.FileOutputStream(file).use { o -> editor.copyFileTo(u, o) }
                    out.add(androidx.core.content.FileProvider.getUriForFile(context, auth, file))
                }
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = if (allPdf) "application/pdf" else "application/octet-stream"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, out)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }.getOrNull()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (intent != null) context.startActivity(Intent.createChooser(intent, context.resources.getQuantityString(R.plurals.share_n_notes, uris.size, uris.size))) else editor.message = context.getString(R.string.err_share_notes)
            }
        }
    }

    // Share the selected side-panel pages: as one PDF, or as one/many PNGs (ACTION_SEND_MULTIPLE).
    fun sharePages(from: Editor, pages: List<Int>, asPdf: Boolean) {
        if (pages.isEmpty()) return
        val stem = from.title
        if (asPdf) {
            askPdfAnnotations(context.getString(R.string.share_note)) { includeAnnotations ->
                runPdfExport(stem, shareDir = true,
                    render = { o, prog, cancel -> from.exportPagesToPdf(pages, o, prog, cancel, includeAnnotations) },
                    onReady = { temp -> runCatching { launchShare(temp, stem, "application/pdf") }.onFailure { editor.message = context.getString(R.string.err_share_pages) } })
            }
            return
        }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val auth = "${context.packageName}.fileprovider"
            val intent = runCatching {
                val dir = java.io.File(context.cacheDir, "share").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val uris = ArrayList<Uri>()
                for (index in pages) {
                    val png = from.pageImagePng(index) ?: continue
                    val file = java.io.File(dir, "%s-p%02d.png".format(stem, index + 1))
                    java.io.FileOutputStream(file).use { it.write(png) }
                    uris.add(androidx.core.content.FileProvider.getUriForFile(context, auth, file))
                }
                when {
                    uris.isEmpty() -> null
                    uris.size == 1 -> Intent(Intent.ACTION_SEND).apply { type = "image/png"; putExtra(Intent.EXTRA_STREAM, uris[0]); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    else -> Intent(Intent.ACTION_SEND_MULTIPLE).apply { type = "image/png"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                }
            }.getOrNull()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (intent != null) context.startActivity(Intent.createChooser(intent, context.getString(R.string.share_named, stem))) else editor.message = context.getString(R.string.err_share_pages)
            }
        }
    }

    fun savePagesAsPdf(from: Editor, pages: List<Int>) {
        if (pages.isEmpty()) return
        askPdfAnnotations(context.getString(R.string.export_pdf)) { includeAnnotations ->
            runPdfExport(from.title, shareDir = false,
                render = { o, prog, cancel -> from.exportPagesToPdf(pages, o, prog, cancel, includeAnnotations) },
                onReady = { temp -> pendingExportTemp = temp; savePdfLauncher.launch("${from.title}.pdf") })
        }
    }

    // One page -> a single PNG (CreateDocument); several -> a folder the user picks (one PNG per page).
    fun savePagesAsImages(from: Editor, pages: List<Int>) {
        if (pages.isEmpty()) return
        pendingExportPages = PendingPages(from, pages)
        if (pages.size == 1) savePageImageLauncher.launch("%s-p%02d.png".format(from.title, pages[0] + 1))
        else savePagesImagesTreeLauncher.launch(null)
    }

    // Every shortcut acts on the focused pane, so the same KeyActions serve both of them.
    editor.keyActions = remember {
        Editor.KeyActions(
            newNote = { guarded { editor.active.newNote() } },
            open = { backstageView = com.xnotes.ui.BackstageView.HOME; goHome() },
            save = { saveOrPrompt() },
            saveAs = { launchSaveAs(editor.active) },
            exportPdf = { exportOpenPaneToPdf(editor.active) },
            preferences = { backstageView = com.xnotes.ui.BackstageView.PREFERENCES; goHome() },
            fullscreen = onToggleFullscreen,
        )
    }

    // A window over this screen that shows messages itself takes them while it is open.
    LaunchedEffect(editor.message, editor.messageHosts) {
        if (editor.messageHosts == 0) editor.showMessage(snackbar)
    }
    // The second pane raises its own messages; surface them through the same snackbar.
    val secondaryMessage = editor.secondary?.message
    val secondaryHosts = editor.secondary?.messageHosts ?: 0
    LaunchedEffect(secondaryMessage, secondaryHosts) {
        if (secondaryMessage != null && secondaryHosts == 0) {
            snackbar.showSnackbar(secondaryMessage)
            editor.secondary?.message = null
        }
    }

    // A PDF or markdown file opened from another app ("Open with"/Share): set up a pending import
    // and land on the backstage so its name dialog appears, exactly like the in-app "Import PDF"
    // button. With no folder chosen yet, fall back to App storage so the explorer renders and the
    // note autosaves. A markdown file becomes a new note whose text it is.
    LaunchedEffect(importUri) {
        val src = importUri ?: return@LaunchedEffect
        onImportConsumed() // consume once; the body has no suspend point so it runs to completion
        val name = displayNameOf(resolver, src)
        val mime = runCatching { resolver.getType(src) }.getOrNull()
        val ext = name?.substringAfterLast('.', "")?.lowercase()
        val markdown = mime in MARKDOWN_TYPES || ext in MARKDOWN_EXTENSIONS
        val docx = mime in DOCX_TYPES || ext == "docx"
        val stem = com.xnotes.core.util.Paths.stem(name ?: "Document")
        if (editor.browseRoot == null) editor.useInternalStorage()
        editor.requestImport(stem, src.toString(), markdown = markdown, docx = docx, fromExternal = true)
        backstageView = com.xnotes.ui.BackstageView.HOME
        goHome()
    }

    // In fullscreen the window runs edge to edge and the swipe-in system bars are transient, so
    // zero the content insets: otherwise their inset animates 0 -> N -> 0 and resizes the canvas,
    // forcing a re-render every time the bars hide. Non-fullscreen keeps the normal bar insets.
    // A DOCKED keyboard lifts only the open panes (the bottom format bar rides right above it) and
    // the snackbar; Home stays put and the keyboard slides over it. A floating keyboard reports no
    // inset. Insets are consumed below so inner imePadding only adds what the bars don't cover.
    val contentInsets = if (fullscreen) WindowInsets(0, 0, 0, 0) else WindowInsets.systemBars
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar, Modifier.windowInsetsPadding(WindowInsets.ime.exclude(contentInsets))) },
        contentWindowInsets = contentInsets,
    ) { inner ->
        // Preferences reach these from Home and from the tray's sheet over a note.
        val importCodeTheme = { importCodeThemeLauncher.launch(arrayOf("*/*")) }
        val importFont = { importFontLauncher.launch(arrayOf("*/*")) }
        val backup = { export: Boolean ->
            if (export) exportSettingsLauncher.launch("xnotes-settings-${java.time.LocalDate.now()}.zip")
            else importSettingsLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
        }
        Box(modifier = Modifier.fillMaxSize().padding(inner).consumeWindowInsets(contentInsets)) {
            // BASE LAYER: backstage is the root of the stack — always present underneath.
            com.xnotes.ui.Backstage(
                editor = editor,
                view = backstageView,
                onSelectView = { backstageView = it },
                onExitApp = { (context as? android.app.Activity)?.finish() },
                onImportCodeTheme = importCodeTheme,
                onImportFont = importFont,
                onBackup = backup,
                onImportPdf = {
                    importPdfLauncher.launch(arrayOf("application/pdf", DOCX_MIME, "text/markdown", "text/x-markdown", "text/plain"))
                },
                onOpenFile = { uri -> openTreeFile(uri) },
                onPickRoot = { pickRootLauncher.launch(null) },
                // A PDF can be shared with or without annotations; a note/canvas first chooses format.
                onShareFile = { uri ->
                    if (kindOf(uri) == com.xnotes.core.util.DocumentKind.PDF) {
                        askPdfAnnotations(context.getString(R.string.share_note)) { includeAnnotations ->
                            shareFile(uri, asPdf = true, includeAnnotations = includeAnnotations)
                        }
                    } else {
                        pendingShareUri = uri
                        showShareChooser = true
                    }
                },
                onSaveCopyFile = { uri -> pendingSaveCopyUri = uri; saveCopyLauncher.launch("${stemOf(uri)}${kindOf(uri).suffix}") },
                onExportFilePdf = { uri ->
                    val k = kindOf(uri)
                    if (k == com.xnotes.core.util.DocumentKind.DOCX ||
                        k == com.xnotes.core.util.DocumentKind.MARKDOWN ||
                        k == com.xnotes.core.util.DocumentKind.CANVAS
                    ) {
                        runPdfExport(stemOf(uri), shareDir = false, counting = countingOf(uri), flushUris = listOf(uri),
                            render = { o, prog, cancel -> editor.exportFileToPdf(uri, o, prog, cancel, includeAnnotations = true) },
                            onReady = { temp -> pendingExportTemp = temp; savePdfLauncher.launch("${stemOf(uri)}.pdf") })
                    } else {
                        askPdfAnnotations(context.getString(R.string.export_pdf)) { includeAnnotations ->
                            runPdfExport(stemOf(uri), shareDir = false, counting = countingOf(uri), flushUris = listOf(uri),
                                render = { o, prog, cancel -> editor.exportFileToPdf(uri, o, prog, cancel, includeAnnotations) },
                                onReady = { temp -> pendingExportTemp = temp; savePdfLauncher.launch("${stemOf(uri)}.pdf") })
                        }
                    }
                },
                onOpenSplit = { first, second -> guardedAll { openSplit(first, second) } },
                onShareFiles = { uris -> shareFiles(uris) },
                onOpenBeside = { uri ->
                    if (kindOf(uri) == com.xnotes.core.util.DocumentKind.MARKDOWN) {
                        null
                    } else {
                        val first = tabs.strip.current?.let { tabs[it]?.uri }
                        when {
                            first == null -> null
                            editor.isSameDocument(first, uri) -> { { openSplit(first, uri) } }
                            tabs.enabled -> { { tabs.openBeside(uri) } }
                            else -> { { openSplit(first, uri) } }
                        }
                    }
                },
                onExportPdfs = { picked, name, onStarted ->
                    val lone = com.xnotes.ui.lonePdf(picked)
                    if (lone != null && com.xnotes.core.util.DocumentKind.ofName(lone.name) == com.xnotes.core.util.DocumentKind.CANVAS) {
                        onStarted()
                        runPdfExport(
                            com.xnotes.core.util.DocumentKind.stripSuffix(lone.name),
                            shareDir = false,
                            counting = "item",
                            flushUris = listOf(lone.documentUri),
                            render = { o, prog, cancel -> editor.exportFileToPdf(lone.documentUri, o, prog, cancel, includeAnnotations = true) },
                            onReady = { temp ->
                                pendingExportTemp = temp
                                savePdfLauncher.launch("${com.xnotes.core.util.DocumentKind.stripSuffix(lone.name)}.pdf")
                            },
                        )
                    } else {
                        askPdfAnnotations(context.getString(R.string.export_pdf)) { includeAnnotations ->
                            pendingPdfs = PendingPdfs(picked, onStarted, includeAnnotations)
                            if (lone != null) exportPdfLauncher.launch("${com.xnotes.core.util.DocumentKind.stripSuffix(lone.name)}.pdf")
                            else exportZipLauncher.launch("$name.zip")
                        }
                    }
                },
                onImportTemplate = { importTemplateLauncher.launch(arrayOf("*/*")) },
                onTemplateFromImage = { kind ->
                    pendingTemplateKind = kind
                    templateFromImageLauncher.launch(arrayOf("image/*"))
                },
                onExportMarkdown = { entries ->
                    val specs = entries.filterNot { it.isDir }.map {
                        com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec(
                            uri = it.documentUri,
                            name = it.name,
                            size = it.size,
                            modified = it.modified,
                            parentDocId = it.parentDocId.ifBlank { null },
                        )
                    }
                    if (specs.isNotEmpty()) mdExportLaunch = com.xnotes.ui.MarkdownExportLaunch(specs)
                },
                onAiStudy = { entries ->
                    val specs = entries.filterNot { it.isDir }.map {
                        com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec(
                            uri = it.documentUri,
                            name = it.name,
                            size = it.size,
                            modified = it.modified,
                            parentDocId = it.parentDocId.ifBlank { null },
                        )
                    }
                    if (specs.isNotEmpty()) studyDialogLaunch = com.xnotes.ui.StudyDialogLaunch(specs)
                },
                onMcqExam = { entries, subjectKey ->
                    val specs = entries.filterNot { it.isDir }.map {
                        com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec(
                            uri = it.documentUri, name = it.name, size = it.size, modified = it.modified,
                            parentDocId = it.parentDocId.ifBlank { null },
                        )
                    }
                    if (specs.isNotEmpty()) mcqSetupLaunch = McqSetupLaunch(specs, subjectKey)
                },
                onOpenMcqHub = { showMcqHub = true },
            )

            // TOP LAYER: the open panes (toolbar + canvas each), pushed over backstage. Back acts on
            // the focused pane; its handlers live here so — composed after backstage — they win while
            // a note is open.
            val focused = editor.active
            if (focused.noteOpen && !tabs.home) {
                val canvasEditing = focused.canvasOpen && focused.infinite.editingField != null
                // While a text box or canvas label is open, Back commits-or-dismisses it (and hides the keyboard).
                BackHandler(enabled = focused.editingField != null || canvasEditing) {
                    if (canvasEditing) focused.infinite.commitText() else focused.commitText()
                }
                // A live flow caret session ends first (flushing its typing burst).
                BackHandler(enabled = focused.flowEditingActive) { focused.flowText.endSession() }
                // Otherwise Back goes Home, setting every tab aside; with tabs off it closes that pane, asking about unsaved edits.
                BackHandler(enabled = focused.editingField == null && !canvasEditing && !focused.flowEditingActive) {
                    if (tabs.enabled) tabs.showHome() else guarded(focused) { tabs.tabIn(focused)?.let { tabs.close(listOf(it.id)) } }
                }
            }

            val actions = PaneActions(
                fullscreen = fullscreen,
                onToggleFullscreen = onToggleFullscreen,
                onOpenBackstage = {
                    backstageView = com.xnotes.ui.BackstageView.HOME
                    goHome()
                },
                // The pane's ✕ takes its tab out of the split; for same-file sync it cleanly detaches the mirror.
                onClosePane = { pane ->
                    if (editor.isSameFileSplit) {
                        editor.detachSameFileMirror(keepSecondaryViewport = pane.pane == com.xnotes.ui.Pane.PRIMARY)
                    } else if (tabs.enabled) {
                        tabs.separatePane(pane)
                    } else {
                        guarded(pane) { tabs.tabIn(pane)?.let { tabs.close(listOf(it.id)) } }
                    }
                },
                onOpenSameFileSplit = { tabs.openSameFileSplit() },
                onOpenSecondFile = { uri -> openInSecondPane(uri) },
                onSwapSplitPanes = { editor.swapSplitPanes() },
                onCloseSecondPane = {
                    val sec = editor.secondary
                    if (editor.isSameFileSplit) {
                        editor.detachSameFileMirror(keepSecondaryViewport = false)
                    } else if (sec != null) {
                        if (tabs.enabled) tabs.separatePane(sec)
                        else guarded(sec) { tabs.tabIn(sec)?.let { tabs.close(listOf(it.id)) } }
                    }
                },
                onInsertImage = { pane, at ->
                    pendingInsert = PendingInsert(pane, at)
                    insertImageLauncher.launch(arrayOf("image/*"))
                },
                onInsertCanvasImage = { pane, at ->
                    pendingCanvasInsert = PendingInsert(pane, at)
                    insertCanvasImageLauncher.launch(arrayOf("image/*"))
                },
                onTakePhoto = { pane -> takePhoto(pane) },
                onShareImage = { file ->
                    runCatching { launchShare(file, file.nameWithoutExtension, "image/png") }
                        .onFailure { editor.message = context.getString(R.string.err_share_image) }
                },
                onOpenFile = { _, uri -> openTreeFile(uri) },
                onAddStickers = { addStickersLauncher.launch(arrayOf("image/*")) },
                onInsertAudio = { pane ->
                    pendingAudioPane = pane
                    attachAudioLauncher.launch(arrayOf("audio/*", "application/ogg"))
                },
                onSaveAudio = { pane, item ->
                    pendingSaveAudio = pane to item
                    saveAudioLauncher.launch(audioFileName(item))
                },
                onShareAudio = { pane, item ->
                    scope.launch {
                        val shared = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            runCatching {
                                val dir = java.io.File(context.cacheDir, "share").apply { mkdirs() }
                                java.io.File(dir, audioFileName(item)).also { item.audio.file.copyTo(it, overwrite = true) }
                            }.getOrNull()
                        }
                        if (shared == null) pane.say(context.getString(R.string.err_share_audio))
                        else runCatching { launchShare(shared, item.name, audioMime(item.audio.ext)) }.onFailure { pane.say(context.getString(R.string.err_share_audio)) }
                    }
                },
                onRecordAudio = { pane ->
                    val mic = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    val wanted = buildList {
                        if (!mic) add(android.Manifest.permission.RECORD_AUDIO)
                        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                            androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) !=
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                        ) add(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                    if (mic && wanted.isEmpty()) {
                        pane.startRecording()
                    } else if (mic && !askedNotifications) {
                        askedNotifications = true
                        pendingRecordPane = pane
                        recordPermissions.launch(arrayOf(android.Manifest.permission.RECORD_AUDIO) + wanted)
                    } else if (mic) {
                        pane.startRecording()
                    } else {
                        pendingRecordPane = pane
                        recordPermissions.launch(wanted.toTypedArray())
                    }
                },
                onImportTemplate = { importTemplateLauncher.launch(arrayOf("*/*")) },
                onTemplateFromImage = { kind ->
                    pendingTemplateKind = kind
                    templateFromImageLauncher.launch(arrayOf("image/*"))
                },
                onSharePages = { pane, pages, asPdf -> sharePages(pane, pages, asPdf) },
                onSavePagesAsPdf = { pane, pages -> savePagesAsPdf(pane, pages) },
                onSavePagesAsImages = { pane, pages -> savePagesAsImages(pane, pages) },
                onInsertPdf = { pane, after ->
                    pendingPdfInsert = PendingPdfInsert(pane, after)
                    insertPdfLauncher.launch(arrayOf("application/pdf"))
                },
                onExportMarkdown = { pane ->
                    val spec = pane.currentOpenSourceSpec()
                    if (spec == null) {
                        pane.say(context.getString(R.string.md_err_no_open_file))
                    } else {
                        val pageInfo = pane.currentOpenPageInfo()
                        mdExportLaunch = com.xnotes.ui.MarkdownExportLaunch(
                            sources = listOf(spec),
                            currentPage1Based = pageInfo?.first,
                            totalPages = pageInfo?.second,
                        )
                    }
                },
                onExportPdf = { pane -> exportOpenPaneToPdf(pane) },
                onAiStudy = { pane ->
                    val spec = pane.currentOpenSourceSpec()
                    if (spec == null) {
                        pane.say(context.getString(R.string.md_err_no_open_file))
                    } else {
                        val pageInfo = pane.currentOpenPageInfo()
                        studyDialogLaunch = com.xnotes.ui.StudyDialogLaunch(
                            sources = listOf(spec),
                            currentPage1Based = pageInfo?.first,
                            totalPages = pageInfo?.second,
                        )
                    }
                },
                onMcqExam = { pane ->
                    val spec = pane.currentOpenSourceSpec()
                    if (spec == null) {
                        pane.say(context.getString(R.string.md_err_no_open_file))
                    } else {
                        val pageInfo = pane.currentOpenPageInfo()
                        mcqSetupLaunch = McqSetupLaunch(
                            sources = listOf(spec),
                            subjectKey = spec.parentDocId ?: com.xnotes.core.util.DocumentKind.stripSuffix(spec.name),
                            currentPage1Based = pageInfo?.first,
                            totalPages = pageInfo?.second,
                        )
                    }
                },
                onAiVisualMargin = { pane ->
                    val spec = pane.currentOpenSourceSpec()
                    if (spec == null || pane.canvasOpen || pane.readOnly) {
                        pane.say(context.getString(R.string.margin_err_no_open_paged_file))
                    } else {
                        val pageInfo = pane.currentOpenPageInfo()
                        marginSetupLaunch = MarginSetupLaunch(
                            source = spec,
                            currentPage1Based = pageInfo?.first,
                            totalPages = pageInfo?.second,
                        )
                    }
                },
                onQuickAskAi = { pane, capture ->
                    val insertableCapture = capture.copy(canInsertNote = capture.canInsertNote && !pane.readOnly)
                    quickAskSession = pane to com.xnotes.ui.QuickAskSessionState(insertableCapture)
                },
            )
            if (!tabs.home && (editor.noteOpen || editor.secondary?.noteOpen == true)) {
                val keepAwake = remember(editor.prefsVersion) { editor.preferences.keepScreenOn }
                val window = androidx.compose.ui.platform.LocalView.current
                DisposableEffect(keepAwake) {
                    window.keepScreenOn = keepAwake
                    onDispose { window.keepScreenOn = false }
                }
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        if (com.xnotes.ui.stripShown(tabs, editor.tray)) com.xnotes.ui.TabBar(editor, tabBar, onClose = ::closeTabs)
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            CompositionLocalProvider(
                                com.xnotes.ui.LocalClosePaneLabel provides if (tabs.enabled) R.string.tab_out_of_split else R.string.close_pane,
                            ) { SplitHost(editor, actions) }
                        }
                    }
                    if (com.xnotes.ui.stripShown(tabs, editor.tray)) com.xnotes.ui.TabDragLayer(editor, tabBar)
                    if (editor.tray.preferencesOpen) {
                        com.xnotes.ui.PreferencesSheet(
                            editor,
                            top = if (com.xnotes.ui.stripShown(tabs, editor.tray)) com.xnotes.ui.STRIP_H else 0.dp,
                            onImportCodeTheme = importCodeTheme,
                            onImportFont = importFont,
                            onBackup = backup,
                        )
                    }
                }
            }
            val mdReaderUri = openMarkdownUri
            if (mdReaderUri != null) {
                val mdTarget = com.xnotes.ui.MarkdownReaderTarget(
                    uri = mdReaderUri,
                    name = openMarkdownName ?: displayNameOf(resolver, Uri.parse(mdReaderUri)) ?: "Notes.md",
                )
                com.xnotes.ui.MarkdownReaderScreen(
                    editor = editor,
                    target = mdTarget,
                    busyAction = mdReaderBusy,
                    onClose = {
                        openMarkdownUri = null
                        openMarkdownName = null
                    },
                    onConvertToXnote = { uri ->
                        if (!mdReaderBusy) {
                            mdReaderBusy = true
                            scope.launch {
                                val created = editor.convertMarkdownFileToNote(uri)
                                mdReaderBusy = false
                                if (created != null) {
                                    val (noteUri, noteName) = created
                                    editor.message = context.getString(R.string.md_viewer_converted_xnote, noteName)
                                    openMarkdownUri = null
                                    openMarkdownName = null
                                    openTreeFile(noteUri)
                                } else {
                                    editor.message = context.getString(R.string.md_viewer_err_convert)
                                }
                            }
                        }
                    },
                    onSaveAsPdf = { stem, markdown ->
                        if (!mdReaderBusy) {
                            mdReaderBusy = true
                            scope.launch {
                                val saved = runCatching {
                                    val parentId = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        editor.parentFolderDocIdFor(mdReaderUri)
                                    }
                                    val doc = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                        editor.buildSummaryDocument(markdown)
                                    }
                                    editor.saveStudyDocumentAsPdf(stem, doc, targetParentDocId = parentId)
                                }.getOrNull()
                                mdReaderBusy = false
                                editor.message = if (saved != null) {
                                    context.getString(R.string.study_saved_pdf, saved.second)
                                } else {
                                    context.getString(R.string.study_err_save_pdf)
                                }
                            }
                        }
                    },
                    onAiStudy = { uri, name ->
                        scope.launch {
                            val parentId = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                editor.parentFolderDocIdFor(uri)
                            }
                            studyDialogLaunch = com.xnotes.ui.StudyDialogLaunch(
                                sources = listOf(
                                    com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec(
                                        uri = uri,
                                        name = name,
                                        parentDocId = parentId,
                                    ),
                                ),
                            )
                        }
                    },
                    onShare = { uri -> shareFile(uri, asPdf = false) },
                )
            }
            val bgAiJob = com.xnotes.platform.AiStudyJobManager.state.collectAsState().value
            val showRunningPill = bgAiJob is com.xnotes.platform.AiStudyJobManager.AiJobState.Running && hideAiJobDialog
            val showReadyPill = bgAiJob is com.xnotes.platform.AiStudyJobManager.AiJobState.Completed &&
                (bgAiJob.payload is com.xnotes.platform.AiStudyGenerator.StudyResult ||
                    bgAiJob.payload is com.xnotes.platform.DocumentMarkdownExtractor.ExtractionReport ||
                    bgAiJob.payload is com.xnotes.platform.McqJob ||
                    bgAiJob.payload is com.xnotes.platform.AiVisualMarginGenerator.MarginGenerationResult) &&
                minimizeStudyResult
            if (showRunningPill || showReadyPill) {
                com.xnotes.ui.DraggableAiPillHost(
                    savedFracX = aiPillFracX,
                    savedFracY = aiPillFracY,
                    onPositionChange = { fx, fy -> aiPillFracX = fx; aiPillFracY = fy },
                ) { isTapAllowed ->
                    if (showRunningPill) {
                        com.xnotes.ui.AiStudyBackgroundPill(
                            state = bgAiJob as com.xnotes.platform.AiStudyJobManager.AiJobState.Running,
                            onClick = { if (isTapAllowed()) hideAiJobDialog = false },
                            onRequestCancel = { if (isTapAllowed()) confirmCancelBgPill = true },
                        )
                    } else if (showReadyPill) {
                        val completed = bgAiJob as com.xnotes.platform.AiStudyJobManager.AiJobState.Completed
                        val readyTitle = when (completed.payload) {
                            is com.xnotes.platform.DocumentMarkdownExtractor.ExtractionReport ->
                                stringResource(R.string.md_result_title)
                            is com.xnotes.platform.McqJob ->
                                stringResource(R.string.mcq_result_ready_pill)
                            is com.xnotes.platform.AiVisualMarginGenerator.MarginGenerationResult ->
                                stringResource(R.string.margin_result_ready_pill)
                            else -> stringResource(R.string.study_result_ready_pill)
                        }
                        com.xnotes.ui.AiStudyResultReadyPill(
                            title = readyTitle,
                            onClick = { if (isTapAllowed()) minimizeStudyResult = false },
                        )
                    }
                }
            }
        }
    }
    // A PDF another app has written to since xnotes last did: which version it opens as is asked first.
    listOfNotNull(editor, editor.secondary).forEach { pane ->
        if (pane.pdfConflict != null) {
            com.xnotes.ui.SheetDialog(
                title = stringResource(R.string.pdf_changed_title),
                onDismiss = { pane.leavePdfConflict() },
                width = 360.dp,
                text = stringResource(R.string.pdf_changed_body),
                gap = 8.dp,
                foot = { com.xnotes.ui.SheetButton(stringResource(R.string.cancel), Modifier.fillMaxWidth()) { pane.leavePdfConflict() } },
            ) {
                com.xnotes.ui.DialogChoice(stringResource(R.string.pdf_changed_keep_theirs), stringResource(R.string.pdf_changed_keep_theirs_detail)) {
                    scope.launch { pane.keepTheirPdf() }
                }
                com.xnotes.ui.DialogChoice(stringResource(R.string.pdf_changed_keep_ours), stringResource(R.string.pdf_changed_keep_ours_detail)) {
                    scope.launch { pane.keepOurPdf() }
                }
            }
        }
        // The same of a PDF being made into a note: which version the note is made from.
        pane.pdfVersionQuestion?.let { asked ->
            com.xnotes.ui.SheetDialog(
                title = stringResource(if (asked.several) R.string.pdf_changed_some_title else R.string.pdf_changed_title),
                onDismiss = { pane.answerPdfVersion(null) },
                width = 360.dp,
                text = stringResource(if (asked.several) R.string.pdf_changed_notes_body else R.string.pdf_changed_note_body),
                gap = 8.dp,
                foot = { com.xnotes.ui.SheetButton(stringResource(R.string.cancel), Modifier.fillMaxWidth()) { pane.answerPdfVersion(null) } },
            ) {
                com.xnotes.ui.DialogChoice(stringResource(R.string.pdf_changed_keep_theirs), stringResource(R.string.pdf_changed_keep_theirs_detail)) {
                    pane.answerPdfVersion(com.xnotes.ui.PdfVersion.THEIRS)
                }
                com.xnotes.ui.DialogChoice(stringResource(R.string.pdf_changed_note_ours), stringResource(R.string.pdf_changed_note_ours_detail)) {
                    pane.answerPdfVersion(com.xnotes.ui.PdfVersion.OURS)
                }
            }
        }
    }
    if (showShareChooser) {
        val shareUri = pendingShareUri
        // Remembered because resolving the kind is a SAF query, and this is composition.
        val shareSuffix = remember(shareUri) {
            shareUri?.let { kindOf(it).suffix } ?: com.xnotes.core.util.DocumentKind.NOTE.suffix
        }
        val share = { asPdf: Boolean ->
            showShareChooser = false
            pendingShareUri = null
            shareUri?.let { uri ->
                if (asPdf) {
                    val shareKind = kindOf(uri)
                    if (shareKind == com.xnotes.core.util.DocumentKind.DOCX ||
                        shareKind == com.xnotes.core.util.DocumentKind.MARKDOWN ||
                        shareKind == com.xnotes.core.util.DocumentKind.CANVAS
                    ) {
                        shareFile(uri, asPdf = true, includeAnnotations = true)
                    } else {
                        askPdfAnnotations(context.getString(R.string.share_note)) { includeAnnotations ->
                            shareFile(uri, asPdf = true, includeAnnotations = includeAnnotations)
                        }
                    }
                } else {
                    shareFile(uri, asPdf = false)
                }
            }
        }
        com.xnotes.ui.SheetDialog(
            title = stringResource(R.string.share_note),
            onDismiss = { showShareChooser = false; pendingShareUri = null },
            text = stringResource(R.string.share_as, shareUri?.let { stemOf(it) } ?: ""),
            foot = {
                com.xnotes.ui.DialogButtons {
                    DialogButton(stringResource(R.string.file_of_kind, shareSuffix), com.xnotes.ui.ButtonKind.CHOICE) { share(false) }
                    DialogButton("PDF", com.xnotes.ui.ButtonKind.CHOICE) { share(true) }
                }
                com.xnotes.ui.SheetButton(stringResource(R.string.cancel), Modifier.fillMaxWidth()) { showShareChooser = false; pendingShareUri = null }
            },
        )
    }
    pendingPdfAnnotations?.let { req ->
        com.xnotes.ui.SheetDialog(
            title = req.title,
            onDismiss = { pendingPdfAnnotations = null },
            text = stringResource(R.string.export_pdf_annotations_prompt),
            foot = {
                com.xnotes.ui.SheetButton(stringResource(R.string.cancel), Modifier.fillMaxWidth()) {
                    pendingPdfAnnotations = null
                }
            },
        ) {
            com.xnotes.ui.DialogChoice(
                stringResource(R.string.export_pdf_with_annotations),
                stringResource(R.string.export_pdf_with_annotations_detail),
            ) {
                pendingPdfAnnotations = null
                req.onChoose(true)
            }
            com.xnotes.ui.DialogChoice(
                stringResource(R.string.export_pdf_without_annotations),
                stringResource(R.string.export_pdf_without_annotations_detail),
            ) {
                pendingPdfAnnotations = null
                req.onChoose(false)
            }
        }
    }
    pendingBackup?.let { backup ->
        com.xnotes.ui.SheetDialog(
            title = stringResource(R.string.import_settings_title),
            onDismiss = { pendingBackup = null },
            text = stringResource(R.string.import_settings_confirm),
            foot = {
                com.xnotes.ui.ConfirmButtons(stringResource(R.string.replace), { pendingBackup = null }) {
                    pendingBackup = null
                    editor.applySettingsBackup(backup)
                }
            },
        )
    }
    // The memory budget would unload a tab whose edits nothing else keeps: Discard or Save, and no Cancel.
    tabs.unloadAsk?.let { id ->
        val title = tabs.titleOf(id)
        com.xnotes.ui.SheetDialog(
            title = title,
            onDismiss = {},
            text = stringResource(R.string.tab_unload_body, title),
            foot = {
                com.xnotes.ui.DialogButtons {
                    DialogButton(stringResource(R.string.discard), com.xnotes.ui.ButtonKind.DISCARD) { tabs.answerUnload(save = false) {} }
                    DialogButton(stringResource(R.string.save), com.xnotes.ui.ButtonKind.CONFIRM) {
                        tabs.answerUnload(save = true) { unsaved -> tabs.reveal(unsaved) { pane -> launchSaveAs(pane) } }
                    }
                }
            },
        )
    }
    guardAction?.let { request ->
        val guarded = request.editor
        val action = request.action
        com.xnotes.ui.SheetDialog(
            title = stringResource(R.string.unsaved_changes),
            onDismiss = { guardAction = null },
            text = stringResource(R.string.unsaved_changes_prompt, guarded.title),
            foot = {
                com.xnotes.ui.DialogButtons {
                    DialogButton(stringResource(R.string.discard), com.xnotes.ui.ButtonKind.DISCARD) { guardAction = null; action() }
                    DialogButton(stringResource(R.string.cancel)) { guardAction = null }
                    DialogButton(stringResource(R.string.save), com.xnotes.ui.ButtonKind.CONFIRM) {
                        guardAction = null
                        val uri = guarded.currentUri
                        if (uri != null) {
                            // Off-thread: what the prompt was guarding runs once the bytes have landed.
                            guarded.saveToThen(uri) { action() }
                        } else {
                            pendingAfterSave = action
                            launchSaveAs(guarded)
                        }
                    }
                }
            },
        )
    }
    exportProgress?.let { p ->
        PdfExportDialog(done = p.done, total = p.total, counting = p.counting, onCancel = {
            exportCancel?.set(true) // abort this export's page loop AND its write stream
            exportProgress = null   // hide at once; the job then discards the half-written temp
        })
    }
    editor.batchExport?.let { p -> PdfBatchExportDialog(p) { editor.cancelBatchExport() } }
    // Either pane may be importing: a PDF inserted into its note.
    val importer = editor.takeIf { it.importing } ?: editor.secondary?.takeIf { it.importing }
    // Not while it waits on which version of a changed PDF to take: that dialog stands alone.
    if (importer != null && importer.pdfVersionQuestion == null) {
        // A batch counts files, so it gets a determinate ring; a single import has nothing to count.
        val batch = importer.importProgress
        if (batch != null) PdfImportBatchDialog(batch.done, batch.total) { importer.cancelImportInProgress() }
        else PdfImportDialog(
            label = importer.busyWith ?: when {
                importer.pendingImport?.docx == true -> R.string.converting_docx
                importer.pendingImport?.markdown == true -> R.string.importing_markdown
                else -> R.string.importing_pdf
            },
            onCancel = { importer.cancelImportInProgress() }, // the stream-copy stops at its next buffer
        )
    }
    // Tapping a note reads it off-thread (editor.opening). Only show the spinner once the read has run
    // long enough to matter, so opening a small note never flashes a dialog; a big PDF gets the loader.
    var showOpening by remember { mutableStateOf(false) }
    val opening = editor.opening || editor.secondary?.opening == true
    LaunchedEffect(opening) {
        if (opening) { delay(160); showOpening = opening } else showOpening = false
    }
    if (showOpening && opening) {
        SpinnerDialog(stringResource(R.string.opening_note), onCancel = {
            // Discard whichever pane's note is still being read when it returns.
            editor.cancelOpenInProgress()
            editor.secondary?.cancelOpenInProgress()
            showOpening = false // dismiss at once; opening clears as the reads unwind
        })
    }
    // A dirty note is flushed off-thread on close/pause; show the saving overlay only once the write is
    // slow enough to matter, so closing a small note never flashes a dialog.
    var showSaving by remember { mutableStateOf(false) }
    val saving = editor.savingNote || editor.secondary?.savingNote == true
    LaunchedEffect(saving) {
        if (saving) { delay(160); showSaving = saving } else showSaving = false
    }
    if (showSaving && saving) SavingDialog()

    // Stage 3 & Stage 4: Global AI Markdown Export / Study Job dialogs (hosted at Activity root so they survive navigation & rotation).
    val aiStartInBackground = remember(editor.prefsVersion) { editor.preferences.aiStartInBackground }
    val setAiStartInBackground: (Boolean) -> Unit = { enabled ->
        if (editor.preferences.aiStartInBackground != enabled) {
            editor.applyHomePreferences(editor.preferences.copy(aiStartInBackground = enabled))
        }
    }
    mdExportLaunch?.let { launch ->
        com.xnotes.ui.MarkdownExportDialog(
            launch = launch,
            startInBackground = aiStartInBackground,
            onStartInBackgroundChange = setAiStartInBackground,
            aiConfigs = remember(editor.prefsVersion) { editor.preferences.aiApiConfigs },
            onOpenAiSettings = {
                mdExportLaunch = null
                backstageView = com.xnotes.ui.BackstageView.PREFERENCES
                goHome()
            },
            onStart = { ordered, mode, pageRange ->
                mdExportLaunch = null
                startMarkdownExtraction(ordered, mode, pageRange)
            },
            onDismiss = { mdExportLaunch = null },
        )
    }
    studyDialogLaunch?.let { launch ->
        val savedKind = remember(editor.prefsVersion) {
            com.xnotes.platform.AiStudyGenerator.StudyOutputKind.fromId(editor.preferences.lastStudyOutputKind)
        }
        com.xnotes.ui.StudyOptionsDialog(
            launch = launch,
            initialOutputKind = savedKind,
            startInBackground = aiStartInBackground,
            onStartInBackgroundChange = setAiStartInBackground,
            aiConfigs = remember(editor.prefsVersion) { editor.preferences.aiApiConfigs },
            onOpenAiSettings = {
                studyDialogLaunch = null
                backstageView = com.xnotes.ui.BackstageView.PREFERENCES
                goHome()
            },
            onStart = { request ->
                studyDialogLaunch = null
                startStudyGeneration(request)
            },
            onDismiss = { studyDialogLaunch = null },
        )
    }
    mcqSetupLaunch?.let { launch ->
        com.xnotes.ui.McqSetupDialog(
            sources = launch.sources,
            aiConfigs = remember(editor.prefsVersion) { editor.preferences.aiApiConfigs },
            currentPage1Based = launch.currentPage1Based,
            totalPages = launch.totalPages,
            onDismiss = { mcqSetupLaunch = null },
            onResume = { job ->
                mcqSetupLaunch = null
                resumeMcqJob(job)
            },
            onStart = { mode, extractionMode, language, pageRange ->
                mcqSetupLaunch = null
                val title = if (launch.sources.size == 1) {
                    com.xnotes.core.util.DocumentKind.stripSuffix(launch.sources.first().name)
                } else context.getString(R.string.study_options_multi_title, launch.sources.size)
                startMcqGeneration(
                    com.xnotes.platform.AiMcqGenerator.McqRequest(
                        jobId = java.util.UUID.randomUUID().toString(),
                        title = title,
                        subjectKey = launch.subjectKey,
                        mode = mode,
                        sources = launch.sources,
                        extractionMode = extractionMode,
                        pageRange = pageRange,
                        language = language,
                    ),
                )
            },
        )
    }
    if (showMcqHub) {
        com.xnotes.ui.McqHubDialog(
            onDismiss = { showMcqHub = false },
            onResume = { job ->
                showMcqHub = false
                resumeMcqJob(job)
            },
            onStart = { title, questions, mistakesOnly ->
                if (questions.isNotEmpty()) {
                    mcqReturnToHub = true
                    mcqRunnerQuestions = questions
                    mcqRunnerLaunch = McqRunnerLaunch(title, questions, mistakesOnly)
                    showMcqHub = false
                }
            },
            onSharePdf = ::shareMcqPdf,
            onSavePdf = ::saveMcqPdfToWorkspace,
        )
    }
    mcqRunnerLaunch?.let { runner ->
        if (mcqRunnerQuestions.isNotEmpty()) {
            com.xnotes.ui.McqExamRunnerDialog(
                title = runner.title,
                questions = mcqRunnerQuestions,
                mistakesOnly = runner.mistakesOnly,
                onDismiss = {
                    mcqRunnerLaunch = null
                    mcqRunnerQuestions = emptyList()
                    if (runner.jobId != null) com.xnotes.platform.AiStudyJobManager.dismiss(runner.jobId)
                    if (mcqReturnToHub) showMcqHub = true
                    mcqReturnToHub = false
                },
                onReviewErrors = { errors ->
                    mcqRunnerQuestions = errors
                    mcqRunnerLaunch = runner.copy(title = context.getString(R.string.mcq_review_exam_errors), mistakesOnly = true)
                },
                onSharePdf = ::shareMcqPdf,
                onSavePdf = ::saveMcqPdfToWorkspace,
            )
        }
    }
    marginSetupLaunch?.let { launch ->
        com.xnotes.ui.AiMarginSetupDialog(
            source = launch.source,
            aiConfigs = remember(editor.prefsVersion) { editor.preferences.aiApiConfigs },
            currentPage1Based = launch.currentPage1Based,
            totalPages = launch.totalPages,
            applyingReady = applyingVisualMargin,
            onDismiss = { if (!applyingVisualMargin) marginSetupLaunch = null },
            onResume = { job ->
                marginSetupLaunch = null
                resumeVisualMarginJob(job)
            },
            onApplyReady = { job ->
                val targetPane = findEditableOpenPaneForDoc(job.docUri)
                if (targetPane != null) {
                    applyVisualMarginToPane(targetPane, job)
                } else {
                    editor.message = context.getString(R.string.margin_open_file_to_apply_hint, job.docName)
                }
            },
            onStart = { side, marginFraction, extractionMode, pageRange, language, stickyKind ->
                marginSetupLaunch = null
                startVisualMarginGeneration(
                    com.xnotes.platform.AiVisualMarginGenerator.MarginRequest(
                        jobId = java.util.UUID.randomUUID().toString(),
                        source = launch.source,
                        side = side,
                        marginFraction = marginFraction,
                        extractionMode = extractionMode,
                        pageRange = pageRange,
                        language = language,
                        stickyKind = stickyKind,
                        totalPagesHint = launch.totalPages ?: 0,
                    ),
                )
            },
        )
    }
    quickAskSession?.let { (targetPane, session) ->
        val targetOpen = (targetPane === editor || targetPane === editor.secondary) &&
            (targetPane.noteOpen || targetPane.canvasOpen)
        LaunchedEffect(targetPane, targetOpen) {
            if (!targetOpen) quickAskSession = null
        }
        if (targetOpen && !tabs.home) {
            val capture = session.capture
            val savedQuickPreset = remember(editor.prefsVersion) { editor.preferences.lastQuickAskAction }
            val apiConfigs = remember(editor.prefsVersion) { editor.preferences.aiApiConfigs }
            com.xnotes.ui.QuickAskAiSheet(
                session = session,
                aiConfigs = apiConfigs,
                initialPresetId = savedQuickPreset,
                canReadPageContext = capture.pageIndex != null,
                onSelectPresetId = { presetId ->
                    if (editor.preferences.lastQuickAskAction != presetId) {
                        editor.applyHomePreferences(editor.preferences.copy(lastQuickAskAction = presetId))
                    }
                },
                onLoadPageContext = capture.pageIndex?.let { pageIdx ->
                    { targetPane.extractCurrentPageLightText(pageIdx) }
                },
                onInsertNote = if (capture.canInsertNote) {
                    { answerMd ->
                        targetPane.insertQuickAiNoteBeside(
                            pageIndex = capture.pageIndex,
                            anchorPageRect = capture.anchorPageRect,
                            markdown = answerMd,
                        )
                    }
                } else {
                    null
                },
                onOpenAiSettings = {
                    quickAskSession = null
                    backstageView = com.xnotes.ui.BackstageView.PREFERENCES
                    goHome()
                },
                onNotice = { msg -> targetPane.say(msg) },
                onDismiss = { quickAskSession = null },
            )
        }
    }
    val aiJobState by com.xnotes.platform.AiStudyJobManager.state.collectAsState()
    LaunchedEffect(aiJobState) {
        when (val st = aiJobState) {
            is com.xnotes.platform.AiStudyJobManager.AiJobState.Completed -> {
                confirmCancelBgPill = false
                if (hideAiJobDialog && lastBgCompletedNotifiedJobId != st.jobId) {
                    lastBgCompletedNotifiedJobId = st.jobId
                    hideAiJobDialog = false
                    minimizeStudyResult = true
                    val readyMsg = when (st.payload) {
                        is com.xnotes.platform.DocumentMarkdownExtractor.ExtractionReport ->
                            context.getString(R.string.ai_bg_completed_md)
                        is com.xnotes.platform.McqJob -> context.getString(R.string.mcq_result_ready_pill)
                        is com.xnotes.platform.AiVisualMarginGenerator.MarginGenerationResult ->
                            context.getString(R.string.ai_bg_completed_margin)
                        else -> context.getString(R.string.ai_bg_completed_study)
                    }
                    snackbar.showSnackbar(readyMsg, duration = androidx.compose.material3.SnackbarDuration.Short)
                }
            }
            is com.xnotes.platform.AiStudyJobManager.AiJobState.Failed -> {
                hideAiJobDialog = false
                confirmCancelBgPill = false
                minimizeStudyResult = false
                val msg = if (st.cancelled) {
                    context.getString(R.string.md_job_cancelled_cached)
                } else if (st.error != null) {
                    com.xnotes.platform.AiErrorClassifier.formatForUser(context, st.error)
                } else {
                    st.message
                }
                com.xnotes.platform.AiStudyJobManager.dismiss(st.jobId)
                // Launch in Activity scope so dismissing AiJobState.Failed -> Idle does not cancel
                // the LaunchedEffect(aiJobState) coroutine before the error Snackbar is displayed.
                scope.launch {
                    snackbar.showSnackbar(
                        message = msg,
                        duration = if (st.cancelled) androidx.compose.material3.SnackbarDuration.Short
                        else androidx.compose.material3.SnackbarDuration.Long,
                    )
                }
            }
            else -> Unit
        }
    }
    if (confirmCancelBgPill && aiJobState is com.xnotes.platform.AiStudyJobManager.AiJobState.Running) {
        com.xnotes.ui.AiPillCancelConfirmDialog(
            onConfirmCancel = {
                confirmCancelBgPill = false
                com.xnotes.platform.AiStudyJobManager.cancel()
            },
            onDismiss = { confirmCancelBgPill = false },
        )
    }
    when (val job = aiJobState) {
        is com.xnotes.platform.AiStudyJobManager.AiJobState.Running -> {
            if (!hideAiJobDialog) {
                com.xnotes.ui.AiStudyJobProgressDialog(
                    state = job,
                    onHide = { hideAiJobDialog = true },
                    onCancel = { com.xnotes.platform.AiStudyJobManager.cancel() },
                )
            }
        }
        is com.xnotes.platform.AiStudyJobManager.AiJobState.Completed -> {
            when (val payload = job.payload) {
                is com.xnotes.platform.DocumentMarkdownExtractor.ExtractionReport -> {
                    if (!minimizeStudyResult) {
                        com.xnotes.ui.MarkdownResultDialog(
                            report = payload,
                            onShare = { file, stem -> shareMarkdownFile(file, stem) },
                            onSaveCopy = { file, stem ->
                                pendingSaveMdFile = file
                                val safe = stem.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifBlank { "export" }
                                saveMarkdownLauncher.launch("$safe.md")
                            },
                            onNotify = { msg -> editor.message = msg },
                            onGenerateStudy = { visualStyle ->
                                val specs = payload.sourceSpecs
                                minimizeStudyResult = false
                                com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
                                studyDialogLaunch = com.xnotes.ui.StudyDialogLaunch(
                                    sources = specs,
                                    preExtractedReport = payload,
                                    initialVisualStyle = visualStyle,
                                )
                            },
                            onDismiss = {
                                minimizeStudyResult = false
                                com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
                            },
                        )
                    }
                }
                is com.xnotes.platform.AiStudyGenerator.StudyResult -> {
                    // Item 6: Resolve source file's parent folder once per completed StudyResult.
                    var resolvedSaveFolder by remember(job.jobId) { mutableStateOf<Pair<String?, String?>>(null to null) }
                    LaunchedEffect(job.jobId) {
                        resolvedSaveFolder = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            editor.resolveStudySaveFolder(payload.sourceReport.sourceSpecs)
                        }
                    }
                    if (!minimizeStudyResult) {
                        val activePane = editor.active
                        val canInsert = !tabs.home && activePane.canInsertStudyPages
                        val hasBothTabs = !payload.summaryMarkdown.isNullOrBlank() && payload.mindMapRoot != null
                        val sumReceipt = if (savedSummaryJobId == job.jobId && savedSummaryUri != null && savedSummaryName != null) {
                            com.xnotes.ui.SavedStudyReceipt(savedSummaryUri!!, savedSummaryName!!)
                        } else null
                        val mapReceipt = if (savedMindMapJobId == job.jobId && savedMindMapUri != null && savedMindMapName != null) {
                            com.xnotes.ui.SavedStudyReceipt(savedMindMapUri!!, savedMindMapName!!)
                        } else null
                        val isSumInserted = insertedSummaryJobId == job.jobId
                        val isMapInserted = insertedMindMapJobId == job.jobId
                        val initialSaveFmt = remember(editor.prefsVersion) {
                            com.xnotes.ui.StudySaveFormat.fromId(editor.preferences.lastStudySaveFormat)
                        }
                        val initialMindMapSaveFmt = remember(editor.prefsVersion) {
                            com.xnotes.ui.StudySaveFormat.fromId(editor.preferences.lastMindMapSaveFormat, allowCanvas = true)
                        }

                        com.xnotes.ui.StudyResultDialog(
                            jobId = job.jobId,
                            result = payload,
                            canInsertIntoOpenNote = canInsert,
                            savingFile = savingStudyPdf,
                            initialSaveFormat = initialSaveFmt,
                            onSaveFormatChange = { fmt ->
                                if (editor.preferences.lastStudySaveFormat != fmt.id) {
                                    editor.applyHomePreferences(editor.preferences.copy(lastStudySaveFormat = fmt.id))
                                }
                            },
                            initialMindMapSaveFormat = initialMindMapSaveFmt,
                            onMindMapSaveFormatChange = { fmt ->
                                if (editor.preferences.lastMindMapSaveFormat != fmt.id) {
                                    editor.applyHomePreferences(editor.preferences.copy(lastMindMapSaveFormat = fmt.id))
                                }
                            },
                            saveFolderName = resolvedSaveFolder.second,
                            savedSummary = sumReceipt,
                            savedMindMap = mapReceipt,
                            insertedSummary = isSumInserted,
                            insertedMindMap = isMapInserted,
                            onOpenSavedFile = { uri, isSummaryTab ->
                                val otherDone = if (isSummaryTab) {
                                    mapReceipt != null || isMapInserted
                                } else {
                                    sumReceipt != null || isSumInserted
                                }
                                if (hasBothTabs && !otherDone) {
                                    // Keep result alive as floating pill so user can still save the second tab!
                                    minimizeStudyResult = true
                                } else {
                                    minimizeStudyResult = false
                                    com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
                                }
                                openTreeFile(uri)
                            },
                            onSaveSummary = { fileName, markdown, format ->
                                if (!savingStudyPdf) {
                                    savingStudyPdf = true
                                    scope.launch {
                                        val targetParentId = resolvedSaveFolder.first
                                            ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                editor.resolveStudySaveFolder(payload.sourceReport.sourceSpecs).first
                                            }
                                        val saved = runCatching {
                                            val doc = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                editor.buildSummaryDocument(markdown, payload.sourceReport.sourceSpecs)
                                            }
                                            if (format == com.xnotes.ui.StudySaveFormat.NOTE) {
                                                editor.saveStudyDocumentAsNote(fileName, doc, targetParentDocId = targetParentId)
                                            } else {
                                                editor.saveStudyDocumentAsPdf(fileName, doc, targetParentDocId = targetParentId)
                                            }
                                        }.getOrNull()
                                        savingStudyPdf = false
                                        if (saved != null) {
                                            val (uri, savedName) = saved
                                            // Item 2: Keep StudyResultDialog open with ✓ Saved badge + Open button!
                                            savedSummaryJobId = job.jobId
                                            savedSummaryUri = uri
                                            savedSummaryName = savedName
                                            editor.message = context.getString(
                                                if (format == com.xnotes.ui.StudySaveFormat.NOTE) R.string.study_saved_xnote
                                                else R.string.study_saved_pdf,
                                                savedName,
                                            )
                                        } else {
                                            editor.message = context.getString(
                                                if (format == com.xnotes.ui.StudySaveFormat.NOTE) R.string.study_err_save_xnote
                                                else R.string.study_err_save_pdf,
                                            )
                                        }
                                    }
                                }
                            },
                            onInsertSummary = { title, markdown ->
                                scope.launch {
                                    val (pw, ph) = activePane.currentPageDimensions()
                                    val pages = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        com.xnotes.platform.MindMapCanvasBuilder.buildSummaryPages(
                                            markdown = markdown,
                                            pageWidth = pw,
                                            pageHeight = ph,
                                            measurer = activePane.studyTextMeasurer,
                                            imageDir = activePane.studyImageDir,
                                            figureResolver = { tag, maxW ->
                                                com.xnotes.platform.PdfFigureCropper.cropToImageItem(
                                                    context = context,
                                                    sources = payload.sourceReport.sourceSpecs,
                                                    tag = tag,
                                                    targetDir = activePane.studyImageDir,
                                                    maxDisplayWidth = maxW,
                                                )
                                            },
                                        )
                                    }
                                    val pdfBacked = activePane.insertStudyPages(
                                        pages = pages,
                                        bookmarkTitle = "$title · ${context.getString(R.string.study_summary_suffix)}",
                                    )
                                    if (pdfBacked != null) {
                                        insertedSummaryJobId = job.jobId
                                        if (!hasBothTabs) {
                                            minimizeStudyResult = false
                                            com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
                                        }
                                        editor.message = context.getString(
                                            if (pdfBacked) R.string.study_inserted_pdf_drive_notice else R.string.study_inserted_pages,
                                            pages.size,
                                        )
                                    }
                                }
                            },
                            onShareSummaryMarkdown = { title, markdown ->
                                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                    val temp = runCatching {
                                        val dir = com.xnotes.platform.AiMarkdownCache.get(context).exportsDir()
                                        val safe = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifBlank { "Summary" }
                                        java.io.File(dir, "${safe}_summary.md").also { it.writeText(markdown, Charsets.UTF_8) }
                                    }.getOrNull()
                                    if (temp != null) {
                                        shareMarkdownFile(temp, title)
                                    }
                                }
                            },
                            onSaveMindMap = { fileName, root, dir, visualStyle, format ->
                                if (!savingStudyPdf) {
                                    savingStudyPdf = true
                                    scope.launch {
                                        val targetParentId = resolvedSaveFolder.first
                                            ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                editor.resolveStudySaveFolder(payload.sourceReport.sourceSpecs).first
                                            }
                                        val saved = runCatching {
                                            val figResolver: (com.xnotes.platform.PdfFigureCropper.FigureTag, Double) -> com.xnotes.core.model.ImageItem? = { tag, maxW ->
                                                com.xnotes.platform.PdfFigureCropper.cropToImageItem(
                                                    context = context,
                                                    sources = payload.sourceReport.sourceSpecs,
                                                    tag = tag,
                                                    targetDir = editor.studyImageDir,
                                                    maxDisplayWidth = maxW,
                                                )
                                            }
                                            if (format == com.xnotes.ui.StudySaveFormat.CANVAS) {
                                                val builtCanvas = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                    com.xnotes.platform.MindMapCanvasBuilder.buildStudyCanvas(
                                                        root = root,
                                                        measurer = editor.studyTextMeasurer,
                                                        direction = dir,
                                                        title = fileName,
                                                        visualStyle = visualStyle,
                                                        imageDir = editor.studyImageDir,
                                                        figureResolver = figResolver,
                                                    )
                                                }
                                                editor.saveStudyDocumentAsCanvas(fileName, builtCanvas, targetParentDocId = targetParentId)
                                            } else {
                                                val doc = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                    val builtPage = com.xnotes.platform.MindMapCanvasBuilder.buildStudyPage(
                                                        root = root,
                                                        measurer = editor.studyTextMeasurer,
                                                        direction = dir,
                                                        visualStyle = visualStyle,
                                                        imageDir = editor.studyImageDir,
                                                        figureResolver = figResolver,
                                                    )
                                                    editor.buildMindMapDocument(builtPage, fileName)
                                                }
                                                if (format == com.xnotes.ui.StudySaveFormat.NOTE) {
                                                    editor.saveStudyDocumentAsNote(fileName, doc, targetParentDocId = targetParentId)
                                                } else {
                                                    editor.saveStudyDocumentAsPdf(fileName, doc, targetParentDocId = targetParentId)
                                                }
                                            }
                                        }.getOrNull()
                                        savingStudyPdf = false
                                        if (saved != null) {
                                            val (uri, savedName) = saved
                                            // Item 2: Keep StudyResultDialog open with ✓ Saved badge + Open button!
                                            savedMindMapJobId = job.jobId
                                            savedMindMapUri = uri
                                            savedMindMapName = savedName
                                            val savedRes = when (format) {
                                                com.xnotes.ui.StudySaveFormat.CANVAS -> R.string.study_saved_xcanvas
                                                com.xnotes.ui.StudySaveFormat.NOTE -> R.string.study_saved_xnote
                                                com.xnotes.ui.StudySaveFormat.PDF -> R.string.study_saved_pdf
                                            }
                                            editor.message = context.getString(savedRes, savedName)
                                        } else {
                                            val errRes = when (format) {
                                                com.xnotes.ui.StudySaveFormat.CANVAS -> R.string.study_err_save_xcanvas
                                                com.xnotes.ui.StudySaveFormat.NOTE -> R.string.study_err_save_xnote
                                                com.xnotes.ui.StudySaveFormat.PDF -> R.string.study_err_save_pdf
                                            }
                                            editor.message = context.getString(errRes)
                                        }
                                    }
                                }
                            },
                            onInsertMindMap = { title, root, dir, visualStyle ->
                                scope.launch {
                                    val page = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        com.xnotes.platform.MindMapCanvasBuilder.buildStudyPage(
                                            root = root,
                                            measurer = activePane.studyTextMeasurer,
                                            direction = dir,
                                            visualStyle = visualStyle,
                                            imageDir = activePane.studyImageDir,
                                            figureResolver = { tag, maxW ->
                                                com.xnotes.platform.PdfFigureCropper.cropToImageItem(
                                                    context = context,
                                                    sources = payload.sourceReport.sourceSpecs,
                                                    tag = tag,
                                                    targetDir = activePane.studyImageDir,
                                                    maxDisplayWidth = maxW,
                                                )
                                            },
                                        )
                                    }
                                    val pdfBacked = activePane.insertStudyPages(
                                        pages = listOf(page),
                                        bookmarkTitle = "$title · ${context.getString(R.string.study_mindmap_suffix)}",
                                    )
                                    if (pdfBacked != null) {
                                        insertedMindMapJobId = job.jobId
                                        if (!hasBothTabs) {
                                            minimizeStudyResult = false
                                            com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
                                        }
                                        editor.message = context.getString(
                                            if (pdfBacked) R.string.study_inserted_pdf_drive_notice else R.string.study_inserted_pages,
                                            1,
                                        )
                                    }
                                }
                            },
                            onMinimize = { minimizeStudyResult = true },
                            onNotify = { msg -> editor.message = msg },
                            onDismiss = {
                                minimizeStudyResult = false
                                com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
                            },
                        )
                    }
                }
                is com.xnotes.platform.McqJob -> {
                    if (!minimizeStudyResult) {
                        LaunchedEffect(job.jobId) {
                            val questions = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.xnotes.platform.McqStore.get(context).getQuestions(payload.jobId)
                            }
                            if (questions.isEmpty()) {
                                showMcqHub = true
                            } else {
                                mcqRunnerQuestions = questions
                                mcqRunnerLaunch = McqRunnerLaunch(payload.title, questions, mistakesOnly = false, jobId = job.jobId)
                            }
                        }
                    }
                }
                is com.xnotes.platform.AiVisualMarginGenerator.MarginGenerationResult -> {
                    if (!minimizeStudyResult) {
                        val targetPane = findEditableOpenPaneForDoc(payload.job.docUri)
                        com.xnotes.ui.AiMarginReadyDialog(
                            result = payload,
                            isTargetDocOpen = targetPane != null,
                            applying = applyingVisualMargin,
                            onApplyNow = {
                                val paneNow = findEditableOpenPaneForDoc(payload.job.docUri)
                                if (paneNow != null) {
                                    applyVisualMarginToPane(paneNow, payload.job, dismissJobId = job.jobId)
                                } else {
                                    editor.message = context.getString(R.string.margin_open_file_to_apply_hint, payload.job.docName)
                                }
                            },
                            onDismiss = {
                                minimizeStudyResult = false
                                com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
                            },
                        )
                    }
                }
                else -> com.xnotes.platform.AiStudyJobManager.dismiss(job.jobId)
            }
        }
        else -> Unit
    }
}

/**
 * Top-level helper launching Markdown extraction inside [com.xnotes.platform.AiStudyJobManager]
 * using strictly `applicationContext` and pure value objects so the long-lived background lambda
 * can NEVER retain an Activity or Editor reference across screen rotations (Item 15 — 2 GB RAM).
 */
private fun launchDetachedMarkdownExtractionJob(
    appContext: android.content.Context,
    sources: List<com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec>,
    mode: com.xnotes.platform.DocumentMarkdownExtractor.ExtractionMode,
    pageRange: com.xnotes.platform.DocumentMarkdownExtractor.PageRange?,
    aiConfigs: List<com.xnotes.settings.AiApiConfig>,
    title: String,
    initialPhase: String,
): Boolean = com.xnotes.platform.AiStudyJobManager.start(
    kind = com.xnotes.platform.AiStudyJobManager.JobKind.MARKDOWN_EXPORT,
    title = title,
    initialPhase = initialPhase,
) { cancelled, updateProgress ->
    com.xnotes.platform.DocumentMarkdownExtractor.extractToMarkdownFile(
        context = appContext,
        sources = sources,
        mode = mode,
        aiConfigs = aiConfigs,
        cancelled = cancelled,
        onProgress = updateProgress,
        pageRange = pageRange,
    )
}

/**
 * Top-level helper launching AI Study Summary / Mind Map generation inside
 * [com.xnotes.platform.AiStudyJobManager] with ZERO references to Activity or Editor (Item 15).
 */
private fun launchDetachedMcqGenerationJob(
    appContext: android.content.Context,
    request: com.xnotes.platform.AiMcqGenerator.McqRequest,
    aiConfigs: List<com.xnotes.settings.AiApiConfig>,
    executionMode: com.xnotes.settings.AiExecutionMode,
    title: String,
): Boolean = com.xnotes.platform.AiStudyJobManager.start(
    kind = com.xnotes.platform.AiStudyJobManager.JobKind.STUDY_MCQ,
    title = title,
    initialPhase = "Preparing MCQ exam…",
) { cancelled, updateProgress ->
    com.xnotes.platform.AiMcqGenerator.generate(
        context = appContext,
        request = request,
        aiConfigs = aiConfigs,
        executionMode = executionMode,
        cancelled = cancelled,
        onProgress = updateProgress,
    )
}

/**
 * Top-level helper launching Batch AI Visual Margin generation inside
 * [com.xnotes.platform.AiStudyJobManager] with ZERO references to Activity or Editor (2 GB RAM).
 */
private fun launchDetachedVisualMarginJob(
    appContext: android.content.Context,
    request: com.xnotes.platform.AiVisualMarginGenerator.MarginRequest,
    aiConfigs: List<com.xnotes.settings.AiApiConfig>,
    executionMode: com.xnotes.settings.AiExecutionMode,
    title: String,
): Boolean = com.xnotes.platform.AiStudyJobManager.start(
    kind = com.xnotes.platform.AiStudyJobManager.JobKind.STUDY_VISUAL_MARGIN,
    title = title,
    initialPhase = "Preparing visual margins…",
) { cancelled, updateProgress ->
    com.xnotes.platform.AiVisualMarginGenerator.generate(
        context = appContext,
        request = request,
        aiConfigs = aiConfigs,
        executionMode = executionMode,
        cancelled = cancelled,
        onProgress = updateProgress,
    )
}

private fun launchDetachedStudyGenerationJob(
    appContext: android.content.Context,
    request: com.xnotes.platform.AiStudyGenerator.StudyRequest,
    aiConfigs: List<com.xnotes.settings.AiApiConfig>,
    executionMode: com.xnotes.settings.AiExecutionMode,
    title: String,
    initialPhase: String,
): Boolean {
    val jobKind = if (request.outputKind == com.xnotes.platform.AiStudyGenerator.StudyOutputKind.MIND_MAP) {
        com.xnotes.platform.AiStudyJobManager.JobKind.STUDY_MIND_MAP
    } else {
        com.xnotes.platform.AiStudyJobManager.JobKind.STUDY_SUMMARY
    }
    return com.xnotes.platform.AiStudyJobManager.start(
        kind = jobKind,
        title = title,
        initialPhase = initialPhase,
    ) { cancelled, updateProgress ->
        com.xnotes.platform.AiStudyGenerator.generate(
            context = appContext,
            request = request,
            aiConfigs = aiConfigs,
            executionMode = executionMode,
            cancelled = cancelled,
            onProgress = updateProgress,
        )
    }
}

/** A pending "unsaved changes" prompt: the pane it asks about, and what to run once it's settled. */
private class GuardRequest(val editor: Editor, val action: () -> Unit)

/** A picked image on its way into [editor], at [at] when a long-press chose the spot. */
private class PendingInsert(val editor: Editor, val at: com.xnotes.core.geometry.Pt?)

private data class McqSetupLaunch(
    val sources: List<com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec>,
    val subjectKey: String,
    val currentPage1Based: Int? = null,
    val totalPages: Int? = null,
)

private data class McqRunnerLaunch(
    val title: String,
    val initialQuestions: List<com.xnotes.platform.McqQuestion>,
    val mistakesOnly: Boolean,
    val jobId: Long? = null,
)

private data class MarginSetupLaunch(
    val source: com.xnotes.platform.DocumentMarkdownExtractor.SourceSpec,
    val currentPage1Based: Int? = null,
    val totalPages: Int? = null,
)

/** Side-panel pages of [editor] waiting on a SAF "Save as" destination. */
private class PendingPages(val editor: Editor, val pages: List<Int>)

/** A side-panel "Insert PDF" waiting on the picker: the pane, and the page its pages go after. */
private class PendingPdfInsert(val editor: Editor, val after: Int)

/** Explorer picks waiting on the file their PDFs go to; [onStarted] runs once one is chosen. */
private class PendingPdfs(
    val picked: List<com.xnotes.ui.BrowseEntry>,
    val onStarted: () -> Unit,
    val includeAnnotations: Boolean = true,
)

/** A pending PDF export or share waiting on whether to include handwriting and annotations. */
private class PendingPdfAnnotations(
    val title: String,
    val onChoose: (includeAnnotations: Boolean) -> Unit,
)

/**
 * A running PDF export's progress: [done] of [total], and what those are. [counting] exists because
 * a canvas has no pages to count — it exports as one, and reports the items it is drawing instead —
 * so the dialog cannot assume the unit. `total < 0` marks the final write phase, where [done] is a
 * 0..1000 permille of the output bytes.
 */
private class ExportProgress(val done: Int, val total: Int, val counting: String) {
    companion object {
        /** What a document of [kind] counts on its way out. */
        fun countingFor(kind: com.xnotes.core.util.DocumentKind): String =
            if (kind == com.xnotes.core.util.DocumentKind.CANVAS) "item" else "page"
    }
}

/**
 * A tap here, or any pen stroke, lets the side panel's page selection go; a finger that scrolls or
 * pinches keeps it. Watched on the way in and never consumed, so whatever is under it still acts.
 */
private fun Modifier.endsPageSelection(editor: Editor): Modifier = pointerInput(editor) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (!editor.inPageSelectionMode) return@awaitEachGesture
        if (down.type == PointerType.Stylus || down.type == PointerType.Eraser) {
            editor.clearPageSelection()
            return@awaitEachGesture
        }
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            if (e.changes.any { it.id != down.id && it.pressed }) return@awaitEachGesture
            val c = e.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
            if (!c.pressed) {
                editor.clearPageSelection()
                return@awaitEachGesture
            }
        }
    }
}

/**
 * What a pane can ask the screen around it to do: open a SAF picker, run an export, or change the
 * window. Each callback takes the pane it is acting for, because in a split there are two of them
 * and a picker's result has to come back to the one that opened it.
 */
private class PaneActions(
    val fullscreen: Boolean,
    val onToggleFullscreen: () -> Unit,
    /** Leave for the backstage, closing every open pane. */
    val onOpenBackstage: () -> Unit,
    /** Close just this pane, leaving the other one to fill the window. */
    val onClosePane: (Editor) -> Unit,
    val onOpenSameFileSplit: () -> Unit,
    val onOpenSecondFile: (String) -> Unit,
    val onSwapSplitPanes: () -> Unit,
    val onCloseSecondPane: () -> Unit,
    val onInsertImage: (Editor, com.xnotes.core.geometry.Pt?) -> Unit,
    val onInsertCanvasImage: (Editor, com.xnotes.core.geometry.Pt?) -> Unit,
    /** Take a photo with the camera app and place it like an inserted picture, on the canvas when [Editor.canvasOpen]. */
    val onTakePhoto: (Editor) -> Unit,
    val onAddStickers: () -> Unit,
    val onInsertAudio: (Editor) -> Unit,
    val onRecordAudio: (Editor) -> Unit,
    val onSaveAudio: (Editor, com.xnotes.core.model.AudioItem) -> Unit,
    val onShareAudio: (Editor, com.xnotes.core.model.AudioItem) -> Unit,
    /** Hand a PNG the pane rendered (a selection or a capture) to the share sheet. */
    val onShareImage: (java.io.File) -> Unit,
    /** Open a stored note in [Editor]'s pane, as a tap on it in the explorer would. */
    val onOpenFile: (Editor, String) -> Unit,
    val onImportTemplate: () -> Unit,
    val onTemplateFromImage: (com.xnotes.core.template.TemplateKind) -> Unit,
    val onSharePages: (Editor, List<Int>, Boolean) -> Unit,
    val onSavePagesAsPdf: (Editor, List<Int>) -> Unit,
    val onSavePagesAsImages: (Editor, List<Int>) -> Unit,
    val onInsertPdf: (Editor, Int) -> Unit,
    val onExportMarkdown: (Editor) -> Unit,
    val onExportPdf: (Editor) -> Unit,
    val onAiStudy: (Editor) -> Unit,
    val onMcqExam: (Editor) -> Unit,
    val onAiVisualMargin: (Editor) -> Unit,
    val onQuickAskAi: (Editor, com.xnotes.ui.QuickAskCapture) -> Unit,
)

/** A recording's file name when it leaves the app: its name, made safe for any folder, and its format. */
private fun audioFileName(item: com.xnotes.core.model.AudioItem): String {
    val stem = item.name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().ifEmpty { "recording" }.take(96)
    return "$stem.${item.audio.ext}"
}

/** The type another app is told a recording's file is. */
private fun audioMime(ext: String): String = when (ext.lowercase()) {
    "m4a", "mp4" -> "audio/mp4"
    "aac" -> "audio/aac"
    "mp3" -> "audio/mpeg"
    "ogg" -> "audio/ogg"
    "opus" -> "audio/opus"
    "flac" -> "audio/flac"
    "wav" -> "audio/wav"
    "amr" -> "audio/amr"
    "3gp" -> "audio/3gpp"
    "webm" -> "audio/webm"
    else -> "audio/*"
}

/** Neither pane of a split may be squeezed below this share of the split axis. */
private const val MIN_PANE_RATIO = 0.18f

/** How wide the divider is to a finger. Mostly empty around the line, so it is easy to catch. */
private val DIVIDER = 16.dp

/** The line drawn down the middle of the divider, the same weight as a pane's focus line. */
private val DIVIDER_LINE = 2.dp

/** The hairline along the top of each split pane, in the accent over the focused one. */
private val FOCUS_LINE = 3.dp

/**
 * Makes the open panes opaque to touch. Compose stops hit-testing lower siblings once a higher one
 * is hit, so this node — hit anywhere over the panes — keeps a tap that no child handled from
 * reaching the backstage composed underneath. It never consumes, so children still see every event.
 */
private val SwallowTouches = Modifier.pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent(PointerEventPass.Initial)
    }
}

/**
 * Lays the open panes over the backstage. Both open is a split: side by side in landscape, stacked
 * in portrait, with a draggable divider between them. One open is that pane full-screen, and none
 * leaves the backstage showing.
 *
 * The panes are placed by offset and size inside one Box rather than by a Row that becomes a Column,
 * so a pane keeps its composition node — and with it its canvas view, raster caches and GL context —
 * when the split opens, closes or the device turns.
 *
 * Side by side, the panes share one bar along the window's edge, holding the focused pane's tools,
 * and one layer of in-window menus over it all. Stacked, each pane keeps a bar of its own.
 */
@Composable
private fun SplitHost(editor: Editor, actions: PaneActions) {
    val second = editor.secondary
    val split = editor.noteOpen && second?.noteOpen == true
    // The tabs release the second pane once its split is off screen.
    if (editor.tabs.home || (!editor.noteOpen && second?.noteOpen != true)) return

    val sideBySide = LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    val shared = split && sideBySide
    val splitBar = remember { com.xnotes.ui.SplitBar() }
    val firstSeat = remember(splitBar) { com.xnotes.ui.SplitSeat(splitBar, first = true) }
    val secondSeat = remember(splitBar) { com.xnotes.ui.SplitSeat(splitBar, first = false) }
    val window = androidx.compose.ui.platform.LocalView.current
    val sharedMenus = remember(window) { com.xnotes.ui.glass.GlassMenus(window) }
    val ratio = editor.splitRatio.coerceIn(MIN_PANE_RATIO, 1f - MIN_PANE_RATIO)
    BoxWithConstraints(Modifier.fillMaxSize().then(SwallowTouches).imePadding()) {
        val fullW = maxWidth
        val fullH = maxHeight
        val full = if (sideBySide) fullW else fullH
        // The panes meet along the split axis and take all of it; the divider is not a gap between
        // them but a handle floating over the seam, so there is no strip of its own colour to show
        // beside the toolbars. Across the axis both run full.
        val firstExtent = if (split) full * ratio else full
        val secondExtent = if (split) full - firstExtent else full

        /** Sizes a pane to [extent] along the split axis and the whole window across it. */
        fun paneSize(extent: Dp) = Modifier.size(
            if (sideBySide) extent else fullW,
            if (sideBySide) fullH else extent,
        )

        /** Offsets a pane [along] the split axis from the top-left of the editor area. */
        fun paneOffset(along: Dp) = Modifier.offset(
            x = if (sideBySide) along else 0.dp,
            y = if (sideBySide) 0.dp else along,
        )

        if (editor.noteOpen) {
            EditorPane(
                editor = editor,
                app = editor,
                actions = actions,
                closable = split,
                seat = firstSeat.takeIf { shared },
                menus = sharedMenus.takeIf { shared },
                modifier = paneSize(firstExtent),
            )
        }
        if (second?.noteOpen == true) {
            EditorPane(
                editor = second,
                app = editor,
                actions = actions,
                closable = split,
                seat = secondSeat.takeIf { shared },
                menus = sharedMenus.takeIf { shared },
                modifier = paneOffset(if (split) firstExtent else 0.dp).then(paneSize(secondExtent)),
            )
        }
        // Composed after the panes so it sits over both and catches the drag before either of them.
        if (split) {
            SplitDivider(
                sideBySide = sideBySide,
                extentPx = with(LocalDensity.current) { full.toPx() },
                ratio = editor.splitRatio,
                onRatio = { editor.splitRatio = it },
                modifier = paneOffset((firstExtent - DIVIDER / 2).coerceAtLeast(0.dp))
                    .then(paneSize(DIVIDER)),
            )
        }
        if (shared) {
            val active = editor.active
            val reading = !active.canvasOpen && active.readOnly
            // Fading away for a read-only pane, the bar keeps the tools it last showed.
            var last by remember { mutableStateOf(active) }
            SideEffect { if (!reading) last = active }
            val shown = if (reading && last.noteOpen) last else active
            com.xnotes.ui.SplitToolbar(
                splitBar,
                bar = {
                    key(shown) {
                        CompositionLocalProvider(com.xnotes.ui.glass.LocalGlassMenus provides sharedMenus.takeUnless { shown.canvasOpen }) {
                            PaneBar(shown, editor, actions, closable = true)
                        }
                    }
                },
                reading = reading || com.xnotes.ui.toolbarAway(editor),
                onPlace = editor::placeToolbar,
                modifier = Modifier.padding(top = FOCUS_LINE),
            )
            com.xnotes.ui.glass.GlassMenuLayer(sharedMenus)
        }
    }
}

/** The bar of [editor]'s document: the canvas's own on a canvas, the note's on a note. */
@Composable
private fun PaneBar(editor: Editor, app: Editor, actions: PaneActions, closable: Boolean) {
    val onClose = if (closable) ({ actions.onClosePane(editor) }) else null
    if (editor.canvasOpen) {
        // The canvas is drawn by OpenGL, which glass cannot see through, so its chrome stays solid.
        CompositionLocalProvider(com.xnotes.ui.glass.LocalGlassLook provides com.xnotes.ui.glass.GlassLook()) {
            com.xnotes.ui.InfiniteToolbar(
                editor.infinite,
                fullscreen = actions.fullscreen,
                onToggleFullscreen = actions.onToggleFullscreen,
                onOpenBackstage = actions.onOpenBackstage,
                onInsertImage = { actions.onInsertCanvasImage(editor, null) },
                onAddStickers = actions.onAddStickers,
                onClosePane = onClose,
                onInsertAudio = { actions.onInsertAudio(editor) },
                onRecordAudio = { actions.onRecordAudio(editor) },
                onTakePhoto = { actions.onTakePhoto(editor) },
                tabs = editor.tabs,
                onToggleTheme = { editor.toggleLightDarkMode() },
                onExportMarkdown = { actions.onExportMarkdown(editor) },
                onExportPdf = { actions.onExportPdf(editor) },
                onAiStudy = { actions.onAiStudy(editor) },
                onMcqExam = { actions.onMcqExam(editor) },
                parentEditor = editor,
                onOpenFile = { uri -> actions.onOpenFile(editor, uri) },
                inSplit = app.inSplit,
                isSameFileSplit = app.isSameFileSplit,
                onOpenSameFileSplit = actions.onOpenSameFileSplit,
                onOpenSecondFile = actions.onOpenSecondFile,
                onSwapSplitPanes = actions.onSwapSplitPanes,
                onCloseSecondPane = actions.onCloseSecondPane,
            )
        }
    } else {
        Box(Modifier.endsPageSelection(editor)) {
            Toolbar(
                editor,
                fullscreen = actions.fullscreen,
                onToggleFullscreen = actions.onToggleFullscreen,
                onOpenBackstage = actions.onOpenBackstage,
                onInsertImage = { actions.onInsertImage(editor, null) },
                onAddStickers = actions.onAddStickers,
                onClosePane = onClose,
                onImportTemplate = actions.onImportTemplate,
                onInsertAudio = { actions.onInsertAudio(editor) },
                onRecordAudio = { actions.onRecordAudio(editor) },
                onTakePhoto = { actions.onTakePhoto(editor) },
                onOpenFile = { uri -> actions.onOpenFile(editor, uri) },
                inSplit = app.inSplit,
                isSameFileSplit = app.isSameFileSplit,
                onOpenSameFileSplit = actions.onOpenSameFileSplit,
                onOpenSecondFile = actions.onOpenSecondFile,
                onSwapSplitPanes = actions.onSwapSplitPanes,
                onCloseSecondPane = actions.onCloseSecondPane,
                onExportMarkdown = { actions.onExportMarkdown(editor) },
                onExportPdf = { actions.onExportPdf(editor) },
                onAiStudy = { actions.onAiStudy(editor) },
                onMcqExam = { actions.onMcqExam(editor) },
                onAiVisualMargin = { actions.onAiVisualMargin(editor) },
            )
        }
    }
}

/**
 * One pane: its toolbar over its canvas, with the menus and overlays that belong to that document.
 * A paged note and an infinite canvas get different chrome, since the paged toolbar is mostly pages,
 * viewing modes and text, none of which mean anything on a canvas.
 *
 * [app] is the primary editor, which owns the split; [editor] is this pane's own. Touching anywhere
 * in the pane gives it the focus, so the keyboard and the file actions follow the pen. With a
 * [seat], the window draws the bar across the split and [menus] over both panes.
 */
@Composable
private fun EditorPane(
    editor: Editor,
    app: Editor,
    actions: PaneActions,
    closable: Boolean,
    seat: com.xnotes.ui.SplitSeat? = null,
    menus: com.xnotes.ui.glass.GlassMenus? = null,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    val focusRequester = remember { FocusRequester() }
    val focused = app.active === editor
    val chrome = remember(editor) { com.xnotes.ui.ReadingChrome() }
    val barAway = com.xnotes.ui.toolbarAway(app)
    SideEffect { editor.openInPane = { uri -> actions.onOpenFile(editor, uri) } }
    // This pane owns the keyboard while it is the focused one; (re)grab it as that changes.
    LaunchedEffect(focused, editor.noteOpen) {
        if (focused && editor.noteOpen) runCatching { focusRequester.requestFocus() }
    }
    val takeFocus = Modifier.pointerInput(editor) {
        awaitPointerEventScope {
            while (true) {
                // Initial pass and never consumed: the pane notices the touch, the canvas still gets it.
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press) app.focusPane(editor.pane)
            }
        }
    }
    // The colour a swatch drag carries rides over the whole pane, toolbar and page alike.
    Box(modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(palette.desk.toComposeColor())
                .then(takeFocus)
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { ke ->
                    ke.type == KeyEventType.KeyDown && editor.handleKeyDown(ke.nativeKeyEvent)
                },
        ) {
            val onClose = if (closable) ({ actions.onClosePane(editor) }) else null
            // In a split, a hairline over the toolbar marks the pane the pen and the keyboard are in.
            if (closable) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(FOCUS_LINE)
                        .background((if (focused) palette.accent else palette.border).toComposeColor()),
                )
            }
            val bar: @Composable () -> Unit = { PaneBar(editor, app, actions, closable) }
            if (editor.canvasOpen) {
                val canvas = editor.infinite
                // The canvas is drawn by OpenGL, which glass cannot see through, so its chrome stays solid.
                CompositionLocalProvider(com.xnotes.ui.glass.LocalGlassLook provides com.xnotes.ui.glass.GlassLook()) {
                ToolbarAround(bar, onCover = canvas::setToolbarCover, onPlace = app::placeToolbar, seat = seat, hidden = barAway) { floatingBar ->
                    Box(modifier = Modifier.fillMaxSize().clipToBounds()) {
                        AndroidView(
                            factory = { detached(canvas.surfaces) },
                            modifier = Modifier.fillMaxSize(),
                            update = { canvas.view.publish() },
                        )
                        canvas.editingField?.let { field ->
                            androidx.compose.runtime.key(canvas.editingSessionSeq) {
                                com.xnotes.ui.TextEditorOverlay(canvas, field)
                            }
                        }
                        floatingBar()
                        com.xnotes.ui.SelectionMenu(
                            canvas,
                            onSaveAudio = { actions.onSaveAudio(editor, it) },
                            onShareAudio = { actions.onShareAudio(editor, it) },
                            onShareImage = actions.onShareImage,
                            onAskAi = {
                                canvas.captureSelectionForAskAi()?.let { cap -> actions.onQuickAskAi(editor, cap) }
                            },
                        )
                        com.xnotes.ui.LoopLassoButton(canvas)
                        com.xnotes.ui.CropOverlay(canvas)
                        com.xnotes.ui.ScreenshotMenu(
                            canvas,
                            onShare = actions.onShareImage,
                            onAskAi = {
                                canvas.captureScreenshotForAskAi()?.let { cap -> actions.onQuickAskAi(editor, cap) }
                            },
                        )
                        com.xnotes.ui.TextStyleBar(canvas)
                        canvas.editingStickyNote?.let { sticky ->
                            com.xnotes.ui.StickyNoteEditDialog(
                                sticky = sticky,
                                onSave = { txt, col, kind, style ->
                                    editor.rememberStickyDefaults(kind, style, col)
                                    canvas.applyStickyNoteEdit(sticky, txt, col, kind, style)
                                },
                                onCollapse = { canvas.setStickyNoteCollapsed(sticky, true) },
                                onClearInk = { canvas.clearStickyNoteStrokes(sticky) },
                                onDismiss = { canvas.dismissStickyNoteEditor() },
                            )
                        }
                        com.xnotes.ui.LongPressMenu(canvas, onInsertImageAt = { c -> actions.onInsertCanvasImage(editor, c) })
                        ZoomPill(canvas)
                        com.xnotes.ui.CanvasDebugOverlay(canvas)
                    }
                }
                }
            } else {
                // The format bar runs along the bottom of the resized column, so right over the soft keyboard.
                val strip: @Composable () -> Unit = { com.xnotes.ui.TextFormatBar(editor) }
                val islands: @Composable BoxScope.() -> Unit = {
                    ReadingIslands(
                        editor,
                        chrome,
                        fullscreen = actions.fullscreen,
                        onToggleFullscreen = actions.onToggleFullscreen,
                        onImportTemplate = actions.onImportTemplate,
                        onHome = actions.onOpenBackstage,
                        onClose = onClose,
                        refocus = { runCatching { focusRequester.requestFocus() } },
                        focused = seat == null || focused,
                    )
                }
                // Glass in this pane sees the page view through its backdrop.
                val glassShown = com.xnotes.ui.glass.LocalGlassLook.current.shown
                val backdrop = com.xnotes.ui.glass.rememberGlassBackdrop()
                val paneWindow = androidx.compose.ui.platform.LocalView.current
                val ownMenus = remember(paneWindow) { com.xnotes.ui.glass.GlassMenus(paneWindow) }
                val glassMenus = menus ?: ownMenus
                CompositionLocalProvider(
                    com.xnotes.ui.glass.LocalGlassBackdrop provides backdrop.takeIf { glassShown },
                    com.xnotes.ui.glass.LocalGlassMenus provides glassMenus,
                ) {
                ToolbarAround(bar, onCover = editor::setToolbarCover, onPlace = app::placeToolbar, strip = strip, reading = editor.readOnly, islands = islands, seat = seat, hidden = barAway) { floatingBar ->
                    val panel: @Composable (Modifier) -> Unit = { m ->
                        com.xnotes.ui.SidePanel(
                            editor,
                            onSharePages = { pages, asPdf -> actions.onSharePages(editor, pages, asPdf) },
                            onSavePagesAsPdf = { pages -> actions.onSavePagesAsPdf(editor, pages) },
                            onSavePagesAsImages = { pages -> actions.onSavePagesAsImages(editor, pages) },
                            onInsertPdf = { after -> actions.onInsertPdf(editor, after) },
                            onImportTemplate = actions.onImportTemplate,
                            onTemplateFromImage = actions.onTemplateFromImage,
                            modifier = m,
                        )
                    }
                    val page: @Composable (Modifier) -> Unit = { m ->
                        Box(modifier = m.fillMaxHeight().clipToBounds().endsPageSelection(editor)) {
                            Box(Modifier.fillMaxSize().then(if (glassShown) Modifier.glassSource(backdrop) else Modifier)) {
                                AndroidView(
                                    factory = { detached(editor.surfaces) },
                                    modifier = Modifier.fillMaxSize(),
                                    update = { editor.view.requestRender() }, // repaint on (re)attach so a push never flashes blank
                                )
                            }
                            editor.editingField?.let { field ->
                                com.xnotes.ui.TextEditorOverlay(editor, field)
                            }
                            floatingBar()
                            com.xnotes.ui.SelectionMenu(
                                editor,
                                onSaveAudio = { actions.onSaveAudio(editor, it) },
                                onShareAudio = { actions.onShareAudio(editor, it) },
                                onShareImage = actions.onShareImage,
                                onAskAi = {
                                    editor.captureSelectionForAskAi()?.let { cap -> actions.onQuickAskAi(editor, cap) }
                                },
                            )
                            com.xnotes.ui.LoopLassoButton(editor)
                            com.xnotes.ui.CropOverlay(editor)
                            com.xnotes.ui.ScreenshotMenu(
                                editor,
                                onShare = actions.onShareImage,
                                onAskAi = {
                                    editor.captureScreenshotForAskAi()?.let { cap -> actions.onQuickAskAi(editor, cap) }
                                },
                            )
                            com.xnotes.ui.TextStyleBar(editor)
                            com.xnotes.ui.LongPressMenu(editor, onInsertImageAt = { c -> actions.onInsertImage(editor, c) })
                            com.xnotes.ui.FlowEditMenu(editor)
                            editor.editingStickyNote?.let { (pageIdx, sticky) ->
                                com.xnotes.ui.StickyNoteEditDialog(
                                    sticky = sticky,
                                    onSave = { txt, col, kind, style -> editor.applyStickyNoteEdit(pageIdx, sticky, txt, col, kind, style) },
                                    onCollapse = { editor.setStickyNoteCollapsed(pageIdx, sticky, true) },
                                    onClearInk = { editor.clearStickyNoteStrokes(pageIdx, sticky) },
                                    onDismiss = { editor.dismissStickyNoteEditor() },
                                )
                            }
                            com.xnotes.ui.PdfSelectionMenu(editor)
                            com.xnotes.ui.MarkupNotePeek(editor)
                            com.xnotes.ui.MarkupMenu(editor)
                            com.xnotes.ui.MarkupNoteDialog(editor)
                            com.xnotes.ui.SlashMenu(editor)
                            com.xnotes.ui.EmojiMenu(editor)
                            com.xnotes.ui.FlowTableMenu(editor)
                            com.xnotes.ui.TableChrome(editor)
                            ZoomPill(editor)
                            SmartPageScrollbar(editor)
                        }
                    }
                    // The panel follows the toolbar: floating beside a floating bar, docked beside a docked one.
                    // Docked, it lies over the page's left edge and the pages keep clear of it as they do of the bar.
                    val floatingPanel = com.xnotes.ui.LocalToolbarLook.current.floating
                    val panelPx = if (!floatingPanel && editor.sidebarVisible) with(LocalDensity.current) { com.xnotes.ui.SIDE_PANEL_WIDTH.toPx().toDouble() } else 0.0
                    SideEffect { editor.setPanelCover(panelPx) }
                    Box(Modifier.fillMaxSize()) {
                        page(Modifier.fillMaxWidth())
                        if (editor.sidebarVisible) {
                            val clear = Modifier.padding(com.xnotes.ui.LocalToolbarCover.current)
                            panel(if (floatingPanel) clear.padding(8.dp) else clear)
                        }
                        if (closable && !editor.readOnly) {
                            com.xnotes.ui.SplitPaneHeaderBadge(
                                title = editor.title,
                                active = focused,
                                liveSync = app.isSameFileSplit,
                                onActivate = { app.focusPane(editor.pane) },
                                onClose = { actions.onClosePane(editor) },
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(com.xnotes.ui.LocalToolbarCover.current)
                                    .padding(top = 6.dp, end = 8.dp),
                            )
                        }
                        if (menus == null) com.xnotes.ui.glass.GlassMenuLayer(glassMenus)
                    }
                }
                }
            }
        }
        com.xnotes.ui.ColorDropOverlay(if (editor.canvasOpen) editor.infinite else editor)
    }
}

/**
 * The handle over the seam between two split panes. Dragging it moves the boundary along the split
 * axis, keeping both panes at least [MIN_PANE_RATIO] of it; double-tapping puts it back in the
 * middle. Only the line is painted — the margin either side of it is what the finger catches, and it
 * stays transparent so the panes it lies over show through.
 */
@Composable
private fun SplitDivider(
    sideBySide: Boolean,
    extentPx: Float,
    ratio: Float,
    onRatio: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    // Read inside the long-lived drag gesture, which does not restart as the ratio moves.
    val ratioNow = rememberUpdatedState(ratio)
    val onRatioNow = rememberUpdatedState(onRatio)
    var dragged by remember { mutableStateOf(0f) }
    Box(
        modifier = modifier
            .pointerInput(sideBySide, extentPx) {
                detectDragGestures(
                    onDragStart = { dragged = ratioNow.value },
                    onDrag = { change, drag ->
                        change.consume()
                        if (extentPx <= 0f) return@detectDragGestures
                        val along = if (sideBySide) drag.x else drag.y
                        dragged = (dragged + along / extentPx).coerceIn(MIN_PANE_RATIO, 1f - MIN_PANE_RATIO)
                        onRatioNow.value(dragged)
                    },
                )
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onRatioNow.value(0.5f) })
            },
        contentAlignment = Alignment.Center,
    ) {
        // The line itself plus a subtle centered drag handle pill so resizing is immediately discoverable.
        if (sideBySide) {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = (DIVIDER - DIVIDER_LINE) / 2)
                    .clip(RoundedCornerShape(DIVIDER_LINE / 2))
                    .background(palette.border.toComposeColor()),
            )
            Box(
                Modifier
                    .width(5.dp)
                    .height(36.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(palette.textDim.toComposeColor().copy(alpha = 0.55f)),
            )
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(vertical = (DIVIDER - DIVIDER_LINE) / 2)
                    .clip(RoundedCornerShape(DIVIDER_LINE / 2))
                    .background(palette.border.toComposeColor()),
            )
            Box(
                Modifier
                    .width(36.dp)
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(palette.textDim.toComposeColor().copy(alpha = 0.55f)),
            )
        }
    }
}

/**
 * Hands a reused View back to [AndroidView]. A pane's canvas can move to a fresh composition node
 * when the split opens or closes, and the new node parents the view itself, so it has to leave the
 * old parent first rather than throw.
 */
private fun <T : android.view.View> detached(view: T): T =
    view.also { (it.parent as? android.view.ViewGroup)?.removeView(it) }

/**
 * "Exporting to PDF…" dialog shown while a (possibly large) note is flattened to a PDF off the main
 * thread. An animated spinner runs through the preparing/page phases (where there's no meaningful
 * percentage), then a determinate ring fills 0→100% during the final write. Dismissing it (Cancel,
 * back, or tapping outside) aborts the export via [onCancel].
 */
@Composable
private fun PdfExportDialog(done: Int, total: Int, counting: String, onCancel: () -> Unit) {
    // Only the final PDF write has a meaningful, moving percentage (reported as byte progress with
    // total = -1, done a 0..1000 permille). Preparing and the page phase sit at 0% (the page loop is
    // near-instant on the common path), so show an animated spinner there instead of a frozen 0% ring,
    // and switch to the determinate ring + percentage once writing begins.
    val writing = total < 0
    val fraction = if (writing) (done / 1000f).coerceIn(0f, 1f) else 0f
    com.xnotes.ui.ProgressDialog(
        title = stringResource(R.string.exporting_pdf),
        detail = when {
            writing -> stringResource(R.string.writing_pdf)
            total == 0 -> stringResource(R.string.preparing)
            done < total -> stringResource(if (counting == "item") R.string.export_item_progress else R.string.export_page_progress, done, total)
            else -> pluralStringResource(if (counting == "item") R.plurals.export_writing_items else R.plurals.export_writing_pages, total, total)
        },
        fraction = fraction.takeIf { writing },
        inRing = "${(fraction * 100).roundToInt()}%",
        onCancel = onCancel,
    )
}

/**
 * Indeterminate spinner dialog: a turning ring, a [title], a "This may take a moment." line, and a
 * Cancel button. Shared by the "Importing…" (PDF/note copy) and "Opening note…" (off-thread read)
 * flows, neither of which has a meaningful percentage. Dismissing it (Cancel, back, or tapping
 * outside) calls [onCancel].
 */
@Composable
private fun SpinnerDialog(title: String, onCancel: () -> Unit) {
    com.xnotes.ui.ProgressDialog(title, stringResource(R.string.may_take_moment), onCancel = onCancel)
}

/**
 * Non-cancelable "Saving your notes…" dialog shown while a dirty note is flushed off the main thread
 * on close or pause, so quitting a large note shows progress instead of a frozen (ANR) screen.
 */
@Composable
private fun SavingDialog() {
    com.xnotes.ui.ProgressDialog(stringResource(R.string.saving_notes), stringResource(R.string.may_take_moment), onCancel = null)
}

/**
 * Indeterminate "Importing PDF…"/"Importing note…" dialog shown while a picked PDF (or `.xnote`) is
 * streamed into a new note off the main thread. Import has no natural page-by-page progress — the
 * cost is copying the (possibly large) source bytes — so it shows an animated spinner.
 */
@Composable
private fun PdfImportDialog(label: Int, onCancel: () -> Unit) = SpinnerDialog(stringResource(label), onCancel)

/**
 * Determinate "Importing PDFs…" dialog for a multi-file import: a ring filled by files finished plus
 * a running "%d of %d imported" line, so the count stays visible for the whole batch. Cancel stops
 * after the file in flight and keeps the ones already imported.
 */
@Composable
private fun PdfImportBatchDialog(done: Int, total: Int, onCancel: () -> Unit) {
    com.xnotes.ui.ProgressDialog(
        title = stringResource(R.string.importing_pdfs),
        detail = stringResource(R.string.import_progress, done, total),
        fraction = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f,
        inRing = "$done/$total",
        onCancel = onCancel,
    )
}

/**
 * Progress of an export of explorer picks. It keeps the screen on, since a sleeping device stalls a
 * long batch, and ignores taps beside it, so a stray one can't throw the export away.
 */
@Composable
private fun PdfBatchExportDialog(p: com.xnotes.platform.PdfBatch.Progress, onCancel: () -> Unit) {
    val canvas = com.xnotes.core.util.DocumentKind.ofName(p.name) == com.xnotes.core.util.DocumentKind.CANVAS
    val step = when {
        p.total < 0 || (p.total > 0 && p.done >= p.total) -> stringResource(R.string.export_writing_short)
        p.total > 0 -> stringResource(if (canvas) R.string.export_item_progress else R.string.export_page_progress, p.done + 1, p.total)
        else -> null
    }
    com.xnotes.ui.ProgressDialog(
        title = stringResource(if (p.count == 1) R.string.exporting_pdf else R.string.exporting_pdfs),
        detail = if (p.count == 0) stringResource(R.string.preparing)
        else listOfNotNull(com.xnotes.core.util.DocumentKind.stripSuffix(p.name), step).joinToString(" · "),
        fraction = p.fraction.takeIf { p.count != 0 },
        inRing = if (p.count > 1) "${p.index + 1}/${p.count}" else "${(p.fraction * 100).roundToInt()}%",
        dismissOnClickOutside = false,
        keepScreenOn = true,
        onCancel = onCancel,
    )
}

/** Queries the storage provider for a document's user-visible file name, if available. */
/** The types "Open with" and Share hand over for markdown, and its usual extensions. */
private val MARKDOWN_TYPES = setOf("text/markdown", "text/x-markdown")
private val MARKDOWN_EXTENSIONS = setOf("md", "markdown")
private const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
private val DOCX_TYPES = setOf(DOCX_MIME)

/** What the import filters take: a PDF becomes a note/PDF, markdown a note, and Word (.docx) converts to a real PDF copy. */
private val IMPORT_TYPES = MARKDOWN_TYPES + DOCX_TYPES + "application/pdf"

private fun displayNameOf(resolver: android.content.ContentResolver, uri: Uri): String? = runCatching {
    resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (i >= 0) c.getString(i) else null
        } else null
    }
}.getOrNull()
