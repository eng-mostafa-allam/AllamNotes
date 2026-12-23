package com.xnotes.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xnotes.R
import com.xnotes.platform.AppIcons
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val REPO_URL = "https://github.com/eng-mostafa-allam/AllamNotes"
private const val ISSUES_URL = "https://github.com/eng-mostafa-allam/AllamNotes/issues/new"
private const val LICENSE_URL = "https://github.com/eng-mostafa-allam/AllamNotes/blob/main/LICENSE"
private const val WHATSAPP_DISPLAY = "+201090596613"
private const val WHATSAPP_DIGITS = "201090596613"
private const val INSTAPAY_NUMBER = "01221076136"
private const val ORANGE_CASH_NUMBER = "01221076136"
private const val VODAFONE_CASH_NUMBER = "01090596613"
private const val FEATURE_REQUEST_PREFILL = "اقتراح ميزة جديدة في AllamNotes / Xnotes:\n"
private const val SPONSOR_WHATSAPP_PREFILL = "دعم تطوير تطبيق AllamNotes / Xnotes:\n"
private const val MIN_FILL_MS = 120L

/**
 * The About backstage pane: app identity, GitHub repository, WhatsApp direct contact / feature
 * requests (with clipboard fallback), and the Sponsor sheet with one-tap copy for InstaPay,
 * Orange Cash, and Vodafone Cash.
 */
@Composable
fun AboutPane() {
    val palette = LocalPalette.current
    val ctx = LocalContext.current

    var icon by remember { mutableStateOf(AppIcons.current(ctx)) }
    var picking by remember { mutableStateOf(false) }
    var showSponsorSheet by remember { mutableStateOf(false) }
    val openPicker = remember { { picking = true } }
    val version = remember {
        runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong()
            "${pi.versionName} ($code)"
        }.getOrDefault("")
    }

    fun open(url: String) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            copyToClipboard(ctx, "URL", url)
        }
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(top = 16.dp, bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AppIconImage(icon, 72.dp, stringResource(R.string.app_name), Modifier.holdForIconPicker(openPicker))
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.app_name), color = palette.text.toComposeColor(), fontWeight = FontWeight.Bold, fontSize = 24.sp)
            Spacer(Modifier.height(5.dp))
            Text(
                stringResource(R.string.app_tagline),
                color = palette.textDim.toComposeColor(), fontSize = 13.sp, textAlign = TextAlign.Center,
            )
            if (version.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Tooltip(stringResource(R.string.copy_version)) {
                    Row(
                        Modifier.clickable { copyVersion(ctx, version) }.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.version_n, version), color = palette.textDim.toComposeColor(), fontSize = 12.sp)
                        Spacer(Modifier.width(6.dp))
                        Icon(XnotesIcons.copy, stringResource(R.string.copy_version), tint = palette.textDim.toComposeColor(), modifier = Modifier.size(12.dp))
                    }
                }
            }

            Spacer(Modifier.height(26.dp))
            Text(stringResource(R.string.help_make_better), color = palette.text.toComposeColor(), fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(14.dp))

            // Primary action buttons: Report Bug (GitHub), Request Feature (WhatsApp), Sponsor (Payment sheet).
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AboutButton(XnotesIcons.bug, stringResource(R.string.report_bug)) { open(bugReportUrl(version)) }
                AboutButton(XnotesIcons.idea, stringResource(R.string.request_feature)) { openWhatsApp(ctx, FEATURE_REQUEST_PREFILL) }
                AboutButton(XnotesIcons.heart, stringResource(R.string.sponsor)) { showSponsorSheet = true }
            }

            Spacer(Modifier.height(16.dp))

            // Direct links card: GitHub repo + WhatsApp contact.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.medium),
            ) {
                AboutLinkRow(
                    icon = XnotesIcons.github,
                    title = stringResource(R.string.about_github_repo),
                    subtitle = "eng-mostafa-allam/AllamNotes",
                    onClick = { open(REPO_URL) },
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(palette.border.toComposeColor()))
                AboutLinkRow(
                    icon = XnotesIcons.messageCircle,
                    title = stringResource(R.string.about_whatsapp_contact),
                    subtitle = WHATSAPP_DISPLAY,
                    trailingIcon = XnotesIcons.copy,
                    onTrailingClick = { copyToClipboard(ctx, "WhatsApp", WHATSAPP_DISPLAY) },
                    onClick = { openWhatsApp(ctx) },
                )
            }

            Spacer(Modifier.height(24.dp))
            // Quiet, single-line growth nudge pointing to the AllamNotes GitHub repo.
            Row(
                Modifier
                    .clip(MaterialTheme.shapes.small)
                    .clickable { open(REPO_URL) }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.enjoying_xnotes), color = palette.textDim.toComposeColor(), fontSize = 12.sp)
                Text(stringResource(R.string.star_on_github), color = palette.accent.toComposeColor(), fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.mit_license), color = palette.textDim.toComposeColor(), fontSize = 11.sp, modifier = Modifier.clickable { open(LICENSE_URL) })
                Text("   ·   ", color = palette.textDim.toComposeColor(), fontSize = 11.sp)
                Text("GitHub", color = palette.textDim.toComposeColor(), fontSize = 11.sp, modifier = Modifier.clickable { open(REPO_URL) })
            }
        }
    }

    if (showSponsorSheet) {
        SponsorSheetDialog(
            onCopy = { label, number -> copyToClipboard(ctx, label, number) },
            onWhatsApp = { openWhatsApp(ctx, SPONSOR_WHATSAPP_PREFILL) },
            onDismiss = { showSponsorSheet = false },
        )
    }
    if (picking) IconPicker(icon, onPick = { AppIcons.apply(ctx, it); icon = it }, onDismiss = { picking = false })
}

