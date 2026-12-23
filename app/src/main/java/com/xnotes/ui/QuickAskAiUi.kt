package com.xnotes.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.xnotes.R
import com.xnotes.core.geometry.Rect
import com.xnotes.core.text.MarkdownMathNormalizer
import com.xnotes.platform.AiClient
import com.xnotes.platform.AiErrorClassifier
import com.xnotes.settings.AiApiConfig
import com.xnotes.settings.AiRoleHint
import com.xnotes.ui.icons.XnotesIcons
import com.xnotes.ui.theme.LocalPalette
import com.xnotes.ui.theme.toComposeColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Memory-safe capture payload for Quick Ask AI (Items 29 & 34).
 * Holds ONLY the compact JPEG Base64 string (never retains an Android [Bitmap]
 * in Compose state outside the dialog's own `DisposableEffect`-managed thumbnail,
 * protecting 2 GB RAM tablets).
 */
data class QuickAskCapture(
    val base64Jpeg: String,
    val widthPx: Int,
    val heightPx: Int,
    val pageIndex: Int?,
    val anchorPageRect: Rect?,
    val canInsertNote: Boolean,
)

/** One-tap quick action chips for Quick Ask AI (Item 29). */
enum class QuickAskPreset(
    val id: String,
    val labelRes: Int,
    val instruction: String,
) {
    TRANSLATE_AR(
        id = "translate_ar",
        labelRes = R.string.ask_ai_chip_translate_ar,
        instruction = "Translate the content of this cropped study image into clear, natural Arabic while keeping key scientific/technical terms in English beside the Arabic translation and preserving all mathematical formulas in standard LaTeX (`\$...\$` / `\$\$...\$\$`).",
    ),
    EXPLAIN(
        id = "explain",
        labelRes = R.string.ask_ai_chip_explain,
        instruction = "Explain the concept, diagram, or text in this cropped study image simply and clearly in Arabic (keeping technical terms in English). Use concise bullet points and standard LaTeX (`\$...\$` / `\$\$...\$\$`) for formulas.",
    ),
    SOLVE(
        id = "solve",
        labelRes = R.string.ask_ai_chip_solve,
        instruction = "Solve the problem/question shown in this cropped study image step by step, clearly showing each formula, substitution, and final answer using standard LaTeX (`\$...\$` / `\$\$...\$\$`). Explain briefly in the same language as the problem (or Arabic with English technical terms if appropriate).",
    ),
    EXTRACT(
        id = "extract",
        labelRes = R.string.ask_ai_chip_extract,
        instruction = "Accurately transcribe and extract all text, equations, tables, and labels from this cropped image into clean Markdown with standard LaTeX (`\$...\$` for inline math, `\$\$...\$\$` for display math). Do not add extra commentary.",
    );

    companion object {
        fun fromId(id: String?): QuickAskPreset =
            entries.firstOrNull { it.id == id } ?: TRANSLATE_AR
    }
}

internal data class QuickChatMessage(
    val id: Long,
    val isUser: Boolean,
    val displayText: String,
    val promptText: String,
    val providerLabel: String? = null,
    val restorableInput: String? = null,
)

internal class QuickAskSessionState(
    val capture: QuickAskCapture,
) {
    var messages by mutableStateOf<List<QuickChatMessage>>(emptyList())
    var isMinimized by mutableStateOf(false)
    var isExpanded by mutableStateOf(false)
}

private const val QUICK_ASK_SYSTEM_PROMPT =
    "You are a fast, concise university study assistant answering questions about a cropped region from a student's PDF or handwritten notes.\n" +
        "Rules:\n" +
        "- Output clean GitHub-Flavored Markdown directly (no meta filler like \"Sure! Here is...\").\n" +
        "- Use valid standard LaTeX strictly delimited with `\$...\$` (inline) and `\$\$...\$\$` (on its own lines for display equations). NEVER use `\\(...\\)`, `\\[...\\]`, or ```latex fences for formulas, and keep Arabic prose outside math delimiters (never wrap Arabic words in `\\text{...}`).\n" +
        "- Stay strictly accurate to what is visible in the image (and optional page context if provided). Support concise follow-up questions in the same conversation."

