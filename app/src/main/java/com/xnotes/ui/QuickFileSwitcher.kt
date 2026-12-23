package com.xnotes.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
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
import kotlinx.coroutines.withContext

/**
 * Quick File Switcher popup anchored to the top toolbar while a PDF or note is open.
 * Lets the user jump in one tap to another file in the same folder, browse up/down into any other
 * folder, or switch to a recent document — without closing the editor or allocating extra caches.
 */
@Composable
internal fun QuickFileSwitcherButton(
    editor: Editor,
    onOpenFile: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        ToolbarIcon(
            icon = XnotesIcons.folderOpen,
            contentDescription = stringResource(R.string.quick_file_switcher),
            active = open,
        ) { open = !open }
        if (open) {
            QuickFileSwitcherPopup(
                editor = editor,
                onPickFile = { uri ->
                    open = false
                    if (uri != editor.currentUri) onOpenFile(uri)
                },
                onDismiss = { open = false },
            )
        }
    }
}

@Composable
internal fun QuickFileSwitcherPopup(
    editor: Editor,
    onPickFile: (String) -> Unit,
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.quick_file_switcher),
    seedUri: String? = editor.currentUri,
) {
    ToolMenu(
        title = title,
        onDismiss = onDismiss,
        width = 330.dp,
    ) {
        QuickFilePickerBody(
            editor = editor,
            seedUri = seedUri,
            onPickFile = onPickFile,
        )
    }
}

