package com.xnotes.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.R
import com.xnotes.core.util.DocumentKind
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Target payload for the direct formatted `.md` reader (Item 27 — Option A1). */
internal data class MarkdownReaderTarget(
    val uri: String,
    val name: String,
)

/**
 * Full-screen read-only formatted Markdown + LaTeX viewer (Item 27 — Option A1).
 *
 * - Opens `.md` files directly from the Explorer without creating duplicate `.xnote` files.
 * - Reuses the unified [MarkdownMathDocumentView] (`LazyColumn` + native [com.xnotes.platform.MathRendering])
 *   for 2 GB RAM safety, Light/Dark Mode, Arabic RTL, GFM tables, callouts, and real LaTeX equations.
 * - Offers comfortable reading controls (search with jump-to-match, font zoom A-/A+, Day/Night toggle)
 *   plus 1-tap quick actions: Convert to `.xnote`, Save as `.pdf`, AI Summary / Mind Map, and Share.
 */
@Composable
internal fun MarkdownReaderScreen(
    editor: Editor,
    target: MarkdownReaderTarget,
    busyAction: Boolean,
    onClose: () -> Unit,
    onConvertToXnote: (uri: String) -> Unit,
    onSaveAsPdf: (stem: String, markdown: String) -> Unit,
    onAiStudy: (uri: String, name: String) -> Unit,
    onShare: (uri: String) -> Unit,
) {
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val stem = remember(target.name) { DocumentKind.stripSuffix(target.name).ifBlank { target.name } }

    var readState by remember(target.uri) { mutableStateOf<Editor.MarkdownReadResult?>(null) }
    var blocks by remember(target.uri) { mutableStateOf<List<MdPreviewBlock>>(emptyList()) }
    var fontScale by rememberSaveable { mutableFloatStateOf(1.05f) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var activeMatchIdx by remember { mutableIntStateOf(0) }

    BackHandler(onBack = onClose)

    LaunchedEffect(target.uri) {
        readState = null
        blocks = emptyList()
        val result = withContext(Dispatchers.IO) {
            editor.readMarkdownSafe(target.uri)
        }
        val parsed = if (result is Editor.MarkdownReadResult.Ok) {
            withContext(Dispatchers.Default) {
                parseMarkdownPreviewBlocks(result.text)
            }
        } else {
            emptyList()
        }
        blocks = parsed
        readState = result
    }

    val loadedText = (readState as? Editor.MarkdownReadResult.Ok)?.text
    val matchIndices = remember(blocks, searchQuery) {
        findMatchingMarkdownBlockIndices(blocks, searchQuery)
    }

    LaunchedEffect(matchIndices) {
        activeMatchIdx = 0
        if (matchIndices.isNotEmpty()) {
            listState.animateScrollToItem(matchIndices[0])
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg.toComposeColor()),
    ) {
        // --- Top Bar ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.surface.toComposeColor())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onClose, modifier = Modifier.size(38.dp)) {
                Icon(
                    imageVector = XnotesIcons.arrowLeft,
                    contentDescription = stringResource(R.string.back),
                    tint = palette.text.toComposeColor(),
                    modifier = Modifier.size(20.dp),
                )
            }
            Box(
                modifier = Modifier
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(palette.accent.toComposeColor().copy(alpha = 0.14f))
                    .border(1.dp, palette.accent.toComposeColor().copy(alpha = 0.4f), MaterialTheme.shapes.extraSmall)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "MD",
                    color = palette.accent.toComposeColor(),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = stem,
                color = palette.text.toComposeColor(),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
            )

            // Font size controls (A- / A+)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier
                    .clip(CircleShape)
                    .background(palette.bg.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), CircleShape)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(enabled = fontScale > 0.8f) {
                            fontScale = ((fontScale - 0.1f) * 10f).roundToInt() / 10f
                        }
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "A−",
                        color = if (fontScale > 0.8f) palette.text.toComposeColor() else palette.border.toComposeColor(),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = "${(fontScale * 100f).roundToInt()}%",
                    color = palette.textDim.toComposeColor(),
                    fontSize = 10.5.sp,
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(enabled = fontScale < 1.6f) {
                            fontScale = ((fontScale + 0.1f) * 10f).roundToInt() / 10f
                        }
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "A+",
                        color = if (fontScale < 1.6f) palette.text.toComposeColor() else palette.border.toComposeColor(),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // Search toggle
            IconButton(
                onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) searchQuery = ""
                },
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = XnotesIcons.search,
                    contentDescription = stringResource(R.string.md_viewer_search),
                    tint = if (searchOpen) palette.accent.toComposeColor() else palette.text.toComposeColor(),
                    modifier = Modifier.size(18.dp),
                )
            }

            // Day / Night toggle
            IconButton(
                onClick = { editor.toggleLightDarkMode() },
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = if (palette.isDark) XnotesIcons.sun else XnotesIcons.moon,
                    contentDescription = stringResource(if (palette.isDark) R.string.switch_to_light else R.string.switch_to_dark),
                    tint = palette.text.toComposeColor(),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // --- Quick Action Strip ---
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.surface.toComposeColor())
                .horizontalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ReaderActionChip(
                icon = XnotesIcons.file,
                label = stringResource(R.string.md_viewer_convert_xnote),
                primary = true,
                enabled = !busyAction && loadedText != null,
                onClick = { onConvertToXnote(target.uri) },
            )
            ReaderActionChip(
                icon = XnotesIcons.pdf,
                label = stringResource(R.string.md_viewer_save_pdf),
                primary = false,
                enabled = !busyAction && loadedText != null,
                onClick = { loadedText?.let { onSaveAsPdf(stem, it) } },
            )
            ReaderActionChip(
                icon = XnotesIcons.sparkles,
                label = stringResource(R.string.md_viewer_ai_study),
                primary = false,
                enabled = !busyAction && loadedText != null,
                onClick = { onAiStudy(target.uri, target.name) },
            )
            ReaderActionChip(
                icon = XnotesIcons.share,
                label = stringResource(R.string.share),
                primary = false,
                enabled = !busyAction,
                onClick = { onShare(target.uri) },
            )
        }

        // --- Collapsible Search Bar ---
        if (searchOpen) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.surface.toComposeColor())
                    .padding(start = 12.dp, end = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it.take(80) },
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = stringResource(R.string.md_viewer_search_hint),
                            fontSize = 12.5.sp,
                            color = palette.textDim.toComposeColor(),
                        )
                    },
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 13.sp,
                        color = palette.text.toComposeColor(),
                    ),
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(28.dp)) {
                                Icon(XnotesIcons.close, null, tint = palette.textDim.toComposeColor(), modifier = Modifier.size(14.dp))
                            }
                        }
                    } else null,
                    modifier = Modifier.weight(1f),
                )
                if (searchQuery.isNotBlank()) {
                    Text(
                        text = if (matchIndices.isEmpty()) {
                            stringResource(R.string.md_viewer_no_matches)
                        } else {
                            "${activeMatchIdx + 1}/${matchIndices.size}"
                        },
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.5.sp,
                    )
                    IconButton(
                        enabled = matchIndices.isNotEmpty(),
                        onClick = {
                            if (matchIndices.isNotEmpty()) {
                                activeMatchIdx = (activeMatchIdx - 1 + matchIndices.size) % matchIndices.size
                                scope.launch { listState.animateScrollToItem(matchIndices[activeMatchIdx]) }
                            }
                        },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(XnotesIcons.arrowUp, null, tint = palette.text.toComposeColor(), modifier = Modifier.size(16.dp))
                    }
                    IconButton(
                        enabled = matchIndices.isNotEmpty(),
                        onClick = {
                            if (matchIndices.isNotEmpty()) {
                                activeMatchIdx = (activeMatchIdx + 1) % matchIndices.size
                                scope.launch { listState.animateScrollToItem(matchIndices[activeMatchIdx]) }
                            }
                        },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(XnotesIcons.arrowDown, null, tint = palette.text.toComposeColor(), modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        HorizontalDivider(color = palette.border.toComposeColor())

        // --- Body ---
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            when (val state = readState) {
                null -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = palette.accent.toComposeColor())
                    }
                }
                is Editor.MarkdownReadResult.Ok -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 860.dp),
                    ) {
                        MarkdownMathDocumentView(
                            markdown = state.text,
                            fontScale = fontScale,
                            searchQuery = searchQuery,
                            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
                            listState = listState,
                            preParsedBlocks = blocks,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Editor.MarkdownReadResult.Empty -> {
                    ReaderStateMessage(
                        icon = XnotesIcons.markdown,
                        message = stringResource(R.string.md_viewer_empty),
                    )
                }
                Editor.MarkdownReadResult.TooLarge -> {
                    ReaderStateMessage(
                        icon = XnotesIcons.info,
                        message = stringResource(R.string.md_viewer_too_large),
                        isError = true,
                    )
                }
                Editor.MarkdownReadResult.Error -> {
                    ReaderStateMessage(
                        icon = XnotesIcons.info,
                        message = stringResource(R.string.md_viewer_err_read),
                        isError = true,
                    )
                }
            }

            if (busyAction) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(palette.bg.toComposeColor().copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = palette.accent.toComposeColor())
                }
            }
        }
    }
}

@Composable
private fun ReaderActionChip(
    icon: ImageVector,
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val bg = when {
        primary -> palette.accent.toComposeColor().copy(alpha = if (enabled) 0.16f else 0.06f)
        else -> palette.bg.toComposeColor()
    }
    val border = when {
        primary && enabled -> palette.accent.toComposeColor()
        else -> palette.border.toComposeColor()
    }
    val fg = when {
        !enabled -> palette.border.toComposeColor()
        primary -> palette.accent.toComposeColor()
        else -> palette.text.toComposeColor()
    }
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, border, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun ReaderStateMessage(
    icon: ImageVector,
    message: String,
    isError: Boolean = false,
) {
    val palette = LocalPalette.current
    val tint = if (isError) palette.danger.toComposeColor() else palette.textDim.toComposeColor()
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(34.dp))
            Text(
                text = message,
                color = tint,
                fontSize = 14.sp,
            )
        }
    }
}
