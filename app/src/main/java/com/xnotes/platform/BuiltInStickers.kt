package com.xnotes.platform

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import java.io.File
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight, procedurally drawn Built-in Study Stickers (zero bundled PNG bloat, zero reflection).
 *
 * Each sticker renders via Android [Canvas] at modest dimensions and immediately recycles its
 * offscreen [Bitmap] after PNG compression, keeping memory usage minimal on 2 GB RAM devices.
 * Inserted stickers become ordinary [com.xnotes.core.model.ImageItem]s so they can be resized,
 * moved, rotated, written over with ink/text, and saved identically in `.xnote`, `.xcanvas`, and `.pdf`.
 */
object BuiltInStickers {

    enum class Kind(
        val id: String,
        val aspectW: Int,
        val aspectH: Int,
        val exportW: Int,
        val exportH: Int,
    ) {
        STAR("star", 1, 1, 200, 200),
        CHECK("check", 1, 1, 200, 200),
        CROSS("cross", 1, 1, 200, 200),
        WARNING("warning", 1, 1, 200, 200),
        IDEA("idea", 1, 1, 200, 200),
        EXAM("exam", 1, 1, 200, 200),
        FORMULA("formula", 1, 1, 200, 200),
        QUESTION("question", 1, 1, 200, 200),
        ARROW_RIGHT("arrow_right", 1, 1, 220, 160),
        ARROW_DOWN("arrow_down", 1, 1, 160, 220),
        RIBBON_YELLOW("ribbon_yellow", 3, 1, 320, 108),
        RIBBON_MINT("ribbon_mint", 3, 1, 320, 108),
        RIBBON_PINK("ribbon_pink", 3, 1, 320, 108),
        NOTE_FRAME("note_frame", 3, 2, 320, 200),
        BADGE_1("badge_1", 1, 1, 180, 180),
        BADGE_2("badge_2", 1, 1, 180, 180),
        BADGE_3("badge_3", 1, 1, 180, 180),
        BADGE_4("badge_4", 1, 1, 180, 180),
    }

    val all: List<Kind> = Kind.entries

    private val previewCacheLock = Any()
    private val previewCache = HashMap<Pair<Kind, Int>, Bitmap>(16)
    private val pngCache = LinkedHashMap<Kind, ByteArray>(8, 0.75f, true)
    private val stickerFiles = HashMap<Kind, File>(6)