@Composable
internal fun QuickFilePickerBody(
    editor: Editor,
    seedUri: String? = editor.currentUri,
    onPickFile: (String) -> Unit,
) {
    val palette = LocalPalette.current
    val root = editor.browseRoot
    var showRecent by remember { mutableStateOf(root == null) }
    var filter by remember { mutableStateOf("") }
    // Folder navigation stack: (docId, displayName). Seeded to the open document's own parent folder.
    val stack = remember(root) { mutableStateListOf<Pair<String, String>>() }
    var initialized by remember(root) { mutableStateOf(false) }

    val rootDocId = remember(root) { root?.let { runCatching { editor.browseRootDocId(it) }.getOrNull() } }
    val rootName by produceState(root?.let { editor.cachedRootName(it) } ?: "", root) {
        value = if (root != null) withContext(Dispatchers.IO) { editor.browseRootName(root) } ?: "" else ""
    }

    LaunchedEffect(root, seedUri) {
        if (root == null || initialized) return@LaunchedEffect
        val current = seedUri
        val parentUri = if (current != null) {
            withContext(Dispatchers.IO) { editor.parentFolderUriOf(root, current) }
        } else null
        val chain = if (parentUri != null) {
            withContext(Dispatchers.IO) { editor.folderChain(root, parentUri) }
        } else null
        stack.clear()
        if (chain != null) stack.addAll(chain)
        initialized = true
    }

    val currentDocId = if (stack.isEmpty()) rootDocId else stack.last().first
    val folderEntries by produceState<List<BrowseEntry>?>(
        if (root != null && currentDocId != null) editor.cachedChildren(root, currentDocId) else emptyList(),
        root, currentDocId, showRecent,
    ) {
        if (root == null || currentDocId == null || showRecent) return@produceState
        value = withContext(Dispatchers.IO) { editor.browseChildren(root, currentDocId) }
    }

    val recents = remember(editor.recentDocs) { editor.recentDocs }
    val currentUri = seedUri

    Column(Modifier.fillMaxWidth()) {
        // Folder vs Recent toggle pills
        if (root != null) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SwitcherTab(
                    label = stringResource(R.string.quick_switcher_folder),
                    selected = !showRecent,
                    modifier = Modifier.weight(1f),
                ) { showRecent = false }
                SwitcherTab(
                    label = stringResource(R.string.quick_switcher_recent),
                    selected = showRecent,
                    modifier = Modifier.weight(1f),
                ) { showRecent = true }
            }
        }

        // Quick search filter
        Row(
            Modifier
                .fillMaxWidth()
                .height(36.dp)
                .clip(MaterialTheme.shapes.small)
                .background(panelColors().raised)
                .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.small)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(XnotesIcons.search, null, tint = palette.textDim.toComposeColor(), modifier = Modifier.size(15.dp))
            Box(Modifier.weight(1f)) {
                if (filter.isEmpty()) {
                    Text(
                        stringResource(R.string.quick_switcher_filter),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 13.sp,
                        maxLines = 1,
                    )
                }
                BasicTextField(
                    value = filter,
                    onValueChange = { filter = it },
                    singleLine = true,
                    textStyle = TextStyle(color = palette.text.toComposeColor(), fontSize = 13.sp),
                    cursorBrush = SolidColor(palette.accent.toComposeColor()),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (filter.isNotEmpty()) {
                Icon(
                    XnotesIcons.close, null,
                    tint = palette.textDim.toComposeColor(),
                    modifier = Modifier.size(15.dp).clickable { filter = "" },
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        if (!showRecent && root != null) {
            // Current folder bar with clear Back button
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (stack.isNotEmpty()) {
                    Row(
                        Modifier
                            .clip(MaterialTheme.shapes.small)
                            .background(panelColors().raised)
                            .clickable {
                                stack.removeAt(stack.lastIndex)
                                filter = ""
                            }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            XnotesIcons.arrowLeft,
                            stringResource(R.string.quick_switcher_parent),
                            tint = palette.accent.toComposeColor(),
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            stringResource(R.string.folder_back),
                            color = palette.accent.toComposeColor(),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                Icon(XnotesIcons.folder, null, tint = palette.textDim.toComposeColor(), modifier = Modifier.size(15.dp))
                Text(
                    text = stack.lastOrNull()?.second ?: rootName.ifEmpty { stringResource(R.string.folder) },
                    color = palette.text.toComposeColor(),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            val needle = filter.trim()
            val items = remember(folderEntries, needle) {
                val list = folderEntries.orEmpty()
                if (needle.isEmpty()) list
                else list.filter { DocumentKind.stripSuffix(it.name).contains(needle, ignoreCase = true) }
            }

            if (folderEntries == null) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 22.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.material3.CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = palette.accent.toComposeColor(),
                    )
                }
            } else if (items.isEmpty()) {
                Text(
                    stringResource(R.string.quick_switcher_empty),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 18.dp, horizontal = 8.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items.forEach { entry ->
                        val isCurrent = !entry.isDir && currentUri != null && editor.isSameDocument(currentUri, entry.documentUri)
                        val icon = when {
                            entry.isDir -> XnotesIcons.folder
                            DocumentKind.ofName(entry.name) == DocumentKind.PDF -> XnotesIcons.pdf
                            DocumentKind.ofName(entry.name) == DocumentKind.DOCX -> XnotesIcons.word
                            DocumentKind.ofName(entry.name) == DocumentKind.MARKDOWN -> XnotesIcons.markdown
                            DocumentKind.ofName(entry.name) == DocumentKind.CANVAS -> XnotesIcons.canvas
                            else -> XnotesIcons.file
                        }
                        val label = if (entry.isDir) entry.name else DocumentKind.stripSuffix(entry.name)
                        SwitcherRow(
                            icon = icon,
                            label = label,
                            isFolder = entry.isDir,
                            isCurrent = isCurrent,
                        ) {
                            if (entry.isDir) {
                                val docId = runCatching { editor.browseDocId(entry.documentUri) }.getOrNull()
                                if (docId != null) {
                                    stack.add(docId to entry.name)
                                    filter = ""
                                }
                            } else {
                                onPickFile(entry.documentUri)
                            }
                        }
                    }
                }
            }
        } else {
            val needle = filter.trim()
            val filtered = remember(recents, needle) {
                if (needle.isEmpty()) recents
                else recents.filter { DocumentKind.stripSuffix(it.name).contains(needle, ignoreCase = true) }
            }
            if (filtered.isEmpty()) {
                Text(
                    stringResource(R.string.quick_switcher_empty),
                    color = palette.textDim.toComposeColor(),
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 18.dp, horizontal = 8.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    filtered.forEach { rec ->
                        val isCurrent = currentUri != null && editor.isSameDocument(currentUri, rec.uri)
                        val icon = when (DocumentKind.ofName(rec.name)) {
                            DocumentKind.PDF -> XnotesIcons.pdf
                            DocumentKind.DOCX -> XnotesIcons.word
                            DocumentKind.MARKDOWN -> XnotesIcons.markdown
                            DocumentKind.CANVAS -> XnotesIcons.canvas
                            else -> XnotesIcons.file
                        }
                        SwitcherRow(
                            icon = icon,
                            label = DocumentKind.stripSuffix(rec.name),
                            isFolder = false,
                            isCurrent = isCurrent,
                        ) { onPickFile(rec.uri) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitcherTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val shape = MaterialTheme.shapes.small
    Box(
        modifier
            .height(32.dp)
            .clip(shape)
            .background(if (selected) palette.selectionBackground.toComposeColor() else panelColors().raised)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = (if (selected) palette.selectionForeground else palette.textDim).toComposeColor(),
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
private fun SwitcherRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    isFolder: Boolean,
    isCurrent: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val shape = MaterialTheme.shapes.small
    val fg = (if (isCurrent) palette.selectionForeground else palette.text).toComposeColor()
    val tint = when {
        isCurrent -> palette.selectionForeground.toComposeColor()
        isFolder -> palette.accent.toComposeColor()
        else -> palette.textDim.toComposeColor()
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(shape)
            .background(if (isCurrent) palette.selectionBackground.toComposeColor() else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
        Text(
            label,
            color = fg,
            fontSize = 13.5.sp,
            fontWeight = if (isCurrent || isFolder) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (isFolder) {
            Icon(XnotesIcons.chevronRight, null, tint = palette.textDim.toComposeColor(), modifier = Modifier.size(15.dp))
        } else if (isCurrent) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(palette.accent.toComposeColor()))
        }
    }
}
