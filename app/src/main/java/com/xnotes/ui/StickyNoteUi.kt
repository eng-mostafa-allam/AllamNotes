package com.xnotes.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.R
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.StickyKind
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.StickyStyle
import com.xnotes.platform.AndroidRenderer
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor

internal fun stickyStyleLabelRes(style: StickyStyle): Int = when (style) {
    StickyStyle.CLASSIC -> R.string.sticky_style_classic
    StickyStyle.TAPE -> R.string.sticky_style_tape
    StickyStyle.LINED -> R.string.sticky_style_lined
    StickyStyle.GRID -> R.string.sticky_style_grid
    StickyStyle.DOTTED -> R.string.sticky_style_dotted
    StickyStyle.INDEX_CARD -> R.string.sticky_style_index_card
    StickyStyle.TORN -> R.string.sticky_style_torn
    StickyStyle.SPIRAL -> R.string.sticky_style_spiral
    StickyStyle.MINIMAL -> R.string.sticky_style_minimal
}

/**
 * Full Sticky Note picker (Kind toggle + 3×3 live vector Style gallery + per-style 6-colour row)
 * triggered from the Insert (`Paperclip`) menu on both paged notes/PDFs and infinite canvases.
 */
@Composable
internal fun StickyNotePicker(
    initialKind: StickyKind = StickyKind.FOLDABLE,
    initialStyle: StickyStyle = StickyStyle.CLASSIC,
    initialColor: Rgba = StickyNoteItem.defaultColorFor(initialStyle),
    onPick: (kind: StickyKind, style: StickyStyle, color: Rgba) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalPalette.current
    var selectedKind by remember(initialKind) { mutableStateOf(initialKind) }
    var selectedStyle by remember(initialStyle) { mutableStateOf(initialStyle) }
    var selectedColor by remember(initialStyle, initialColor) {
        val styleColors = StickyNoteItem.paletteFor(initialStyle)
        mutableStateOf(if (initialColor in styleColors) initialColor else styleColors.first())
    }

    DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .width(308.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.sticky_note_picker_title),
                color = palette.text.toComposeColor(),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )

            // Top Kind segmented toggle: Foldable vs Fixed
            StickyKindToggleRow(
                selected = selectedKind,
                onSelect = { selectedKind = it },
            )

            // 3×3 live mini-preview gallery of all 9 styles
            val styles = StickyStyle.entries
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (rowIdx in 0 until 3) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (colIdx in 0 until 3) {
                            val idx = rowIdx * 3 + colIdx
                            val st = styles[idx]
                            val isSelected = st == selectedStyle
                            val previewColor = if (isSelected) selectedColor else StickyNoteItem.defaultColorFor(st)
                            StickyStylePreviewTile(
                                style = st,
                                kind = selectedKind,
                                color = previewColor,
                                selected = isSelected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    selectedStyle = st
                                    val swatches = StickyNoteItem.paletteFor(st)
                                    if (selectedColor !in swatches) {
                                        selectedColor = swatches.first()
                                    }
                                },
                            )
                        }
                    }
                }
            }

            // Per-style 6-colour pastel swatch row
            StickyColorSwatchRow(
                swatches = StickyNoteItem.paletteFor(selectedStyle),
                selectedColor = selectedColor,
                onSelect = { selectedColor = it },
            )

            // Primary Insert button
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.accent.toComposeColor())
                    .clickable(role = Role.Button) {
                        onDismiss()
                        onPick(selectedKind, selectedStyle, selectedColor)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.sticky_note_insert_btn),
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun StickyKindToggleRow(
    selected: StickyKind,
    onSelect: (StickyKind) -> Unit,
) {
    val palette = LocalPalette.current
    val trackShape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(trackShape)
            .background(palette.surface.toComposeColor())
            .border(1.dp, palette.border.toComposeColor(), trackShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val items = listOf(
            Triple(StickyKind.FOLDABLE, R.string.sticky_note_kind_foldable, XnotesIcons.bookmark),
            Triple(StickyKind.FIXED, R.string.sticky_note_kind_fixed, XnotesIcons.note),
        )
        items.forEach { (kind, labelRes, icon) ->
            val active = selected == kind
            val pillShape = RoundedCornerShape(8.dp)
            val bg = if (active) palette.selectionBackground.toComposeColor() else Color.Transparent
            val fg = (if (active) palette.selectionForeground else palette.text).toComposeColor()
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp)
                    .clip(pillShape)
                    .background(bg)
                    .border(
                        width = if (active) 1.dp else 0.dp,
                        color = if (active) palette.accent.toComposeColor() else Color.Transparent,
                        shape = pillShape,
                    )
                    .clickable(role = Role.RadioButton) { onSelect(kind) }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(labelRes),
                    color = fg,
                    fontSize = 12.5.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StickyStylePreviewTile(
    style: StickyStyle,
    kind: StickyKind,
    color: Rgba,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (selected) palette.selectionBackground.toComposeColor().copy(alpha = 0.65f) else palette.surface.toComposeColor())
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = (if (selected) palette.accent else palette.border).toComposeColor(),
                shape = shape,
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawIntoCanvas { canvas ->
                    StickyNoteItem.paintMiniPreview(
                        r = AndroidRenderer(canvas.nativeCanvas),
                        style = style,
                        kind = kind,
                        color = color,
                        width = size.width.toDouble(),
                        height = size.height.toDouble(),
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = stringResource(stickyStyleLabelRes(style)),
            color = (if (selected) palette.accent else palette.text).toComposeColor(),
            fontSize = 10.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StickyColorSwatchRow(
    swatches: List<Rgba>,
    selectedColor: Rgba,
    onSelect: (Rgba) -> Unit,
) {
    val palette = LocalPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        swatches.forEach { preset ->
            val selected = preset == selectedColor
            val fill = preset.toComposeColor()
            val border = if (selected) palette.accent.toComposeColor() else StickyNoteItem.accentColor(preset).toComposeColor()
            Box(
                modifier = Modifier
                    .size(if (selected) 36.dp else 32.dp)
                    .clip(CircleShape)
                    .background(fill)
                    .border(if (selected) 2.5.dp else 1.5.dp, border, CircleShape)
                    .clickable(role = Role.RadioButton) { onSelect(preset) },
            )
        }
    }
}

/**
 * Dialog for editing an existing [StickyNoteItem]'s Markdown/LaTeX text, switching its kind
 * ([StickyKind.FOLDABLE] vs [StickyKind.FIXED]), visual [StickyStyle], and pastel colour,
 * collapsing it (for foldable notes), or clearing handwriting strokes attached inside it.
 */
@Composable
internal fun StickyNoteEditDialog(
    sticky: StickyNoteItem,
    onSave: (text: String, color: Rgba, kind: StickyKind, style: StickyStyle) -> Unit,
    onCollapse: () -> Unit,
    onClearInk: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalPalette.current
    var text by remember(sticky) { mutableStateOf(sticky.text) }
    var color by remember(sticky) { mutableStateOf(sticky.color) }
    var kind by remember(sticky) { mutableStateOf(sticky.stickyKind) }
    var style by remember(sticky) { mutableStateOf(sticky.stickyStyle) }
    var hasInk by remember(sticky, sticky.revision) { mutableStateOf(sticky.strokes.isNotEmpty()) }

    SheetDialog(
        title = stringResource(R.string.sticky_note_edit_title),
        onDismiss = onDismiss,
        foot = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (kind == StickyKind.FOLDABLE && !sticky.collapsed) {
                        DialogButton(stringResource(R.string.sticky_note_collapse_pin)) {
                            onSave(text, color, kind, style)
                            onCollapse()
                        }
                    }
                    if (hasInk) {
                        DialogButton(stringResource(R.string.sticky_note_clear_ink)) {
                            onClearInk()
                            hasInk = false
                        }
                    }
                }
                DialogButton(stringResource(R.string.save), ButtonKind.CONFIRM) {
                    onSave(text, color, kind, style)
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StickyKindToggleRow(
                selected = kind,
                onSelect = { kind = it },
            )

            // Horizontal scrollable mini-preview strip for all 9 styles
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StickyStyle.entries.forEach { st ->
                    val isSelected = st == style
                    val previewColor = if (isSelected) color else StickyNoteItem.defaultColorFor(st)
                    StickyStylePreviewTile(
                        style = st,
                        kind = kind,
                        color = previewColor,
                        selected = isSelected,
                        modifier = Modifier.width(74.dp),
                        onClick = {
                            style = st
                            val swatches = StickyNoteItem.paletteFor(st)
                            if (color !in swatches) color = swatches.first()
                        },
                    )
                }
            }

            // 6-colour palette row for the selected style
            StickyColorSwatchRow(
                swatches = StickyNoteItem.paletteFor(style),
                selectedColor = color,
                onSelect = { color = it },
            )

            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = {
                    Text(
                        stringResource(R.string.sticky_note_placeholder),
                        color = Color(0xFF6B6558),
                        fontSize = 14.sp,
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 124.dp, max = 230.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .background(color.toComposeColor()),
                textStyle = androidx.compose.ui.text.TextStyle(
                    color = StickyNoteItem.INK_COLOR.toComposeColor(),
                    fontSize = 15.sp,
                ),
            )
            Text(
                stringResource(R.string.sticky_note_ink_hint),
                color = palette.textDim.toComposeColor(),
                fontSize = 12.sp,
            )
        }
    }
}
