package com.xnotes.gl

import android.graphics.Bitmap
import android.graphics.Canvas
import android.opengl.GLES30
import android.opengl.GLUtils
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.BoxContent
import com.xnotes.core.model.BoxStyle
import com.xnotes.core.model.ImageData
import com.xnotes.core.model.StickyNoteItem
import com.xnotes.core.model.TextItem
import com.xnotes.platform.AndroidRenderer
import com.xnotes.platform.ImageDecoder
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.ceil

/**
 * GL textures for placed images and [TextItem] cards on `.xcanvas`, rasterized/decoded on demand
 * at the size the current zoom needs and strictly bounded under [budgetBytes] for 2 GB RAM safety.
 *
 * Every bitmap is uploaded directly to OpenGL via [GLUtils.texImage2D] and recycled immediately.
 */
class TextureCache(private val budgetBytes: Long = DEFAULT_BUDGET_BYTES) {

    private class Entry(
        val texture: Int,
        val width: Int,
        val height: Int,
        /** Longest edge, in pixels, this texture was decoded for. */
        val decodedFor: Int,
        var lastUsedFrame: Long,
    ) {
        val bytes: Long get() = width.toLong() * height * 4
    }

    private class TextEntry(
        val texture: Int,
        val width: Int,
        val height: Int,
        val decodedFor: Int,
        val contentRef: BoxContent,
        val boxStyle: BoxStyle,
        val themeVersion: Int,
        var lastUsedFrame: Long,
    ) {
        val bytes: Long get() = width.toLong() * height * 4
    }

    private class TextInFlight(
        val decodedFor: Int,
        val contentRef: BoxContent,
        val boxStyle: BoxStyle,
        val themeVersion: Int,
    )

    private class Pending(val image: ImageData, val bitmap: Bitmap, val decodedFor: Int)

    private class PendingText(
        val item: TextItem,
        val bitmap: Bitmap?,
        val decodedFor: Int,
        val contentRef: BoxContent,
        val boxStyle: BoxStyle,
        val themeVersion: Int,
        val clearGen: Int,
    )

    private class StickyEntry(
        val texture: Int,
        val width: Int,
        val height: Int,
        val decodedFor: Int,
        val revision: Int,
        var lastUsedFrame: Long,
    ) {
        val bytes: Long get() = width.toLong() * height.toLong() * 4L
    }

    private class StickyInFlight(val decodedFor: Int, val revision: Int)

    private class PendingSticky(
        val item: StickyNoteItem,
        val bitmap: Bitmap?,
        val decodedFor: Int,
        val revision: Int,
        val clearGen: Int,
    )

    private val entries = IdentityHashMap<ImageData, Entry>()
    private val ready = ConcurrentLinkedQueue<Pending>()
    private val decoding = IdentityHashMap<ImageData, Int>()

    private val textEntries = IdentityHashMap<TextItem, TextEntry>()
    private val readyTexts = ConcurrentLinkedQueue<PendingText>()
    private val renderingTexts = IdentityHashMap<TextItem, TextInFlight>()
    private val evictedTexts = IdentityHashMap<TextItem, Int>()

    private val stickyEntries = IdentityHashMap<StickyNoteItem, StickyEntry>()
    private val readyStickies = ConcurrentLinkedQueue<PendingSticky>()
    private val renderingStickies = IdentityHashMap<StickyNoteItem, StickyInFlight>()

    @Volatile private var contextGen = -1
    @Volatile private var textClearGen = 0
    private var frame = 0L

    /** Bytes the live textures occupy, for the debug readout. */
    var residentBytes: Long = 0
        private set

    val textureCount: Int get() = entries.size + textEntries.size + stickyEntries.size

