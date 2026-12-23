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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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

/**
 * Top-left Side-by-Side toolbar button placed right next to the Pages Sidebar button.
 *
 * - In single-pane mode: opens a quick menu with "Same File Side-by-Side" and "Choose Another File".
 * - In split-pane mode: lets the user change the second file, switch to same-file sync, swap panes,
 *   or close the second pane and return to single view.
 */
@Composable
internal fun SplitViewToolbarButton(
    editor: Editor,
    inSplit: Boolean,
    isSameFileSplit: Boolean,
    onOpenSameFile: () -> Unit,
    onOpenSecondFile: (String) -> Unit,
    onSwapPanes: () -> Unit,
    onCloseSecondPane: () -> Unit,
    onOpenMenu: () -> Unit = {},
) {
    var menuOpen by remember { mutableStateOf(false) }
    var pickingFile by remember { mutableStateOf(false) }

    Box {
        ToolbarIcon(
            icon = XnotesIcons.split,
            contentDescription = stringResource(R.string.split_view),
            active = inSplit || menuOpen || pickingFile,
        ) {
            onOpenMenu()
            if (pickingFile) {
                pickingFile = false
                menuOpen = false
            } else {
                menuOpen = !menuOpen
            }
        }

        if (menuOpen && !pickingFile) {
            ToolMenu(
                title = stringResource(R.string.split_view),
                onDismiss = { menuOpen = false },
                width = 272.dp,
            ) {
                if (!inSplit) {
                    SplitMenuRow(
                        icon = XnotesIcons.split,
                        title = stringResource(R.string.split_same_file),
                        subtitle = stringResource(R.string.split_same_file_detail),
                    ) {
                        menuOpen = false
                        onOpenSameFile()
                    }
                    Spacer(Modifier.height(4.dp))
                    SplitMenuRow(
                        icon = XnotesIcons.folderOpen,
                        title = stringResource(R.string.split_choose_another),
                        subtitle = stringResource(R.string.split_choose_another_detail),
                    ) {
                        menuOpen = false
                        pickingFile = true
                    }
                } else {
                    SplitMenuRow(
                        icon = XnotesIcons.folderOpen,
                        title = stringResource(R.string.split_change_second),
                    ) {
                        menuOpen = false
                        pickingFile = true
                    }
                    if (!isSameFileSplit) {
                        Spacer(Modifier.height(4.dp))
                        SplitMenuRow(
                            icon = XnotesIcons.split,
                            title = stringResource(R.string.split_same_file),
                            subtitle = stringResource(R.string.split_same_file_detail),
                        ) {
                            menuOpen = false
                            onOpenSameFile()
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    SplitMenuRow(
                        icon = XnotesIcons.swapSides,
                        title = stringResource(R.string.split_swap_panes),
                    ) {
                        menuOpen = false
                        onSwapPanes()
                    }
                    Spacer(Modifier.height(4.dp))
                    SplitMenuRow(
                        icon = XnotesIcons.close,
                        title = stringResource(R.string.split_close_second),
                        danger = true,
                    ) {
                        menuOpen = false
                        onCloseSecondPane()
                    }
                }
            }
        }

        if (pickingFile) {
            QuickFileSwitcherPopup(
                editor = editor,
                title = stringResource(if (inSplit) R.string.split_change_second else R.string.split_pick_second_title),
                onPickFile = { uri ->
                    pickingFile = false
                    onOpenSecondFile(uri)
                },
                onDismiss = { pickingFile = false },
            )
        }
    }
}

@Composable
private fun SplitMenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val fg = if (danger) palette.danger.toComposeColor() else palette.text.toComposeColor()
    val iconTint = if (danger) palette.danger.toComposeColor() else palette.accent.toComposeColor()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(panelColors().raised)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, tint = iconTint, modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                color = fg,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    color = palette.textDim.toComposeColor(),
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Compact corner indicator rendered on each pane in split mode (clear of the toolbar via
 * [LocalToolbarCover]). Shows active focus status, optional "Live Sync" pill for same-file mode,
 * lets the user tap to activate that pane, and provides a 1-tap close button for each pane.
 */
@Composable
internal fun SplitPaneHeaderBadge(
    title: String,
    active: Boolean,
    liveSync: Boolean,
    onActivate: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalPalette.current
    val bg = palette.panel.toComposeColor().copy(alpha = if (active) 0.94f else 0.82f)
    val border = (if (active) palette.accent else palette.border).toComposeColor()
    val fg = (if (active) palette.text else palette.textDim).toComposeColor()

    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(bg)
            .border(if (active) 1.25.dp else 1.dp, border, CircleShape)
            .clickable(onClick = onActivate)
            .padding(start = 10.dp, end = 4.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background((if (active) palette.accent else palette.textDim).toComposeColor().copy(alpha = if (active) 1f else 0.45f)),
        )
        Text(
            text = title.ifBlank { stringResource(R.string.untitled) },
            color = fg,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 140.dp),
        )
        if (liveSync) {
            Text(
                text = stringResource(R.string.split_live_sync_badge),
                color = palette.accent.toComposeColor(),
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(palette.accent.toComposeColor().copy(alpha = 0.14f))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .clickable(onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = XnotesIcons.close,
                contentDescription = stringResource(R.string.close_pane),
                tint = fg,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

/**
 * Dialog launched from Backstage's per-file "Open Side-by-Side" action: lets the user open the file
 * side-by-side with itself (live-synced) in one tap, or pick a second file right inside the dialog.
 */
@Composable
internal fun BackstageSplitDialog(
    entry: BrowseEntry,
    editor: Editor,
    onSameFile: () -> Unit,
    onPickSecond: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var choosingSecond by remember(entry.documentUri) { mutableStateOf(false) }
    val stem = DocumentKind.stripSuffix(entry.name)

    SheetDialog(
        title = if (choosingSecond) stringResource(R.string.split_pick_second_title) else stringResource(R.string.open_side_by_side),
        onDismiss = onDismiss,
        width = 360.dp,
        text = if (choosingSecond) null else stem,
        gap = 8.dp,
        foot = {
            if (choosingSecond) {
                SheetButton(stringResource(R.string.folder_back), Modifier.fillMaxWidth()) { choosingSecond = false }
            } else {
                SheetButton(stringResource(R.string.cancel), Modifier.fillMaxWidth()) { onDismiss() }
            }
        },
    ) {
        if (!choosingSecond) {
            DialogChoice(
                title = stringResource(R.string.split_same_file),
                detail = stringResource(R.string.split_same_file_detail),
            ) {
                onSameFile()
            }
            DialogChoice(
                title = stringResource(R.string.split_choose_another),
                detail = stringResource(R.string.split_choose_another_detail),
            ) {
                choosingSecond = true
            }
        } else {
            QuickFilePickerBody(
                editor = editor,
                seedUri = entry.documentUri,
                onPickFile = { uri -> onPickSecond(uri) },
            )
        }
    }
}