/**
 * Decodes a compact downsampled [Bitmap] (`RGB_565`, power-of-2 `inSampleSize`) from [base64Jpeg]
 * for safe thumbnail / lightbox display on 2 GB RAM devices. Caller MUST recycle when disposed.
 */
private fun decodeSampledCaptureBitmap(base64Jpeg: String, maxTargetPx: Int): Bitmap? = runCatching {
    val bytes = Base64.decode(base64Jpeg, Base64.DEFAULT)
    if (bytes.isEmpty()) return@runCatching null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val srcMax = max(bounds.outWidth, bounds.outHeight)
    if (srcMax <= 0) return@runCatching null
    var sample = 1
    while (srcMax / (sample * 2) >= maxTargetPx) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}.getOrNull()

/**
 * Lightweight floating Quick Ask AI dialog displayed over the open page without leaving the file
 * (Items 29 & 34).
 *
 * Features:
 * - Memory-safe downsampled thumbnail preview (`64–88.dp`, `RGB_565`) with tap-to-enlarge and
 *   strict `DisposableEffect` bitmap recycling for 2 GB RAM safety.
 * - Multi-turn conversation (`LazyColumn`) sending the cropped image ONLY on the first user turn
 *   (protecting Groq's 8K TPM quota) with bounded history (`<= 8` turns), per-answer Copy & Insert
 *   actions, `MarkdownMathDocumentView` rendering (LaTeX + RTL + Dark/Light), instant HTTP cancel,
 *   and a "New chat" reset button on the same cropped image.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QuickAskAiSheet(
    session: QuickAskSessionState,
    aiConfigs: List<AiApiConfig>,
    initialPresetId: String,
    canReadPageContext: Boolean,
    onSelectPresetId: (String) -> Unit,
    onLoadPageContext: (suspend () -> String)?,
    onInsertNote: ((String) -> Unit)?,
    onOpenAiSettings: (() -> Unit)?,
    onNotice: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val capture = session.capture
    val context = LocalContext.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val visionConfigs = remember(aiConfigs) {
        AiApiConfig.prioritizedFor(aiConfigs.filter { it.isUsable && it.supportsVision }, AiRoleHint.FAST)
    }
    val hasVision = visionConfigs.isNotEmpty()

    var selectedPreset by remember(initialPresetId) { mutableStateOf(QuickAskPreset.fromId(initialPresetId)) }
    var inputText by remember(capture.base64Jpeg) { mutableStateOf("") }
    var includePageContext by remember(capture.base64Jpeg) { mutableStateOf(false) }

    var messages by session::messages
    var nextMessageId by remember(capture.base64Jpeg) {
        mutableLongStateOf((session.messages.maxOfOrNull { it.id } ?: 0L) + 1L)
    }

    var isLoading by remember { mutableStateOf(false) }
    var statusLabel by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    var activeJob by remember { mutableStateOf<Job?>(null) }
    var activeCancelFlag by remember { mutableStateOf<AtomicBoolean?>(null) }

    // Memory-safe downsampled thumbnail bitmap, decoded off-main-thread and recycled on dispose.
    var thumbBitmap by remember(capture.base64Jpeg) { mutableStateOf<Bitmap?>(null) }
    var showExpandedPreview by remember(capture.base64Jpeg) { mutableStateOf(false) }
    val thumbDisposed = remember(capture.base64Jpeg) { AtomicBoolean(false) }

    LaunchedEffect(capture.base64Jpeg) {
        val decoded = withContext(Dispatchers.Default) {
            decodeSampledCaptureBitmap(capture.base64Jpeg, maxTargetPx = 360)
        }
        if (thumbDisposed.get()) {
            decoded?.let { if (!it.isRecycled) it.recycle() }
        } else {
            val prev = thumbBitmap
            thumbBitmap = decoded
            if (prev != null && prev !== decoded && !prev.isRecycled) prev.recycle()
        }
    }

    val thumbImage = remember(thumbBitmap) {
        thumbBitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
    }

    fun cancelActiveRequest() {
        activeCancelFlag?.set(true)
        AiClient.abortActiveRequest()
        activeJob?.cancel()
        activeJob = null
        activeCancelFlag = null
        isLoading = false
        statusLabel = ""
    }

    fun clearSession() {
        cancelActiveRequest()
        messages = emptyList()
        errorMessage = null
        inputText = ""
    }

    DisposableEffect(capture.base64Jpeg) {
        onDispose {
            thumbDisposed.set(true)
            activeCancelFlag?.set(true)
            AiClient.abortActiveRequest()
            activeJob?.cancel()
            activeJob = null
            activeCancelFlag = null
            val bmp = thumbBitmap
            thumbBitmap = null
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
        }
    }

    // Scroll smoothly to the latest chat turn whenever a message lands.
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(messages.lastIndex) }
        }
    }

    fun buildTurnsForApi(history: List<QuickChatMessage>): List<AiClient.ChatTurn> {
        val firstUserIdx = history.indexOfFirst { it.isUser }
        val attachment = AiClient.ImageAttachment(capture.base64Jpeg, "image/jpeg")
        return history.mapIndexed { idx, msg ->
            AiClient.ChatTurn(
                role = if (msg.isUser) "user" else "assistant",
                text = msg.promptText,
                images = if (idx == firstUserIdx) listOf(attachment) else emptyList(),
            )
        }
    }

    fun dispatchChatHistory(historySnapshot: List<QuickChatMessage>) {
        if (!hasVision) {
            errorMessage = context.getString(R.string.ask_ai_no_vision_banner)
            return
        }
        cancelActiveRequest()
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        isLoading = true
        errorMessage = null
        statusLabel = ""

        val apiTurns = buildTurnsForApi(historySnapshot)
        activeJob = scope.launch {
            val res = withContext(Dispatchers.IO) {
                AiClient.completeVisionChat(
                    configs = visionConfigs,
                    systemPrompt = QUICK_ASK_SYSTEM_PROMPT,
                    turns = apiTurns,
                    maxTurns = AiClient.DEFAULT_MAX_CHAT_TURNS,
                    temperature = 0.2,
                    maxTokens = 2048,
                    cancelled = { cancelFlag.get() },
                    onStatus = { label ->
                        scope.launch {
                            if (!cancelFlag.get()) statusLabel = label
                        }
                    },
                )
            }
            if (cancelFlag.get()) {
                isLoading = false
                statusLabel = ""
                return@launch
            }
            isLoading = false
            statusLabel = ""
            res.onSuccess { completion ->
                val normalized = MarkdownMathNormalizer.normalizeAiMarkdownMath(completion.content).trim()
                val aiMsg = QuickChatMessage(
                    id = nextMessageId++,
                    isUser = false,
                    displayText = normalized,
                    promptText = normalized,
                    providerLabel = completion.providerLabel,
                )
                messages = historySnapshot + aiMsg
                errorMessage = null
            }.onFailure { err ->
                if (err is AiClient.CancelledException) {
                    errorMessage = null
                } else {
                    errorMessage = AiErrorClassifier.formatForUser(context, err)
                }
            }
        }
    }

    fun startFirstTurn(preset: QuickAskPreset, freeQuestion: String) {
        if (!hasVision) {
            errorMessage = context.getString(R.string.ask_ai_no_vision_banner)
            return
        }
        cancelActiveRequest()
        val trimmedQuestion = freeQuestion.trim()
        val displayLabel = trimmedQuestion.ifEmpty { context.getString(preset.labelRes) }
        val useContext = includePageContext && canReadPageContext && onLoadPageContext != null

        val cancelFlag = AtomicBoolean(false)
        activeCancelFlag = cancelFlag
        isLoading = true
        errorMessage = null
        statusLabel = ""
        inputText = ""

        // Show user bubble immediately while optional page context loads cleanly.
        val pendingUserMsg = QuickChatMessage(
            id = nextMessageId++,
            isUser = true,
            displayText = displayLabel,
            promptText = displayLabel,
            restorableInput = trimmedQuestion.takeIf { it.isNotEmpty() },
        )
        messages = listOf(pendingUserMsg)

        activeJob = scope.launch {
            val pageCtxSnapshot = if (useContext) {
                runCatching { onLoadPageContext?.invoke().orEmpty().trim() }.getOrDefault("")
            } else {
                ""
            }
            if (cancelFlag.get()) {
                isLoading = false
                statusLabel = ""
                return@launch
            }
            val prompt = buildString {
                if (trimmedQuestion.isNotEmpty()) {
                    append("Student question: ").append(trimmedQuestion)
                    append("\n\n(Reference mode: ").append(preset.instruction).append(")")
                } else {
                    append(preset.instruction)
                }
                if (pageCtxSnapshot.isNotBlank()) {
                    append("\n\nSurrounding text from the current page (for context only — focus your answer on the cropped image):\n")
                    append(pageCtxSnapshot)
                }
            }
            val finalizedUserMsg = pendingUserMsg.copy(promptText = prompt)
            val historySnapshot = listOf(finalizedUserMsg)
            messages = historySnapshot

            val apiTurns = buildTurnsForApi(historySnapshot)
            val res = withContext(Dispatchers.IO) {
                AiClient.completeVisionChat(
                    configs = visionConfigs,
                    systemPrompt = QUICK_ASK_SYSTEM_PROMPT,
                    turns = apiTurns,
                    maxTurns = AiClient.DEFAULT_MAX_CHAT_TURNS,
                    temperature = 0.2,
                    maxTokens = 2048,
                    cancelled = { cancelFlag.get() },
                    onStatus = { label ->
                        scope.launch {
                            if (!cancelFlag.get()) statusLabel = label
                        }
                    },
                )
            }
            if (cancelFlag.get()) {
                isLoading = false
                statusLabel = ""
                return@launch
            }
            isLoading = false
            statusLabel = ""
            res.onSuccess { completion ->
                val normalized = MarkdownMathNormalizer.normalizeAiMarkdownMath(completion.content).trim()
                val aiMsg = QuickChatMessage(
                    id = nextMessageId++,
                    isUser = false,
                    displayText = normalized,
                    promptText = normalized,
                    providerLabel = completion.providerLabel,
                )
                messages = historySnapshot + aiMsg
                errorMessage = null
            }.onFailure { err ->
                if (err is AiClient.CancelledException) {
                    errorMessage = null
                } else {
                    errorMessage = AiErrorClassifier.formatForUser(context, err)
                }
            }
        }
    }

    fun sendFollowUp(question: String) {
        val trimmed = question.trim()
        if (trimmed.isEmpty() || !hasVision) return
        // If the very first user turn failed before receiving a reply, restart cleanly as Turn 0.
        if (messages.size == 1 && messages[0].isUser) {
            startFirstTurn(selectedPreset, trimmed)
            return
        }
        val baseHistory = if (messages.lastOrNull()?.isUser == true) messages.dropLast(1) else messages
        val userMsg = QuickChatMessage(
            id = nextMessageId++,
            isUser = true,
            displayText = trimmed,
            promptText = trimmed,
            restorableInput = trimmed,
        )
        val updated = baseHistory + userMsg
        messages = updated
        inputText = ""
        dispatchChatHistory(updated)
    }

    fun submitInput() {
        if (!hasVision || isLoading) return
        if (messages.isEmpty()) {
            onSelectPresetId(selectedPreset.id)
            startFirstTurn(selectedPreset, inputText)
        } else {
            sendFollowUp(inputText)
        }
    }

    val inConversation = messages.isNotEmpty()
    val canRetryLastUser = !isLoading && errorMessage != null && messages.lastOrNull()?.isUser == true

    if (session.isMinimized) {
        Popup(
            alignment = Alignment.BottomEnd,
            properties = PopupProperties(focusable = false),
        ) {
            Row(
                modifier = Modifier
                    .padding(end = 16.dp, bottom = 20.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(palette.surface.toComposeColor())
                    .border(1.dp, palette.accent.toComposeColor(), RoundedCornerShape(24.dp))
                    .clickable { session.isMinimized = false }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = XnotesIcons.sparkles,
                    contentDescription = null,
                    tint = palette.accent.toComposeColor(),
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.ask_ai_resume_chat),
                    color = palette.text.toComposeColor(),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (messages.isNotEmpty()) {
                    Text(
                        text = messages.count { !it.isUser }.toString(),
                        color = palette.accent.toComposeColor(),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    } else Dialog(
        onDismissRequest = {
            clearSession()
            onDismiss()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = !isLoading,
        ),
    ) {
        val shape = RoundedCornerShape(16.dp)
        Column(
            modifier = Modifier
                .imePadding()
                .then(
                    if (session.isExpanded) {
                        Modifier.fillMaxSize(0.95f)
                    } else {
                        Modifier
                            .padding(horizontal = 16.dp, vertical = 16.dp)
                            .widthIn(min = 310.dp, max = 580.dp)
                            .heightIn(max = 680.dp)
                            .fillMaxWidth()
                    },
                )
                .clip(shape)
                .background(palette.surface.toComposeColor())
                .border(1.dp, palette.border.toComposeColor(), shape)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = XnotesIcons.sparkles,
                    contentDescription = null,
                    tint = palette.accent.toComposeColor(),
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.ask_ai_title),
                    color = palette.text.toComposeColor(),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (inConversation) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.panel.toComposeColor())
                            .border(1.dp, palette.border.toComposeColor(), RoundedCornerShape(8.dp))
                            .clickable { clearSession() }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = XnotesIcons.restore,
                            contentDescription = null,
                            tint = palette.textDim.toComposeColor(),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = stringResource(R.string.ask_ai_new_chat),
                            color = palette.text.toComposeColor(),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
                TextButton(
                    onClick = { session.isExpanded = !session.isExpanded },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (session.isExpanded) R.string.ask_ai_restore else R.string.ask_ai_expand,
                        ),
                        color = palette.accent.toComposeColor(),
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
                TextButton(
                    onClick = { session.isMinimized = true },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = stringResource(R.string.ask_ai_minimize),
                        color = palette.textDim.toComposeColor(),
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
                IconButton(
                    onClick = {
                        clearSession()
                        onDismiss()
                    },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        imageVector = XnotesIcons.close,
                        contentDescription = stringResource(R.string.cancel),
                        tint = palette.textDim.toComposeColor(),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Compact memory-safe thumbnail preview bar (64–88.dp) with tap-to-enlarge
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (inConversation) 66.dp else 76.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.panel.toComposeColor())
                    .border(1.dp, palette.border.toComposeColor(), RoundedCornerShape(10.dp))
                    .clickable(enabled = thumbImage != null) { showExpandedPreview = true }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .height(if (inConversation) 54.dp else 64.dp)
                        .widthIn(min = 54.dp, max = 136.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .background(palette.surface.toComposeColor())
                        .border(1.dp, palette.border.toComposeColor().copy(alpha = 0.7f), RoundedCornerShape(7.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (thumbImage != null) {
                        Image(
                            bitmap = thumbImage,
                            contentDescription = stringResource(R.string.ask_ai_preview_title),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(2.dp),
                        )
                    } else {
                        Icon(
                            imageVector = XnotesIcons.image,
                            contentDescription = null,
                            tint = palette.textDim.toComposeColor(),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.ask_ai_captured_badge, capture.widthPx, capture.heightPx),
                        color = palette.text.toComposeColor(),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (thumbImage != null) {
                        Text(
                            text = stringResource(R.string.ask_ai_tap_to_zoom),
                            color = palette.accent.toComposeColor(),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Missing Vision API guidance banner
            if (!hasVision) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.danger.toComposeColor().copy(alpha = 0.10f))
                        .border(1.dp, palette.danger.toComposeColor().copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.ask_ai_no_vision_banner),
                        color = palette.text.toComposeColor(),
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                    )
                    if (onOpenAiSettings != null) {
                        TextButton(
                            onClick = {
                                clearSession()
                                onDismiss()
                                onOpenAiSettings()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.ai_open_settings),
                                color = palette.accent.toComposeColor(),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            // Initial state: Quick Action Chips + optional page context toggle
            if (!inConversation) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    QuickAskPreset.entries.forEach { preset ->
                        val isSelected = selectedPreset == preset
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isSelected) palette.selectionBackground.toComposeColor()
                                    else palette.panel.toComposeColor(),
                                )
                                .border(
                                    1.dp,
                                    if (isSelected) palette.accent.toComposeColor() else palette.border.toComposeColor(),
                                    RoundedCornerShape(10.dp),
                                )
                                .clickable(enabled = hasVision && !isLoading) {
                                    selectedPreset = preset
                                    onSelectPresetId(preset.id)
                                    startFirstTurn(preset, inputText)
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = stringResource(preset.labelRes),
                                color = if (isSelected) palette.selectionForeground.toComposeColor()
                                else palette.text.toComposeColor().copy(alpha = if (hasVision) 1f else 0.45f),
                                fontSize = 12.5.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }

                if (canReadPageContext && onLoadPageContext != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = !isLoading) { includePageContext = !includePageContext }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.ask_ai_include_page_context),
                            color = palette.textDim.toComposeColor(),
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = includePageContext,
                            onCheckedChange = { includePageContext = it },
                            enabled = !isLoading,
                        )
                    }
                }
            } else {
                // Multi-turn chat transcript (scrollable LazyColumn)
                HorizontalDivider(color = palette.border.toComposeColor())
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 120.dp, max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 2.dp),
                ) {
                    items(messages, key = { it.id }) { msg ->
                        if (msg.isUser) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .widthIn(max = 420.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(palette.selectionBackground.toComposeColor())
                                        .border(
                                            1.dp,
                                            palette.accent.toComposeColor().copy(alpha = 0.45f),
                                            RoundedCornerShape(12.dp),
                                        )
                                        .padding(horizontal = 11.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        text = msg.displayText,
                                        color = palette.selectionForeground.toComposeColor(),
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp,
                                        style = TextStyle(textDirection = TextDirection.Content),
                                    )
                                }
                            }
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(palette.panel.toComposeColor())
                                    .border(1.dp, palette.border.toComposeColor(), RoundedCornerShape(12.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (!msg.providerLabel.isNullOrBlank()) {
                                    Text(
                                        text = msg.providerLabel,
                                        color = palette.textDim.toComposeColor(),
                                        fontSize = 10.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                MarkdownMathDocumentView(
                                    markdown = msg.displayText,
                                    modifier = Modifier.fillMaxWidth(),
                                    fontScale = 0.95f,
                                    contentPadding = PaddingValues(0.dp),
                                    scrollable = false,
                                )
                                HorizontalDivider(color = palette.border.toComposeColor().copy(alpha = 0.55f))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("AllamNotes AI", msg.displayText))
                                            onNotice(context.getString(R.string.ask_ai_copied))
                                        },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                    ) {
                                        Icon(XnotesIcons.copy, null, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(stringResource(R.string.ask_ai_copy), fontSize = 12.sp, maxLines = 1)
                                    }
                                    if (capture.canInsertNote && onInsertNote != null) {
                                        Button(
                                            onClick = {
                                                clearSession()
                                                onInsertNote(msg.displayText)
                                                onDismiss()
                                            },
                                            modifier = Modifier.weight(1.35f),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = palette.accent.toComposeColor(),
                                                contentColor = palette.onAccent.toComposeColor(),
                                            ),
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                                        ) {
                                            Icon(XnotesIcons.plus, null, modifier = Modifier.size(15.dp))
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = stringResource(R.string.ask_ai_insert_page),
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Loading bar + instant Cancel button
            if (isLoading) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = palette.accent.toComposeColor(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = if (statusLabel.isNotBlank()) {
                                stringResource(R.string.ask_ai_thinking, statusLabel)
                            } else {
                                stringResource(R.string.ask_ai_thinking_generic)
                            },
                            color = palette.textDim.toComposeColor(),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
                                cancelActiveRequest()
                                errorMessage = null
                                val last = messages.lastOrNull()
                                if (last != null && last.isUser) {
                                    messages = messages.dropLast(1)
                                    if (inputText.isBlank() && !last.restorableInput.isNullOrBlank()) {
                                        inputText = last.restorableInput
                                    }
                                }
                                onNotice(context.getString(R.string.ask_ai_cancelled))
                            },
                        ) {
                            Text(
                                text = stringResource(R.string.cancel),
                                color = palette.danger.toComposeColor(),
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            // Friendly error banner (+ Retry when the last user turn failed)
            errorMessage?.let { err ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(palette.danger.toComposeColor().copy(alpha = 0.08f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = err,
                        color = palette.danger.toComposeColor(),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (canRetryLastUser) {
                        TextButton(
                            onClick = { dispatchChatHistory(messages) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.ask_ai_retry),
                                color = palette.accent.toComposeColor(),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            // Persistent bottom input bar (initial question OR follow-up chat turn)
            val sendEnabled = hasVision && !isLoading && (!inConversation || inputText.isNotBlank())
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = {
                        Text(
                            text = stringResource(
                                if (inConversation) R.string.ask_ai_followup_hint else R.string.ask_ai_custom_hint,
                            ),
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    singleLine = true,
                    enabled = hasVision && !isLoading,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = { if (sendEnabled) submitInput() },
                    ),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    enabled = sendEnabled,
                    onClick = { submitInput() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent.toComposeColor(),
                        contentColor = palette.onAccent.toComposeColor(),
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (inConversation) R.string.ask_ai_send_followup else R.string.ask_ai_send,
                        ),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }

    if (showExpandedPreview) {
        ExpandedCapturePreviewDialog(
            base64Jpeg = capture.base64Jpeg,
            widthPx = capture.widthPx,
            heightPx = capture.heightPx,
            onDismiss = { showExpandedPreview = false },
        )
    }
}

/**
 * Memory-safe tap-to-enlarge preview dialog for the cropped image (Item 34).
 * Decodes a temporary `RGB_565` bitmap (`<= 1024px`) only while open and recycles it immediately
 * on dismiss so RAM returns to baseline on 2 GB devices.
 */
