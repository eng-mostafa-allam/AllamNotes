package com.xnotes.ui

import android.view.MotionEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.R
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/** Auto-hide delay after scrolling or scrubbing stops (1.8 seconds). */
private const val SCROLLBAR_HIDE_DELAY_MS = 1800L
private val THUMB_HEIGHT = 48.dp
private val TRACK_TOUCH_WIDTH = 34.dp
private val PILL_TOUCH_SLOP_DP = 10.dp

/**
 * Smart side scrollbar with a compact page-number pill (`current / total`) for multi-page
 * PDF and `.xnote` documents:
 * - Auto-appears on scroll and smoothly fades out after ~1.8s of inactivity.
 * - Supports finger Fast Scrubbing along the vertical track for instant page jumping.
 * - Tapping the page pill opens a quick "Go to Page" dialog.
 * - Completely ignores stylus / eraser touches (`TOOL_TYPE_STYLUS`, `TOOL_TYPE_ERASER`) and
 *   forwards them seamlessly to the underlying CanvasView so writing near the edge never misfires.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun BoxScope.SmartPageScrollbar(editor: Editor) {
    val pageCount = editor.pageCount
    if (pageCount <= 1 || editor.canvasOpen) return

    val palette = LocalPalette.current
    val density = LocalDensity.current

    var visible by remember(editor) { mutableStateOf(false) }
    var dragging by remember(editor) { mutableStateOf(false) }
    var forwardingStylus by remember(editor) { mutableStateOf(false) }
    var showGoToPage by remember(editor) { mutableStateOf(false) }
    var armed by remember(editor) { mutableIntStateOf(0) }
    var dragFraction by remember(editor) { mutableFloatStateOf(0f) }

    // Surface the scrollbar whenever the document scrolls or changes page.
    LaunchedEffect(editor.scrollActivityTick) {
        if (editor.scrollActivityTick > 0) {
            visible = true
            armed++
        }
    }

    // Auto-hide after inactivity unless the user is actively scrubbing or typing a page number.
    LaunchedEffect(armed, dragging, showGoToPage) {
        if (armed > 0 && !dragging && !showGoToPage) {
            delay(SCROLLBAR_HIDE_DELAY_MS)
            visible = false
        }
    }

    val fraction = (if (dragging) dragFraction else editor.scrollFraction).coerceIn(0f, 1f)
    val currentPage = (editor.pageIndex + 1).coerceIn(1, pageCount)

    // Keep the overlay mounted while visible, dragging, or finishing a forwarded stylus stroke.
    val mounted = visible || dragging || forwardingStylus
    if (mounted) {
        val cover = LocalToolbarCover.current
        BoxWithConstraints(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(cover)
                .padding(top = 18.dp, bottom = 18.dp, end = 6.dp),
        ) {
            val trackHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
            val thumbHeightPx = with(density) { THUMB_HEIGHT.toPx() }
            val travelPx = (trackHeightPx - thumbHeightPx).coerceAtLeast(1f)
            val thumbTopPx = (travelPx * fraction).roundToInt()
            val slopPx = with(density) { PILL_TOUCH_SLOP_DP.toPx() }

            // Track finger down position to distinguish tap on pill vs scrub drag.
            var pillDownX by remember { mutableFloatStateOf(0f) }
            var pillDownY by remember { mutableFloatStateOf(0f) }
            var pillMoved by remember { mutableStateOf(false) }

            fun forwardToCanvas(ev: MotionEvent): Boolean {
                val canvasView = editor.view
                val loc = IntArray(2)
                canvasView.getLocationOnScreen(loc)
                val copy = MotionEvent.obtain(ev)
                copy.offsetLocation(ev.rawX - ev.x - loc[0], ev.rawY - ev.y - loc[1])
                val handled = canvasView.dispatchTouchEvent(copy)
                copy.recycle()
                return handled
            }

            fun isStylusEvent(ev: MotionEvent): Boolean {
                val t = ev.getToolType(0)
                return t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER
            }

            fun scrubAtTrackY(yPx: Float) {
                val f = ((yPx - thumbHeightPx / 2f) / travelPx).coerceIn(0f, 1f)
                dragFraction = f
                editor.scrubToFraction(f)
                armed++
            }

            AnimatedVisibility(
                visible = visible || dragging || forwardingStylus,
                enter = fadeIn(tween(130)),
                exit = fadeOut(tween(240)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .alpha(if (forwardingStylus) 0f else 1f),
            ) {
                Box(modifier = Modifier.fillMaxHeight()) {
                    // Compact Page Pill positioned right beside the thumb; tap to open Go to Page.
                    val pillShape = CircleShape
                    val pillBg = palette.panel.toComposeColor().copy(alpha = if (dragging) 0.96f else 0.86f)
                    val pillBorder = if (dragging) palette.accent.toComposeColor() else palette.border.toComposeColor()
                    val figures = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")

                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset { IntOffset(-with(density) { (TRACK_TOUCH_WIDTH + 4.dp).roundToPx() }, thumbTopPx + ((thumbHeightPx - with(density) { 30.dp.toPx() }) / 2f).roundToInt()) }
                            .height(30.dp)
                            .shadow(if (dragging) 6.dp else 3.dp, pillShape)
                            .clip(pillShape)
                            .background(pillBg)
                            .border(1.dp, pillBorder, pillShape)
                            .pointerInteropFilter { ev ->
                                if (forwardingStylus || isStylusEvent(ev)) {
                                    when (ev.actionMasked) {
                                        MotionEvent.ACTION_DOWN -> {
                                            forwardingStylus = true
                                            visible = false
                                        }
                                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                            forwardingStylus = false
                                        }
                                    }
                                    return@pointerInteropFilter forwardToCanvas(ev)
                                }
                                when (ev.actionMasked) {
                                    MotionEvent.ACTION_DOWN -> {
                                        pillDownX = ev.rawX
                                        pillDownY = ev.rawY
                                        pillMoved = false
                                        armed++
                                        true
                                    }
                                    MotionEvent.ACTION_MOVE -> {
                                        if (abs(ev.rawX - pillDownX) > slopPx || abs(ev.rawY - pillDownY) > slopPx) {
                                            pillMoved = true
                                        }
                                        true
                                    }
                                    MotionEvent.ACTION_UP -> {
                                        if (!pillMoved) {
                                            showGoToPage = true
                                            armed++
                                        }
                                        true
                                    }
                                    MotionEvent.ACTION_CANCEL -> true
                                    else -> false
                                }
                            }
                            .padding(horizontal = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "$currentPage",
                            color = palette.text.toComposeColor(),
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = figures,
                        )
                        Text(
                            text = "/ $pageCount",
                            color = palette.textDim.toComposeColor(),
                            fontSize = 11.5.sp,
                            style = figures,
                        )
                    }

                    // Right-edge vertical scrubber track + thumb (finger-only, stylus passes through to canvas).
                    val thumbWidth by animateDpAsState(if (dragging) 10.dp else 6.dp, tween(110), label = "thumbW")
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .width(TRACK_TOUCH_WIDTH)
                            .fillMaxHeight()
                            .pointerInteropFilter { ev ->
                                if (forwardingStylus || isStylusEvent(ev)) {
                                    when (ev.actionMasked) {
                                        MotionEvent.ACTION_DOWN -> {
                                            forwardingStylus = true
                                            visible = false
                                        }
                                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                            forwardingStylus = false
                                        }
                                    }
                                    return@pointerInteropFilter forwardToCanvas(ev)
                                }
                                when (ev.actionMasked) {
                                    MotionEvent.ACTION_DOWN -> {
                                        dragging = true
                                        visible = true
                                        scrubAtTrackY(ev.y)
                                        true
                                    }
                                    MotionEvent.ACTION_MOVE -> {
                                        if (dragging) scrubAtTrackY(ev.y)
                                        true
                                    }
                                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                        dragging = false
                                        armed++
                                        true
                                    }
                                    else -> false
                                }
                            },
                    ) {
                        // Subtle track rail shown while dragging for visual guidance.
                        if (dragging) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .padding(end = 3.dp)
                                    .width(4.dp)
                                    .fillMaxHeight()
                                    .clip(CircleShape)
                                    .background(palette.border.toComposeColor().copy(alpha = 0.45f)),
                            )
                        }
                        // Draggable thumb handle.
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset { IntOffset(0, thumbTopPx) }
                                .padding(end = 1.dp)
                                .width(thumbWidth)
                                .height(THUMB_HEIGHT)
                                .clip(CircleShape)
                                .background(
                                    if (dragging) palette.accent.toComposeColor()
                                    else palette.textDim.toComposeColor().copy(alpha = 0.62f),
                                )
                                .border(
                                    width = 1.dp,
                                    color = palette.panel.toComposeColor().copy(alpha = 0.7f),
                                    shape = CircleShape,
                                ),
                        )
                    }
                }
            }
        }
    }

    if (showGoToPage) {
        GoToPageDialog(
            currentPage = currentPage,
            pageCount = pageCount,
            onGo = { pageOneBased ->
                showGoToPage = false
                editor.goToPage((pageOneBased - 1).coerceIn(0, pageCount - 1))
                armed++
            },
            onDismiss = {
                showGoToPage = false
                armed++
            },
        )
    }
}

@Composable
private fun GoToPageDialog(
    currentPage: Int,
    pageCount: Int,
    onGo: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val initial = currentPage.toString()
    var input by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    var error by remember { mutableStateOf<String?>(null) }
    val invalidText = stringResource(R.string.go_to_page_invalid, pageCount)

    fun submit() {
        val parsed = input.text.trim().toIntOrNull()
        if (parsed == null || parsed !in 1..pageCount) {
            error = invalidText
        } else {
            onGo(parsed)
        }
    }

    SheetDialog(
        title = stringResource(R.string.go_to_page_title),
        onDismiss = onDismiss,
        width = 300.dp,
        foot = {
            ConfirmButtons(
                confirm = stringResource(R.string.go),
                onCancel = onDismiss,
                enabled = input.text.isNotBlank(),
                onConfirm = ::submit,
            )
        },
    ) {
        DialogField(
            value = input,
            onValueChange = { next ->
                val digitsOnly = next.text.filter { it.isDigit() }.take(pageCount.toString().length + 1)
                input = next.copy(text = digitsOnly, selection = TextRange(digitsOnly.length.coerceAtMost(next.selection.end)))
                error = null
            },
            placeholder = stringResource(R.string.go_to_page_hint, pageCount),
            error = error,
            autoFocus = true,
            onDone = ::submit,
            onEscape = onDismiss,
        )
    }
}