@Composable
private fun AboutLinkRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    trailingIcon: ImageVector? = null,
    onTrailingClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = palette.accent.toComposeColor(), modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = palette.text.toComposeColor(), fontSize = 13.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = palette.textDim.toComposeColor(), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (trailingIcon != null && onTrailingClick != null) {
            Box(
                modifier = Modifier
                    .clip(MaterialTheme.shapes.small)
                    .clickable(onClick = onTrailingClick)
                    .padding(6.dp),
            ) {
                Icon(trailingIcon, stringResource(R.string.sponsor_copy), tint = palette.textDim.toComposeColor(), modifier = Modifier.size(16.dp))
            }
        } else {
            Icon(XnotesIcons.chevronRight, null, tint = palette.textDim.toComposeColor(), modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun SponsorSheetDialog(
    onCopy: (label: String, number: String) -> Unit,
    onWhatsApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    val instapayLabel = stringResource(R.string.sponsor_instapay)
    val orangeLabel = stringResource(R.string.sponsor_orange_cash)
    val vodafoneLabel = stringResource(R.string.sponsor_vodafone_cash)
    SheetDialog(
        title = stringResource(R.string.sponsor_sheet_title),
        text = stringResource(R.string.sponsor_sheet_body),
        onDismiss = onDismiss,
        width = 360.dp,
        gap = 10.dp,
        foot = {
            DialogButtons {
                DialogButton(stringResource(R.string.sponsor_whatsapp_support), ButtonKind.CHOICE) { onWhatsApp() }
                DialogButton(stringResource(R.string.done), ButtonKind.PLAIN) { onDismiss() }
            }
        },
    ) {
        SponsorCopyCard(instapayLabel, INSTAPAY_NUMBER) { onCopy(instapayLabel, INSTAPAY_NUMBER) }
        SponsorCopyCard(orangeLabel, ORANGE_CASH_NUMBER) { onCopy(orangeLabel, ORANGE_CASH_NUMBER) }
        SponsorCopyCard(vodafoneLabel, VODAFONE_CASH_NUMBER) { onCopy(vodafoneLabel, VODAFONE_CASH_NUMBER) }
    }
}

@Composable
private fun SponsorCopyCard(label: String, number: String, onCopy: () -> Unit) {
    val palette = LocalPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(palette.surface.toComposeColor())
            .border(1.dp, palette.border.toComposeColor(), MaterialTheme.shapes.medium)
            .clickable(onClick = onCopy)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = palette.text.toComposeColor(), fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            Text(number, color = palette.textDim.toComposeColor(), fontSize = 13.sp)
        }
        Row(
            modifier = Modifier
                .clip(MaterialTheme.shapes.small)
                .background(palette.selectionBackground.toComposeColor())
                .clickable(onClick = onCopy)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(XnotesIcons.copy, null, tint = palette.selectionForeground.toComposeColor(), modifier = Modifier.size(14.dp))
            Text(
                stringResource(R.string.sponsor_copy),
                color = palette.selectionForeground.toComposeColor(),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/** A link button: line glyph above a label. Fills with the selection container while pressed. */
@Composable
private fun RowScope.AboutButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val interaction = remember { MutableInteractionSource() }
    // Keep the pressed fill visible for a minimum time so even a millisecond tap registers.
    var pressed by remember { mutableStateOf(false) }
    LaunchedEffect(interaction) {
        val scope = this
        var pressedAt = 0L
        var clearJob: Job? = null
        interaction.interactions.collect { event ->
            when (event) {
                is PressInteraction.Press -> {
                    clearJob?.cancel()
                    pressedAt = System.currentTimeMillis()
                    pressed = true
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    val remaining = MIN_FILL_MS - (System.currentTimeMillis() - pressedAt)
                    clearJob?.cancel()
                    clearJob = scope.launch {
                        if (remaining > 0) delay(remaining)
                        pressed = false
                    }
                }
            }
        }
    }
    val accent = palette.accent.toComposeColor()
    val onAccent = palette.selectionForeground.toComposeColor()
    Column(
        Modifier
            .weight(1f)
            .fillMaxHeight()
            .clip(MaterialTheme.shapes.medium)
            .background(if (pressed) palette.selectionBackground.toComposeColor() else Color.Transparent)
            .border(1.dp, if (pressed) accent else palette.border.toComposeColor(), MaterialTheme.shapes.medium)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(vertical = 14.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = if (pressed) onAccent else accent, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(8.dp))
        Text(
            label,
            color = if (pressed) onAccent else palette.text.toComposeColor(),
            fontSize = 12.sp, lineHeight = 14.sp, textAlign = TextAlign.Center,
        )
    }
}

private fun openWhatsApp(ctx: Context, prefill: String? = null) {
    val encodedText = prefill?.let { "&text=${Uri.encode(it)}" }.orEmpty()
    val uri = Uri.parse("https://api.whatsapp.com/send?phone=$WHATSAPP_DIGITS$encodedText")
    val packages = listOf("com.whatsapp", "com.whatsapp.w4b")
    for (pkg in packages) {
        val opened = runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
        if (opened) return
    }
    // WhatsApp is not installed (e.g. Wi-Fi tablet): copy the number cleanly and notify the user.
    runCatching {
        val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clip.setPrimaryClip(ClipData.newPlainText("WhatsApp", WHATSAPP_DISPLAY))
        Toast.makeText(ctx, ctx.getString(R.string.about_whatsapp_copied, WHATSAPP_DISPLAY), Toast.LENGTH_SHORT).show()
    }
}

private fun copyToClipboard(ctx: Context, label: String, value: String) {
    runCatching {
        val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clip.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(ctx, ctx.getString(R.string.about_copied_value, label, value), Toast.LENGTH_SHORT).show()
    }
}

private fun copyVersion(ctx: Context, version: String) {
    runCatching {
        val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clip.setPrimaryClip(ClipData.newPlainText("AllamNotes version", "AllamNotes $version"))
        Toast.makeText(ctx, ctx.getString(R.string.version_copied), Toast.LENGTH_SHORT).show()
    }
}

/** GitHub new-issue link with a bug template and the reporter's version/device/OS pre-filled. */
private fun bugReportUrl(version: String): String {
    val body = """
        **What happened?**


        **Steps to reproduce**
        1.
        2.

        **What did you expect instead?**


        ---
        AllamNotes ${version.ifEmpty { "(unknown)" }}
        ${Build.MANUFACTURER} ${Build.MODEL}
        Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})
    """.trimIndent()
    return "$ISSUES_URL?title=${Uri.encode("[Bug] ")}&body=${Uri.encode(body)}"
}