    /** A new context: every texture name is gone, so drop the lot rather than delete it. */
    fun onContextCreated(gen: Int) {
        contextGen = gen
        textClearGen++
        entries.clear()
        decoding.clear()
        while (true) (ready.poll() ?: break).bitmap.recycle()
        textEntries.clear()
        renderingTexts.clear()
        evictedTexts.clear()
        while (true) {
            val pt = readyTexts.poll() ?: break
            pt.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        stickyEntries.clear()
        renderingStickies.clear()
        while (true) {
            val ps = readyStickies.poll() ?: break
            ps.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        residentBytes = 0
    }

    /** Take in whatever finished decoding/rasterizing since the last frame. Call with the context current. */
    fun uploadPending() {
        while (true) {
            val next = ready.poll() ?: break
            decoding.remove(next.image)
            if (next.bitmap.isRecycled) continue
            val existing = entries.remove(next.image)
            if (existing != null) {
                residentBytes -= existing.bytes
                GLES30.glDeleteTextures(1, intArrayOf(existing.texture), 0)
            }
            val texId = uploadBitmapAndRecycle(next.bitmap)
            val entry = Entry(texId, next.bitmap.width, next.bitmap.height, next.decodedFor, frame)
            entries[next.image] = entry
            residentBytes += entry.bytes
        }
        while (true) {
            val next = readyTexts.poll() ?: break
            val inFlight = renderingTexts[next.item]
            if (inFlight != null &&
                inFlight.contentRef === next.contentRef &&
                inFlight.boxStyle == next.boxStyle &&
                inFlight.themeVersion == next.themeVersion &&
                inFlight.decodedFor == next.decodedFor
            ) {
                renderingTexts.remove(next.item)
            }
            val bmp = next.bitmap
            if (bmp == null || bmp.isRecycled) continue
            // Discard jobs orphaned by a scene reset, context change, or explicit eviction.
            if (next.clearGen != textClearGen || evictedTexts[next.item] == next.clearGen) {
                bmp.recycle()
                continue
            }
            val existing = textEntries[next.item]
            val incomingStale = next.contentRef !== next.item.content || next.boxStyle != next.item.box
            val existingFresh = existing != null &&
                existing.contentRef === next.item.content &&
                existing.boxStyle == next.item.box &&
                existing.themeVersion >= next.themeVersion
            if (incomingStale && existingFresh) {
                bmp.recycle()
                continue
            }
            val w = bmp.width
            val h = bmp.height
            if (existing != null) {
                textEntries.remove(next.item)
                residentBytes -= existing.bytes
                GLES30.glDeleteTextures(1, intArrayOf(existing.texture), 0)
            }
            val texId = uploadBitmapAndRecycle(bmp, mipmaps = true)
            val entry = TextEntry(texId, w, h, next.decodedFor, next.contentRef, next.boxStyle, next.themeVersion, frame)
            textEntries[next.item] = entry
            residentBytes += entry.bytes
        }
        while (true) {
            val next = readyStickies.poll() ?: break
            val inFlight = renderingStickies[next.item]
            if (inFlight != null && inFlight.revision == next.revision && inFlight.decodedFor == next.decodedFor) {
                renderingStickies.remove(next.item)
            }
            val bmp = next.bitmap
            if (bmp == null || bmp.isRecycled) continue
            // If evicted or cleared while rasterizing, renderingStickies no longer tracks this item.
            if (next.clearGen != textClearGen || inFlight == null) {
                bmp.recycle()
                continue
            }
            val existing = stickyEntries[next.item]
            if (next.revision != next.item.revision && existing != null && existing.revision == next.item.revision) {
                bmp.recycle()
                continue
            }
            val w = bmp.width
            val h = bmp.height
            if (existing != null) {
                stickyEntries.remove(next.item)
                residentBytes -= existing.bytes
                GLES30.glDeleteTextures(1, intArrayOf(existing.texture), 0)
            }
            val texId = uploadBitmapAndRecycle(bmp, mipmaps = true)
            val entry = StickyEntry(texId, w, h, next.decodedFor, next.revision, frame)
            stickyEntries[next.item] = entry
            residentBytes += entry.bytes
        }
    }

    private fun uploadBitmapAndRecycle(bitmap: Bitmap, mipmaps: Boolean = false): Int {
        val name = IntArray(1)
        GLES30.glGenTextures(1, name, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, name[0])
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MIN_FILTER,
            if (mipmaps) GLES30.GL_LINEAR_MIPMAP_LINEAR else GLES30.GL_LINEAR,
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        if (mipmaps) GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        bitmap.recycle()
        return name[0]
    }

    /**
     * The texture for [image] at a size that suits [wantedLongEdge] device pixels, or 0 when one is
     * not ready yet. Asks for a decode when there is nothing, or when what is held is coarse enough
     * that the difference would show.
     */
    fun textureFor(image: ImageData, wantedLongEdge: Int, decodeOn: (Runnable) -> Unit): Int {
        val target = targetSize(wantedLongEdge)
        val entry = entries[image]
        if (entry != null) {
            entry.lastUsedFrame = frame
            if (target > entry.decodedFor && entry.decodedFor < maxEdge(image)) request(image, target, decodeOn)
            return entry.texture
        }
        request(image, target, decodeOn)
        return 0
    }

    /**
     * The texture for [item] matching its current `(content, box, themeVersion)` at a resolution
     * suitable for [wantedLongEdge] (strictly `<= MAX_TEXT_EDGE = 2048px`), or 0 while rasterizing.
     */
    fun textureForText(
        item: TextItem,
        wantedLongEdge: Int,
        themeVersion: Int,
        decodeOn: (Runnable) -> Unit,
    ): Int {
        val content = item.content
        val box = item.box
        val target = targetTextSize(wantedLongEdge)
        val entry = textEntries[item]
        if (entry != null) {
            entry.lastUsedFrame = frame
            val stale = entry.contentRef !== content || entry.boxStyle != box || entry.themeVersion != themeVersion
            if (stale || (target > entry.decodedFor && entry.decodedFor < MAX_TEXT_EDGE)) {
                requestText(item, content, box, target, themeVersion, decodeOn)
            }
            return entry.texture
        }
        requestText(item, content, box, target, themeVersion, decodeOn)
        return 0
    }

    /** Immediately frees GPU texture memory for a removed [TextItem]. Call on GL thread. */
    fun evictText(item: TextItem) {
        renderingTexts.remove(item)
        evictedTexts[item] = textClearGen
        val existing = textEntries.remove(item) ?: return
        residentBytes -= existing.bytes
        GLES30.glDeleteTextures(1, intArrayOf(existing.texture), 0)
    }

    /** Texture for [item] matching its current [StickyNoteItem.revision] and zoom bucket, or 0 while rasterizing. */
    fun textureForSticky(item: StickyNoteItem, wantedLongEdge: Int, decodeOn: (Runnable) -> Unit): Int {
        val rev = item.revision
        val target = targetTextSize(wantedLongEdge)
        val entry = stickyEntries[item]
        if (entry != null) {
            entry.lastUsedFrame = frame
            val needsUpscale = target > entry.decodedFor && entry.decodedFor < MAX_TEXT_EDGE
            val needsDownscale = entry.decodedFor >= target * 4 && entry.decodedFor > 512
            if (entry.revision != rev || needsUpscale || needsDownscale) {
                requestSticky(item, rev, target, decodeOn)
            }
            return entry.texture
        }
        requestSticky(item, rev, target, decodeOn)
        return 0
    }

    /** Immediately frees GPU texture memory for a removed [StickyNoteItem]. Call on GL thread. */
    fun evictSticky(item: StickyNoteItem) {
        renderingStickies.remove(item)
        val existing = stickyEntries.remove(item) ?: return
        residentBytes -= existing.bytes
        GLES30.glDeleteTextures(1, intArrayOf(existing.texture), 0)
    }

    /** Immediately frees GPU texture memory for all cached [TextItem]s and [StickyNoteItem]s. Call on GL thread. */
    fun clearTexts() {
        textClearGen++
        for (entry in textEntries.values) {
            residentBytes -= entry.bytes
            GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
        }
        textEntries.clear()
        renderingTexts.clear()
        evictedTexts.clear()
        while (true) {
            val pt = readyTexts.poll() ?: break
            pt.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        for (entry in stickyEntries.values) {
            residentBytes -= entry.bytes
            GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
        }
        stickyEntries.clear()
        renderingStickies.clear()
        while (true) {
            val ps = readyStickies.poll() ?: break
            ps.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        if (residentBytes < 0L) residentBytes = 0L
    }

    /** Mark the start of a frame and evict whatever the budget no longer covers across images & text cards. */
    fun beginFrame() {
        frame++
        if (residentBytes <= budgetBytes) return
        val candidates = ArrayList<Pair<Long, () -> Unit>>(entries.size + textEntries.size)
        for ((image, entry) in entries) {
            if (entry.lastUsedFrame != frame) {
                candidates.add(entry.lastUsedFrame to {
                    GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
                    residentBytes -= entry.bytes
                    entries.remove(image)
                })
            }
        }
        for ((item, entry) in textEntries) {
            if (entry.lastUsedFrame != frame) {
                candidates.add(entry.lastUsedFrame to {
                    GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
                    residentBytes -= entry.bytes
                    textEntries.remove(item)
                })
            }
        }
        for ((item, entry) in stickyEntries) {
            if (entry.lastUsedFrame != frame) {
                candidates.add(entry.lastUsedFrame to {
                    GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
                    residentBytes -= entry.bytes
                    stickyEntries.remove(item)
                })
            }
        }
        candidates.sortBy { it.first }
        for ((_, evict) in candidates) {
            if (residentBytes <= budgetBytes) break
            evict()
        }
        if (residentBytes < 0L) residentBytes = 0L
    }

    /** Drop everything, deleting the textures. Call with the context current. */
    fun release() {
        textClearGen++
        for (entry in entries.values) GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
        entries.clear()
        decoding.clear()
        while (true) (ready.poll() ?: break).bitmap.recycle()
        for (entry in textEntries.values) GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
        textEntries.clear()
        renderingTexts.clear()
        evictedTexts.clear()
        while (true) {
            val pt = readyTexts.poll() ?: break
            pt.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        for (entry in stickyEntries.values) GLES30.glDeleteTextures(1, intArrayOf(entry.texture), 0)
        stickyEntries.clear()
        renderingStickies.clear()
        while (true) {
            val ps = readyStickies.poll() ?: break
            ps.bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
        residentBytes = 0
    }

    private fun request(image: ImageData, target: Int, decodeOn: (Runnable) -> Unit) {
        val already = decoding[image]
        if (already != null && already >= target) return
        decoding[image] = target
        val gen = contextGen
        decodeOn(
            Runnable {
                val edge = target.coerceAtMost(maxEdge(image))
                val bitmap = runCatching { ImageDecoder.decodeSampledFile(image.file.path, edge, edge) }.getOrNull()
                if (bitmap == null || gen != contextGen) {
                    bitmap?.recycle()
                    return@Runnable
                }
                ready.add(Pending(image, bitmap, target))
            },
        )
    }

    private fun requestText(
        item: TextItem,
        content: BoxContent,
        box: BoxStyle,
        target: Int,
        themeVersion: Int,
        decodeOn: (Runnable) -> Unit,
    ) {
        val already = renderingTexts[item]
        if (already != null &&
            already.contentRef === content &&
            already.boxStyle == box &&
            already.themeVersion == themeVersion &&
            already.decodedFor >= target
        ) {
            return
        }
        evictedTexts.remove(item)
        renderingTexts[item] = TextInFlight(target, content, box, themeVersion)
        val gen = contextGen
        val cGen = textClearGen
        decodeOn(
            Runnable {
                val bitmap = rasterizeTextItem(item, content, box, target)
                if (gen != contextGen || cGen != textClearGen) {
                    bitmap?.let { if (!it.isRecycled) it.recycle() }
                    return@Runnable
                }
                // Always enqueue (even null on failure) so renderingTexts clears on the GL thread.
                readyTexts.add(PendingText(item, bitmap, target, content, box, themeVersion, cGen))
            },
        )
    }

    private fun rasterizeTextItem(
        item: TextItem,
        content: BoxContent,
        box: BoxStyle,
        targetLongEdge: Int,
    ): Bitmap? {
        val localBounds = textLocalPaintBounds(content, box)
        if (localBounds.w <= 0.0 || localBounds.h <= 0.0) return null
        val maxSide = maxOf(localBounds.w, localBounds.h).coerceAtLeast(1.0)
        val cappedTarget = targetLongEdge.coerceIn(MIN_TEXT_EDGE, MAX_TEXT_EDGE)
        val scale = (cappedTarget.toDouble() / maxSide).coerceAtMost(MAX_TEXT_SCALE)
        val bmpW = ceil(localBounds.w * scale).toInt().coerceIn(1, MAX_TEXT_EDGE)
        val bmpH = ceil(localBounds.h * scale).toInt().coerceIn(1, MAX_TEXT_EDGE)
        val bmp = try {
            Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        return try {
            val canvas = Canvas(bmp)
            val sx = bmpW.toFloat() / localBounds.w.toFloat()
            val sy = bmpH.toFloat() / localBounds.h.toFloat()
            canvas.scale(sx, sy)
            canvas.translate((-localBounds.left).toFloat(), (-localBounds.top).toFloat())
            item.paintSnapshotAtOrigin(AndroidRenderer(canvas), content, box)
            bmp
        } catch (_: Throwable) {
            if (!bmp.isRecycled) bmp.recycle()
            null
        }
    }

    private fun requestSticky(
        item: StickyNoteItem,
        revision: Int,
        target: Int,
        decodeOn: (Runnable) -> Unit,
    ) {
        val already = renderingStickies[item]
        if (already != null && already.revision == revision && already.decodedFor >= target) return
        val snapshot = item.renderSnapshot()
        renderingStickies[item] = StickyInFlight(target, revision)
        val gen = contextGen
        val cGen = textClearGen
        decodeOn(
            Runnable {
                val bitmap = rasterizeStickyItem(item, snapshot, target)
                if (gen != contextGen || cGen != textClearGen) {
                    bitmap?.let { if (!it.isRecycled) it.recycle() }
                    return@Runnable
                }
                readyStickies.add(PendingSticky(item, bitmap, target, revision, cGen))
            },
        )
    }

    private fun rasterizeStickyItem(
        item: StickyNoteItem,
        snapshot: StickyNoteItem.RenderSnapshot,
        targetLongEdge: Int,
    ): Bitmap? {
        val pb = snapshot.paintBounds()
        if (pb.w <= 0.0 || pb.h <= 0.0) return null
        val maxSide = maxOf(pb.w, pb.h).coerceAtLeast(1.0)
        val cappedTarget = targetLongEdge.coerceIn(MIN_TEXT_EDGE, MAX_TEXT_EDGE)
        val scale = (cappedTarget.toDouble() / maxSide).coerceAtMost(MAX_TEXT_SCALE)
        val bmpW = ceil(pb.w * scale).toInt().coerceIn(1, MAX_TEXT_EDGE)
        val bmpH = ceil(pb.h * scale).toInt().coerceIn(1, MAX_TEXT_EDGE)
        val bmp = try {
            Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        return try {
            val canvas = Canvas(bmp)
            canvas.scale(bmpW.toFloat() / pb.w.toFloat(), bmpH.toFloat() / pb.h.toFloat())
            item.paintSnapshotAtLocalOrigin(AndroidRenderer(canvas), snapshot)
            bmp
        } catch (_: Throwable) {
            if (!bmp.isRecycled) bmp.recycle()
            null
        }
    }

    private fun targetSize(wantedLongEdge: Int): Int {
        var size = MIN_EDGE
        while (size < wantedLongEdge && size < MAX_EDGE) size *= 2
        return size
    }

    private fun targetTextSize(wantedLongEdge: Int): Int {
        var size = MIN_TEXT_EDGE
        while (size < wantedLongEdge && size < MAX_TEXT_EDGE) size *= 2
        return size.coerceAtMost(MAX_TEXT_EDGE)
    }

    private fun maxEdge(image: ImageData): Int = maxOf(image.width, image.height).coerceAtLeast(1)

    companion object {
        /** Texture memory the cache aims to stay under. */
        const val DEFAULT_BUDGET_BYTES = 96L * 1024 * 1024

        /** Smallest and largest decode edge for placed images, in pixels. */
        const val MIN_EDGE = 128
        const val MAX_EDGE = 4096

        /** Strict bitmap bounds for [TextItem] & [StickyNoteItem] rasterization (<= 2048px for 2 GB RAM safety). */
        const val MIN_TEXT_EDGE = 256
        const val MAX_TEXT_EDGE = 2048
        private const val MAX_TEXT_SCALE = 4.0

        /** Content-space paint rect of a [TextItem] relative to `item.pos` (text top-left), including frame bleed. */
        internal fun textLocalPaintBounds(content: BoxContent, box: BoxStyle): Rect {
            val bleed = (if (box.outlined) box.borderWidth / 2.0 else 0.0) + 1.0
            return Rect(
                -TextItem.PAD_X - bleed,
                -TextItem.PAD_Y - bleed,
                content.w + 2.0 * (TextItem.PAD_X + bleed),
                content.h + 2.0 * (TextItem.PAD_Y + bleed),
            )
        }
    }
}