@Composable
private fun ExpandedCapturePreviewDialog(
    base64Jpeg: String,
    widthPx: Int,
    heightPx: Int,
    onDismiss: () -> Unit,
) {
    val palette = LocalPalette.current
    var fullBitmap by remember(base64Jpeg) { mutableStateOf<Bitmap?>(null) }
    val disposed = remember(base64Jpeg) { AtomicBoolean(false) }

    LaunchedEffect(base64Jpeg) {
        val decoded = withContext(Dispatchers.Default) {
            decodeSampledCaptureBitmap(base64Jpeg, maxTargetPx = 1024)
        }
        if (disposed.get()) {
            decoded?.let { if (!it.isRecycled) it.recycle() }
        } else {
            val prev = fullBitmap
            fullBitmap = decoded
            if (prev != null && prev !== decoded && !prev.isRecycled) prev.recycle()
        }
    }

    DisposableEffect(base64Jpeg) {
        onDispose {
            disposed.set(true)
            val bmp = fullBitmap
            fullBitmap = null
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
        }
    }

    val fullImage = remember(fullBitmap) {
        fullBitmap?.takeIf { !it.isRecycled }?.asImageBitmap()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(14.dp)
        Column(
            modifier = Modifier
                .padding(20.dp)
                .widthIn(min = 280.dp, max = 640.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(palette.surface.toComposeColor())
                .border(1.dp, palette.border.toComposeColor(), shape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.ask_ai_captured_badge, widthPx, heightPx),
                    color = palette.text.toComposeColor(),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = XnotesIcons.close,
                        contentDescription = stringResource(R.string.cancel),
                        tint = palette.textDim.toComposeColor(),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 460.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.08f))
                    .clickable { onDismiss() }
                    .padding(6.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (fullImage != null) {
                    Image(
                        bitmap = fullImage,
                        contentDescription = stringResource(R.string.ask_ai_preview_title),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(0.5f),
                        color = palette.accent.toComposeColor(),
                    )
                }
            }
        }
    }
}