    private val MINIMAL_1X1_PNG = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
        0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
        0x89.toByte(), 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
        0x54, 0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00,
        0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4.toByte(), 0x00,
        0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(),
        0x42, 0x60, 0x82.toByte(),
    )

    /** Renders [kind] into PNG bytes at its export resolution and recycles the bitmap immediately. */
    fun renderPngBytes(kind: Kind): ByteArray {
        val bmp = Bitmap.createBitmap(kind.exportW, kind.exportH, Bitmap.Config.ARGB_8888)
        return try {
            drawSticker(Canvas(bmp), kind, kind.exportW.toFloat(), kind.exportH.toFloat())
            ByteArrayOutputStream(8192).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    /** Returns cached, immutable-use PNG bytes for AI-generated study stickers (with JVM-test stub fallback). */
    fun getOrRenderPngBytes(kind: Kind): ByteArray = synchronized(previewCacheLock) {
        pngCache[kind]?.let { return@synchronized it }
        val bytes = runCatching { renderPngBytes(kind) }.getOrElse { MINIMAL_1X1_PNG }
        if (pngCache.size >= 6) pngCache.remove(pngCache.keys.first())
        pngCache[kind] = bytes
        bytes
    }

    /** Keeps one small encoded file per auto-tag kind so ImageItems can reuse it without bitmap retention. */
    fun getOrCreatePngFile(kind: Kind): File = synchronized(previewCacheLock) {
        stickerFiles[kind]?.takeIf { it.isFile && it.length() > 0L }?.let { return@synchronized it }
        val directory = File(System.getProperty("java.io.tmpdir") ?: ".", "allamnotes-ai-stickers")
        check(directory.isDirectory || directory.mkdirs()) { "Could not create built-in sticker cache directory" }
        val target = File(directory, "${kind.id}.png")
        if (!target.isFile || target.length() == 0L) {
            val temp = File.createTempFile("${kind.id}-", ".tmp", directory)
            try {
                temp.writeBytes(getOrRenderPngBytes(kind))
                check(temp.renameTo(target) || (target.isFile && target.length() > 0L)) {
                    "Could not store built-in sticker PNG"
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
        stickerFiles[kind] = target
        target
    }

    /**
     * Returns a cached square preview [Bitmap] for [kind] at [sizePx] so opening the Stickers
     * menu never allocates 16 fresh bitmaps repeatedly. Evicted cleanly in [trimPreviewCache] on
     * `onTrimMemory` without recycling bitmaps that Compose may still be drawing.
     */
    fun getOrRenderPreview(kind: Kind, sizePx: Int): Bitmap {
        val safe = sizePx.coerceIn(32, 128)
        val key = kind to safe
        synchronized(previewCacheLock) {
            previewCache[key]?.takeIf { !it.isRecycled }?.let { return it }
            if (previewCache.size >= Kind.entries.size * 2) {
                previewCache.clear()
            }
        }
        val rendered = renderPreview(kind, safe)
        synchronized(previewCacheLock) {
            previewCache[key]?.takeIf { !it.isRecycled }?.let { existing ->
                rendered.recycle()
                return existing
            }
            previewCache[key] = rendered
            return rendered
        }
    }

    /** Drops cached preview bitmap references on memory pressure (called from `onTrimMemory`). */
    fun trimPreviewCache() {
        synchronized(previewCacheLock) {
            previewCache.clear()
            pngCache.clear()
        }
    }

    /** Renders a small square preview [Bitmap] for menu tiles (caller/Compose owns lifecycle). */
    fun renderPreview(kind: Kind, sizePx: Int): Bitmap {
        val safe = sizePx.coerceIn(32, 128)
        val bmp = Bitmap.createBitmap(safe, safe, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val scale = min(safe.toFloat() / kind.exportW, safe.toFloat() / kind.exportH)
        val drawW = kind.exportW * scale
        val drawH = kind.exportH * scale
        canvas.save()
        canvas.translate((safe - drawW) / 2f, (safe - drawH) / 2f)
        drawSticker(canvas, kind, drawW, drawH)
        canvas.restore()
        return bmp
    }

    private fun drawSticker(c: Canvas, kind: Kind, w: Float, h: Float) {
        val s = min(w, h)
        val cx = w / 2f
        val cy = h / 2f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        when (kind) {
            Kind.STAR -> {
                val outer = s * 0.43f
                val inner = outer * 0.45f
                val path = Path()
                for (i in 0 until 10) {
                    val r = if (i % 2 == 0) outer else inner
                    val a = -PI / 2.0 + i * PI / 5.0
                    val px = cx + (r * cos(a)).toFloat()
                    val py = cy + (r * sin(a)).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                fill.color = Color.argb(255, 255, 206, 56)
                c.drawPath(path, fill)
                stroke.color = Color.argb(255, 214, 146, 12)
                stroke.strokeWidth = s * 0.045f
                c.drawPath(path, stroke)
            }

            Kind.CHECK -> {
                val r = s * 0.42f
                fill.color = Color.argb(255, 46, 174, 108)
                c.drawCircle(cx, cy, r, fill)
                stroke.color = Color.argb(255, 28, 134, 78)
                stroke.strokeWidth = s * 0.04f
                c.drawCircle(cx, cy, r, stroke)
                val path = Path().apply {
                    moveTo(cx - r * 0.42f, cy + r * 0.02f)
                    lineTo(cx - r * 0.12f, cy + r * 0.34f)
                    lineTo(cx + r * 0.45f, cy - r * 0.30f)
                }
                stroke.color = Color.WHITE
                stroke.strokeWidth = s * 0.10f
                c.drawPath(path, stroke)
            }

            Kind.CROSS -> {
                val r = s * 0.42f
                fill.color = Color.argb(255, 224, 78, 86)
                c.drawCircle(cx, cy, r, fill)
                stroke.color = Color.argb(255, 178, 48, 56)
                stroke.strokeWidth = s * 0.04f
                c.drawCircle(cx, cy, r, stroke)
                val d = r * 0.38f
                stroke.color = Color.WHITE
                stroke.strokeWidth = s * 0.10f
                c.drawLine(cx - d, cy - d, cx + d, cy + d, stroke)
                c.drawLine(cx + d, cy - d, cx - d, cy + d, stroke)
            }

            Kind.WARNING -> {
                val path = Path().apply {
                    moveTo(cx, h * 0.11f)
                    lineTo(w * 0.89f, h * 0.85f)
                    lineTo(w * 0.11f, h * 0.85f)
                    close()
                }
                fill.color = Color.argb(255, 255, 196, 46)
                c.drawPath(path, fill)
                stroke.color = Color.argb(255, 204, 128, 10)
                stroke.strokeWidth = s * 0.055f
                c.drawPath(path, stroke)
                stroke.color = Color.argb(255, 64, 42, 8)
                stroke.strokeWidth = s * 0.085f
                c.drawLine(cx, h * 0.37f, cx, h * 0.60f, stroke)
                fill.color = Color.argb(255, 64, 42, 8)
                c.drawCircle(cx, h * 0.72f, s * 0.048f, fill)
            }

            Kind.IDEA -> {
                // Warm lightbulb + rays
                val bulbR = s * 0.25f
                val bulbCy = cy - s * 0.06f
                stroke.color = Color.argb(255, 244, 176, 30)
                stroke.strokeWidth = s * 0.045f
                val rayAngles = listOf(-150.0, -120.0, -90.0, -60.0, -30.0)
                for (deg in rayAngles) {
                    val rad = deg * PI / 180.0
                    c.drawLine(
                        cx + (bulbR * 1.32f * cos(rad)).toFloat(),
                        bulbCy + (bulbR * 1.32f * sin(rad)).toFloat(),
                        cx + (bulbR * 1.65f * cos(rad)).toFloat(),
                        bulbCy + (bulbR * 1.65f * sin(rad)).toFloat(),
                        stroke,
                    )
                }
                fill.color = Color.argb(255, 255, 224, 92)
                c.drawCircle(cx, bulbCy, bulbR, fill)
                stroke.color = Color.argb(255, 216, 148, 18)
                stroke.strokeWidth = s * 0.042f
                c.drawCircle(cx, bulbCy, bulbR, stroke)
                // Neck & base
                val baseTop = bulbCy + bulbR * 0.85f
                val baseW = bulbR * 0.92f
                fill.color = Color.argb(255, 138, 152, 168)
                c.drawRoundRect(
                    RectF(cx - baseW / 2f, baseTop, cx + baseW / 2f, baseTop + s * 0.14f),
                    s * 0.035f, s * 0.035f, fill,
                )
                fill.color = Color.argb(255, 96, 108, 124)
                c.drawRoundRect(
                    RectF(cx - baseW * 0.36f, baseTop + s * 0.13f, cx + baseW * 0.36f, baseTop + s * 0.19f),
                    s * 0.03f, s * 0.03f, fill,
                )
            }

            Kind.EXAM -> {
                val r = s * 0.42f
                fill.color = Color.argb(255, 255, 226, 160)
                c.drawRoundRect(RectF(cx - r, cy - r, cx + r, cy + r), s * 0.12f, s * 0.12f, fill)
                stroke.color = Color.argb(255, 196, 128, 24)
                stroke.strokeWidth = s * 0.045f
                c.drawRoundRect(RectF(cx - r, cy - r, cx + r, cy + r), s * 0.12f, s * 0.12f, stroke)
                drawCenteredGlyph(c, "EX", cx, cy, s * 0.32f, Color.argb(255, 88, 62, 24))
            }

            Kind.FORMULA -> {
                val r = s * 0.42f
                fill.color = Color.argb(255, 220, 232, 255)
                c.drawCircle(cx, cy, r, fill)
                stroke.color = Color.argb(255, 72, 110, 184)
                stroke.strokeWidth = s * 0.045f
                c.drawCircle(cx, cy, r, stroke)
                drawCenteredGlyph(c, "fx", cx, cy, s * 0.42f, Color.argb(255, 45, 70, 126))
            }

            Kind.QUESTION -> {
                val r = s * 0.42f
                fill.color = Color.argb(255, 52, 134, 224)
                c.drawCircle(cx, cy, r, fill)
                stroke.color = Color.argb(255, 32, 98, 178)
                stroke.strokeWidth = s * 0.04f
                c.drawCircle(cx, cy, r, stroke)
                drawCenteredGlyph(c, "?", cx, cy, s * 0.56f, Color.WHITE)
            }

            Kind.ARROW_RIGHT -> {
                val path = Path().apply {
                    moveTo(w * 0.10f, h * 0.34f)
                    lineTo(w * 0.56f, h * 0.34f)
                    lineTo(w * 0.56f, h * 0.16f)
                    lineTo(w * 0.90f, h * 0.50f)
                    lineTo(w * 0.56f, h * 0.84f)
                    lineTo(w * 0.56f, h * 0.66f)
                    lineTo(w * 0.10f, h * 0.66f)
                    close()
                }
                fill.color = Color.argb(255, 59, 130, 246)
                c.drawPath(path, fill)
                stroke.color = Color.argb(255, 37, 94, 196)
                stroke.strokeWidth = s * 0.04f
                c.drawPath(path, stroke)
            }

            Kind.ARROW_DOWN -> {
                val path = Path().apply {
                    moveTo(w * 0.34f, h * 0.10f)
                    lineTo(w * 0.66f, h * 0.10f)
                    lineTo(w * 0.66f, h * 0.56f)
                    lineTo(w * 0.84f, h * 0.56f)
                    lineTo(w * 0.50f, h * 0.90f)
                    lineTo(w * 0.16f, h * 0.56f)
                    lineTo(w * 0.34f, h * 0.56f)
                    close()
                }
                fill.color = Color.argb(255, 16, 158, 138)
                c.drawPath(path, fill)
                stroke.color = Color.argb(255, 12, 118, 102)
                stroke.strokeWidth = s * 0.04f
                c.drawPath(path, stroke)
            }

            Kind.RIBBON_YELLOW -> drawRibbon(
                c, w, h,
                fillColor = Color.argb(185, 255, 236, 120),
                accentColor = Color.argb(230, 230, 176, 22),
            )

            Kind.RIBBON_MINT -> drawRibbon(
                c, w, h,
                fillColor = Color.argb(185, 168, 240, 206),
                accentColor = Color.argb(230, 38, 166, 116),
            )

            Kind.RIBBON_PINK -> drawRibbon(
                c, w, h,
                fillColor = Color.argb(185, 255, 196, 214),
                accentColor = Color.argb(230, 216, 86, 128),
            )

            Kind.NOTE_FRAME -> {
                val pad = s * 0.08f
                val rect = RectF(pad, pad, w - pad, h - pad)
                val radius = s * 0.12f
                fill.color = Color.argb(42, 74, 134, 232)
                c.drawRoundRect(rect, radius, radius, fill)
                stroke.color = Color.argb(225, 59, 108, 212)
                stroke.strokeWidth = s * 0.036f
                stroke.pathEffect = DashPathEffect(floatArrayOf(s * 0.08f, s * 0.055f), 0f)
                c.drawRoundRect(rect, radius, radius, stroke)
                stroke.pathEffect = null
                // Subtle top accent bar
                fill.color = Color.argb(220, 59, 108, 212)
                c.drawRoundRect(
                    RectF(w * 0.28f, pad * 0.45f, w * 0.72f, pad * 1.45f),
                    s * 0.04f, s * 0.04f, fill,
                )
            }

            Kind.BADGE_1 -> drawNumberBadge(c, "1", cx, cy, s, Color.argb(255, 52, 126, 224), Color.argb(255, 32, 88, 176))
            Kind.BADGE_2 -> drawNumberBadge(c, "2", cx, cy, s, Color.argb(255, 16, 158, 138), Color.argb(255, 12, 118, 102))
            Kind.BADGE_3 -> drawNumberBadge(c, "3", cx, cy, s, Color.argb(255, 232, 146, 28), Color.argb(255, 186, 108, 16))
            Kind.BADGE_4 -> drawNumberBadge(c, "4", cx, cy, s, Color.argb(255, 138, 92, 214), Color.argb(255, 100, 60, 172))
        }
    }

    private fun drawRibbon(c: Canvas, w: Float, h: Float, fillColor: Int, accentColor: Int) {
        val pad = h * 0.12f
        val notch = h * 0.18f
        val path = Path().apply {
            moveTo(pad, pad)
            lineTo(w - pad, pad)
            lineTo(w - pad - notch, h / 2f)
            lineTo(w - pad, h - pad)
            lineTo(pad, h - pad)
            lineTo(pad + notch, h / 2f)
            close()
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = accentColor
            strokeWidth = h * 0.055f
            strokeJoin = Paint.Join.ROUND
        }
        c.drawPath(path, fill)
        c.drawPath(path, stroke)
    }

    private fun drawNumberBadge(
        c: Canvas,
        label: String,
        cx: Float,
        cy: Float,
        s: Float,
        bgColor: Int,
        borderColor: Int,
    ) {
        val r = s * 0.42f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = bgColor
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = borderColor
            strokeWidth = s * 0.045f
        }
        c.drawCircle(cx, cy, r, fill)
        c.drawCircle(cx, cy, r, stroke)
        drawCenteredGlyph(c, label, cx, cy, s * 0.52f, Color.WHITE)
    }

    private fun drawCenteredGlyph(c: Canvas, text: String, cx: Float, cy: Float, textSizePx: Float, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.textSize = textSizePx
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val fm = paint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        c.drawText(text, cx, baseline, paint)
    }
}
