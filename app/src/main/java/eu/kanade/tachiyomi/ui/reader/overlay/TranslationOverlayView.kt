package eu.kanade.tachiyomi.ui.reader.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import eu.kanade.tachiyomi.core.translate.TranslatedBlock
import eu.kanade.tachiyomi.core.translate.VerticalAlign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Draws translated text on top of the original page, masking the original
 * text by sampling the background color in a ring around each block.
 *
 * See docs/decisions/0001-bubble-agnostic-text-masking.md for the rationale
 * behind the ring-sample approach (no bubble detection).
 */
class TranslationOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private data class RenderItem(
        val sourceRect: Rect, // the block's box as the engine sent it (stitch matching key)
        val textSourceRect: Rect, // text-render target, grown into free background
        var viewRect: RectF, // mapped text-render target
        val masks: List<MaskRegion>, // per-line masks (source coords + color)
        var maskViewRects: List<RectF>, // mapped per-line view rects
        val textColor: Int,
        // Mutable so cross-page stitching can swap the text + alignment in place
        // without recomputing geometry (and without re-snapshotting the matrix,
        // which shifted the whole overlay).
        var text: String,
        val angle: Float,
        var verticalAlign: VerticalAlign,
        // Inpainted reconstruction of the cluster region (source-space). The
        // patch is alpha-masked: opaque only where original ink was detected
        // and reconstructed, transparent everywhere else. So blitting the whole
        // patch repaints only the glyph pixels and leaves the surrounding
        // background untouched — no box-edge seam. null → flat-fill fallback.
        val patch: Bitmap?,
        val patchSourceRect: Rect,
        var patchViewRect: RectF,
        // Typical original glyph size (source px), caps the translated text size
        // so it tracks the page's own lettering and scales with zoom. 0 = unknown.
        val glyphSourceSize: Float,
    ) {
        // Fitted layout, reused across frames until the box or text changes.
        var layout: StaticLayout? = null
        var layoutTextSize = 0f
        var layoutKey: String? = null
    }

    private data class MaskRegion(
        val sourceRect: Rect,
        val fillColor: Int,
    )

    private class InpaintResult(
        val patch: Bitmap,
        val bgColor: Int, // robust mean of background-class pixels
        val inkColor: Int?, // mean of reliably-detected ink pixels, or null
    )

    /** One mip level for push-pull inpainting: planar RGB + per-pixel weight. */
    private class PyramidLevel(val w: Int, val h: Int) {
        val r = FloatArray(w * h)
        val g = FloatArray(w * h)
        val b = FloatArray(w * h)
        val wt = FloatArray(w * h) // 1 = known, 0 = hole, (0,1) = blended
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    // Bilinear filtering so the upscaled inpaint patch doesn't show pixel
    // blocks when the page is zoomed in.
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
    }

    // Diagnostic — draw a red 1px outline around each rect so we can see
    // exactly where translations land vs. where the original bubbles are.
    // Toggle DEBUG_OUTLINES to false to disable.
    private val debugStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.RED
        strokeWidth = 1f * resources.displayMetrics.density
    }
    private val debugDetectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.CYAN
        strokeWidth = 1.5f * resources.displayMetrics.density
    }
    private val spinnerBackingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(180, 0, 0, 0)
    }
    private val spinnerArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 4f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }

    private var items: List<RenderItem> = emptyList()
    private var cornerMarkers: FloatArray? = null // [tlX, tlY, brX, brY]

    // The push-pull inpaint in [buildRenderItem] is heavy, so it runs off the
    // main thread. [buildGeneration] is bumped by every [updateBlocks]/[clear];
    // a finished build only installs if its generation is still current,
    // otherwise its freshly-built patches are recycled (no leak, no stale draw).
    private val buildScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var buildGeneration = 0

    private var isLoading = false
    private var spinnerAngle = 0f
    private val spinnerAnimator: ValueAnimator =
        ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 900L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                spinnerAngle = it.animatedValue as Float
                invalidate()
            }
        }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
        // Always draw above the page image regardless of child add-order. The
        // image view (SubsamplingScaleImageView) can be added to the shared
        // parent AFTER this overlay — e.g. when a scroll/toggle trigger creates
        // the overlay before the page finishes loading — which would otherwise
        // paint the image on top and hide the overlay (translation, debug dots,
        // and spinner all invisible). A non-zero Z forces Z-ordered drawing.
        translationZ = OVERLAY_TRANSLATION_Z
    }

    fun showLoading() {
        if (isLoading) return
        isLoading = true
        if (!spinnerAnimator.isStarted) spinnerAnimator.start()
        invalidate()
    }

    fun hideLoading() {
        if (!isLoading) return
        isLoading = false
        spinnerAnimator.cancel()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        spinnerAnimator.cancel()
        // NOTE: do NOT clear items / recycle patches here. RecyclerView
        // temporarily detaches item views during normal scroll caching, and
        // the view is reattached without a rebind — clearing here would wipe a
        // still-valid overlay (scroll away + back = blank). Patch bitmaps are
        // released to GC by clear()/updateBlocks(); they are never manually
        // recycled while a frame may still be drawing them.
    }

    fun updateBlocks(
        blocks: List<TranslatedBlock>,
        sourceBitmap: Bitmap,
        imageToViewMatrix: Matrix,
    ) {
        // matrix values: [MSCALE_X, MSKEW_X, MTRANS_X, MSKEW_Y, MSCALE_Y, MTRANS_Y, ...]
        tlog("TranslateOverlay") {
            val mv = FloatArray(9).also { imageToViewMatrix.getValues(it) }
            "matrix: scale=(${"%.3f".format(mv[0])}, ${"%.3f".format(mv[4])}) " +
                "trans=(${"%.1f".format(mv[2])}, ${"%.1f".format(mv[5])}) " +
                "view=${width}x$height bitmap=${sourceBitmap.width}x${sourceBitmap.height}"
        }
        // Image corner markers — green dots at the mapped (0,0) and (W,H) of
        // the source bitmap. If these don't land on the actual top-left and
        // bottom-right of the displayed image, overlay frame is misaligned
        // with SSIV.
        cornerMarkers = if (DEBUG_OUTLINES) {
            val tl = floatArrayOf(0f, 0f)
            val br = floatArrayOf(sourceBitmap.width.toFloat(), sourceBitmap.height.toFloat())
            imageToViewMatrix.mapPoints(tl)
            imageToViewMatrix.mapPoints(br)
            tl + br
        } else {
            null
        }

        // Build (incl. the heavy push-pull inpaint) off the main thread, then
        // install on main. A newer updateBlocks/clear bumps buildGeneration; a
        // stale build discards + recycles its patches instead of installing.
        val generation = ++buildGeneration
        buildScope.launch {
            val built = withContext(Dispatchers.Default) {
                buildRenderItems(blocks, sourceBitmap, imageToViewMatrix)
            }
            if (generation != buildGeneration) {
                // Never installed or drawn — safe to free immediately.
                built.forEach { it.patch?.recycle() }
                return@launch
            }
            // Don't recycle the outgoing items' patches here: this view is
            // hardware-accelerated, so the RenderThread may still be drawing them
            // from an in-flight frame. Calling Bitmap.recycle() frees the native
            // pixels mid-draw and crashes libhwui (SIGSEGV on RenderThread). Drop
            // the references and let GC reclaim them instead.
            items = built
            tlog("TranslateOverlay") { "updateBlocks complete: ${items.size} items rendered" }
            invalidate()
        }
    }

    /** Heavy per-block build (push-pull inpaint, color sampling). Off-main safe. */
    private fun buildRenderItems(
        blocks: List<TranslatedBlock>,
        sourceBitmap: Bitmap,
        imageToViewMatrix: Matrix,
    ): List<RenderItem> {
        val built = mutableListOf<RenderItem>()
        for ((idx, block) in blocks.withIndex()) {
            try {
                // Filter on source-rect validity (stable in bitmap coords).
                if (block.boundingBox.width() < 1 || block.boundingBox.height() < 1) {
                    tlog("TranslateOverlay") { "  skip degenerate source rect ${block.boundingBox.toShortString()}" }
                    continue
                }
                built += buildRenderItem(block, sourceBitmap, imageToViewMatrix, idx)
            } catch (t: Throwable) {
                Log.e(
                    "TranslateOverlay",
                    "block[$idx] failed to build (src=${block.boundingBox.toShortString()}, " +
                        "maskRects=${block.maskRects.size}): ${t.javaClass.simpleName}: ${t.message}",
                    t,
                )
            }
        }
        return built
    }

    private fun buildRenderItem(
        block: TranslatedBlock,
        sourceBitmap: Bitmap,
        imageToViewMatrix: Matrix,
        idx: Int,
    ): RenderItem {
        tlog("TranslateOverlay") { "  block[$idx] src=${block.boundingBox.toShortString()}" }

        // Hole rects = the per-line text boxes, slightly dilated so glyph
        // anti-aliasing fringe outside the tight ML Kit box also gets covered.
        val holeRects = (block.maskRects.ifEmpty { listOf(block.boundingBox) })
            .map { dilate(it, HOLE_DILATE_PX, sourceBitmap) }

        // Inpaint region = bounding box of all holes, expanded by a margin so
        // push-pull has surrounding background to reconstruct from. Clamp to
        // the bitmap.
        val region = dilate(unionOfRects(holeRects), INPAINT_MARGIN_PX, sourceBitmap)
        val inpaint = runCatching { inpaintPatch(sourceBitmap, region, holeRects) }
            .onFailure { Log.e("TranslateOverlay", "inpaint failed for block[$idx]: ${it.message}", it) }
            .getOrNull()
        val patch = inpaint?.patch

        // Robust paper color (mean of background-class pixels), used to pick the
        // text color and as the flat-fill fallback color.
        val bgColor = inpaint?.bgColor
            ?: sampleBackgroundColor(sourceBitmap, unionOfRects(holeRects))

        // Per-line masks use the SAME dilated rects as the inpaint holes, so
        // the region we blit exactly matches the region we reconstructed
        // (including the glyph fringe). fillColor is only used when patch == null.
        val masks = holeRects.map { maskBox ->
            MaskRegion(sourceRect = maskBox, fillColor = bgColor)
        }
        val maskViewRects = masks.map { mask ->
            RectF(mask.sourceRect).also { imageToViewMatrix.mapRect(it) }
        }

        // Prefer reproducing the original ink color (so black text stays black,
        // a colored caption keeps its hue). Fall back to B/W-by-luminance when
        // there's no reliable ink estimate or it'd be too low-contrast on the bg.
        val textColor = chooseTextColor(bgColor, inpaint?.inkColor)

        // The engine's box hugs the source ink, but English needs more room than
        // CJK. Grow it into the surrounding free background (the bubble interior)
        // so the text isn't shrunk to fit. A vertical block grows from its real
        // columns, mostly sideways: the engine's landscape-reshaped box ignores the
        // bubble and spilled past narrow ones. Rotated and stitched blocks keep
        // their box: the rotation pivots on it and stitched halves meet at the seam.
        val textRect = when {
            block.angle != 0f || block.verticalAlign != VerticalAlign.CENTER -> Rect(block.boundingBox)
            block.isVertical && block.maskRects.isNotEmpty() -> growIntoBackground(
                sourceBitmap,
                unionOfRects(block.maskRects),
                bgColor,
                maxScaleX = VERTICAL_GROW_MAX_X,
                maxScaleY = TEXT_GROW_MAX,
            )
            else -> growIntoBackground(sourceBitmap, block.boundingBox, bgColor)
        }
        val rectF = RectF(textRect).also { imageToViewMatrix.mapRect(it) }
        tlog("TranslateOverlay") {
            "  block[$idx] text=${textRect.toShortString()} → view=${rectF.toShortString()}"
        }

        return RenderItem(
            sourceRect = block.boundingBox,
            textSourceRect = textRect,
            viewRect = rectF,
            masks = masks,
            maskViewRects = maskViewRects,
            textColor = textColor,
            text = block.translatedText,
            angle = block.angle,
            verticalAlign = block.verticalAlign,
            patch = patch,
            patchSourceRect = region,
            patchViewRect = RectF(region).also { imageToViewMatrix.mapRect(it) },
            glyphSourceSize = block.maskRects
                .map { min(it.width(), it.height()).toFloat() }
                .sorted()
                .let { if (it.isEmpty()) 0f else it[it.size / 2] },
        )
    }

    /**
     * Expand [rect] side by side in [GROW_STEP_FRACTION] steps while the newly
     * covered strip is still mostly background ([bgColor]-like), stopping at the
     * bubble outline, art, or [maxScaleX]/[maxScaleY]× the original size. Bubble-agnostic
     * like the masking: it never asks what shape the bubble is, only whether the
     * pixels next to the text are free.
     */
    private fun growIntoBackground(
        bitmap: Bitmap,
        rect: Rect,
        bgColor: Int,
        maxScaleX: Float = TEXT_GROW_MAX,
        maxScaleY: Float = TEXT_GROW_MAX,
    ): Rect {
        val bgLum = luminance255(bgColor)
        val maxGrowX = (rect.width() * (maxScaleX - 1f) / 2f).toInt()
        val maxGrowY = (rect.height() * (maxScaleY - 1f) / 2f).toInt()
        val step = (min(rect.width(), rect.height()) * GROW_STEP_FRACTION).toInt().coerceAtLeast(2)
        val out = Rect(rect)
        var growL = true
        var growT = true
        var growR = true
        var growB = true
        while (growL || growT || growR || growB) {
            if (growL) {
                val nl = out.left - step
                growL = nl >= 0 && rect.left - nl <= maxGrowX &&
                    isBackgroundStrip(bitmap, nl, out.top, out.left, out.bottom, bgLum)
                if (growL) out.left = nl
            }
            if (growR) {
                val nr = out.right + step
                growR = nr <= bitmap.width && nr - rect.right <= maxGrowX &&
                    isBackgroundStrip(bitmap, out.right, out.top, nr, out.bottom, bgLum)
                if (growR) out.right = nr
            }
            if (growT) {
                val nt = out.top - step
                growT = nt >= 0 && rect.top - nt <= maxGrowY &&
                    isBackgroundStrip(bitmap, out.left, nt, out.right, out.top, bgLum)
                if (growT) out.top = nt
            }
            if (growB) {
                val nb = out.bottom + step
                growB = nb <= bitmap.height && nb - rect.bottom <= maxGrowY &&
                    isBackgroundStrip(bitmap, out.left, out.bottom, out.right, nb, bgLum)
                if (growB) out.bottom = nb
            }
        }
        // Step back from whatever stopped each grown side (the bubble outline or
        // art) so the text doesn't touch it.
        out.left = min(out.left + step, rect.left)
        out.top = min(out.top + step, rect.top)
        out.right = max(out.right - step, rect.right)
        out.bottom = max(out.bottom - step, rect.bottom)
        return out
    }

    /** True if nearly all sampled pixels of the strip match the background luminance. */
    private fun isBackgroundStrip(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int, bgLum: Int): Boolean {
        var total = 0
        var matching = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                total++
                if (kotlin.math.abs(luminance255(bitmap.getPixel(x, y)) - bgLum) <= GROW_LUMA_TOLERANCE) matching++
                x += GROW_SAMPLE_STRIDE
            }
            y += GROW_SAMPLE_STRIDE
        }
        return total > 0 && matching >= total * GROW_MIN_BACKGROUND_FRAC
    }

    /**
     * Re-map cached source-space rects through a fresh matrix. Use this when
     * the underlying SSIV's layout changes (page enters viewport, recycler
     * resize, rotation) — avoids running OCR again.
     */
    fun setMatrix(imageToViewMatrix: Matrix) {
        if (items.isEmpty()) return
        for (item in items) {
            val rectF = RectF(item.textSourceRect)
            imageToViewMatrix.mapRect(rectF)
            item.viewRect = rectF
            item.maskViewRects = item.masks.map { mask ->
                RectF(mask.sourceRect).also { imageToViewMatrix.mapRect(it) }
            }
            item.patchViewRect = RectF(item.patchSourceRect).also { imageToViewMatrix.mapRect(it) }
        }
        if (DEBUG_OUTLINES) {
            cornerMarkers?.let { existing ->
                // top-left
                val tl = floatArrayOf(0f, 0f)
                imageToViewMatrix.mapPoints(tl)
                existing[0] = tl[0]
                existing[1] = tl[1]
                // bottom-right (use the previous BR-source via inverse — not
                // worth it; just leave as-is, the corner marker is debug-only)
            }
        }
        invalidate()
    }

    fun clear() {
        // Invalidate any in-flight async build so it discards (and recycles its
        // patches) instead of installing onto a now-cleared/rebound page.
        buildGeneration++
        // Drop references and let GC reclaim the patch bitmaps — never recycle()
        // them here, a hardware-accelerated frame may still reference them on the
        // RenderThread (use-after-free → native crash).
        items = emptyList()
        invalidate()
    }

    /**
     * Cross-page stitching only changes a fragment's text + vertical alignment,
     * not its geometry. Update matching items in place (matched by source box)
     * and redraw — reusing the already-correct view rects. Crucially this does
     * NOT recompute the source→view matrix, which (when re-snapshotted at a
     * different scroll/layout moment) shifted the whole overlay.
     */
    fun updateStitchedText(blocks: List<TranslatedBlock>) {
        if (items.isEmpty()) return
        var changed = false
        for (block in blocks) {
            val item = items.firstOrNull { it.sourceRect == block.boundingBox } ?: continue
            if (item.text != block.translatedText || item.verticalAlign != block.verticalAlign) {
                item.text = block.translatedText
                item.verticalAlign = block.verticalAlign
                changed = true
            }
        }
        if (changed) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        // First pass: erase the original text. When we have an inpainted patch
        // for the cluster, blit it whole — it's alpha-masked, so only the
        // reconstructed glyph pixels are painted and the surrounding background
        // is left untouched (no box-edge seam). The reconstruction continues
        // the surrounding gradient / screentone instead of stamping a flat
        // color. Fall back to the flat sampled fill if inpainting was
        // unavailable. Patch is axis-aligned in source coords, so this happens
        // outside cluster rotation.
        for (item in items) {
            val patch = item.patch
            if (patch != null) {
                canvas.drawBitmap(patch, null, item.patchViewRect, bitmapPaint)
            } else {
                for (i in item.masks.indices) {
                    fillPaint.color = item.masks[i].fillColor
                    canvas.drawRect(item.maskViewRects[i], fillPaint)
                }
            }
        }

        // Detection-outline pass (debug): cyan stroke around each line ML Kit
        // detected. Useful to see whether OCR missed text or split text wrong.
        if (DEBUG_DETECTED_BOXES) {
            for (item in items) {
                for (rect in item.maskViewRects) {
                    canvas.drawRect(rect, debugDetectionPaint)
                }
            }
        }

        // Second pass: render translated text inside the (possibly transposed)
        // boundingBox. Rotation applies only to the text rendering — masks
        // already covered the original ink in pass 1.
        for (item in items) {
            val cx = item.viewRect.centerX()
            val cy = item.viewRect.centerY()

            canvas.save()
            if (item.angle != 0f) canvas.rotate(item.angle, cx, cy)

            drawAutoSizedText(canvas, item)
            if (DEBUG_OUTLINES) canvas.drawRect(item.viewRect, debugStrokePaint)
            canvas.restore()
        }

        if (DEBUG_OUTLINES) drawCornerMarkers(canvas)
        if (isLoading) drawSpinner(canvas)
    }

    private fun drawCornerMarkers(canvas: Canvas) {
        val pts = cornerMarkers ?: return
        val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GREEN
            style = Paint.Style.FILL
        }
        val r = 12f * resources.displayMetrics.density
        canvas.drawCircle(pts[0], pts[1], r, markerPaint)
        canvas.drawCircle(pts[2], pts[3], r, markerPaint)
    }

    private fun drawSpinner(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val backingRadius = 24f * density
        val arcRadius = 14f * density
        val cx = width / 2f
        val cy = height / 2f

        canvas.drawCircle(cx, cy, backingRadius, spinnerBackingPaint)
        canvas.drawArc(
            cx - arcRadius,
            cy - arcRadius,
            cx + arcRadius,
            cy + arcRadius,
            spinnerAngle,
            270f,
            false,
            spinnerArcPaint,
        )
    }

    private fun drawAutoSizedText(canvas: Canvas, item: RenderItem) {
        val width = item.viewRect.width().toInt()
        val height = item.viewRect.height().toInt()
        if (width <= 0 || height <= 0) return

        textPaint.color = item.textColor
        // Measure/wrap with FILL so glyph widths are the plain text widths (the
        // outline stroke below is applied only when drawing).
        textPaint.style = Paint.Style.FILL

        // Cap at the original lettering's size (mapped to view space, so it grows
        // with zoom); fall back to a fixed cap when the glyph size is unknown.
        val viewScale = item.viewRect.height() / item.textSourceRect.height().coerceAtLeast(1)
        val glyphCap = if (item.glyphSourceSize > 0f) {
            item.glyphSourceSize * viewScale * MAX_TEXT_TO_GLYPH
        } else {
            FALLBACK_MAX_TEXT_DP * resources.displayMetrics.density
        }
        val minSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, MIN_TEXT_SP, resources.displayMetrics)
        val maxSize = min(height.toFloat(), glyphCap).coerceAtLeast(minSize)

        val key = "$width:$height:${maxSize.toInt()}:${item.text}"
        val cached = item.layout
        val layout = if (cached != null && item.layoutKey == key) {
            textPaint.textSize = item.layoutTextSize
            cached
        } else {
            fitLayout(item.text, width, height, minSize, maxSize).also {
                item.layout = it
                item.layoutTextSize = textPaint.textSize
                item.layoutKey = key
            }
        }

        val xOffset = item.viewRect.left
        // Cross-page stitched fragments bottom-align (upper page) / top-align
        // (lower page) so the split sentence meets flush at the page seam.
        val yOffset = when (item.verticalAlign) {
            VerticalAlign.TOP -> item.viewRect.top
            VerticalAlign.BOTTOM -> item.viewRect.bottom - layout.height
            VerticalAlign.CENTER -> item.viewRect.top + (height - layout.height) / 2f
        }
        canvas.save()
        canvas.translate(xOffset, yOffset)
        // Contrasting outline first so the text stays legible wherever a wrapped
        // line lands — including over dark art the per-line mask didn't cover.
        // The fill pass paints the solid glyph on top, leaving only the outward
        // half of the stroke as a halo. Cheap (same layout drawn twice), and it
        // never paints a background panel over the art.
        val stroke = (textPaint.textSize * OUTLINE_RATIO).coerceAtLeast(OUTLINE_MIN_PX)
        textPaint.style = Paint.Style.STROKE
        textPaint.strokeWidth = stroke
        textPaint.strokeJoin = Paint.Join.ROUND
        textPaint.color = outlineColorFor(item.textColor)
        layout.draw(canvas)

        textPaint.style = Paint.Style.FILL
        textPaint.color = item.textColor
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Largest text size in [minSize]..[maxSize] whose layout fits [width]×[height]
     * (binary search). Leaves [textPaint] at the chosen size. If even [minSize]
     * doesn't fit, the min-size layout is returned and may overflow the box.
     */
    private fun fitLayout(text: String, width: Int, height: Int, minSize: Float, maxSize: Float): StaticLayout {
        var lo = minSize
        var hi = maxSize
        var best: StaticLayout? = null
        var bestSize = minSize
        while (hi - lo > 0.5f) {
            val mid = (lo + hi) / 2f
            textPaint.textSize = mid
            val layout = buildLayout(text, width)
            // Fit vertically AND horizontally. StaticLayout wraps to `width`,
            // but a word longer than `width` can't be broken — that line draws
            // past the box edge (and center-aligned, out both sides). Reject any
            // size where a line's real width overflows, not just over-tall ones.
            if (layout.height <= height && layoutFitsWidth(layout, width)) {
                best = layout
                bestSize = mid
                lo = mid
            } else {
                hi = mid
            }
        }
        textPaint.textSize = bestSize
        return best ?: buildLayout(text, width)
    }

    /** A light halo for dark text, dark halo for light text. */
    private fun outlineColorFor(textColor: Int): Int =
        if (luminance(textColor) < 0.5) Color.WHITE else Color.BLACK

    /**
     * True if no line's rendered width exceeds [width] (i.e. nothing spills) and
     * no word was broken across lines — StaticLayout splits a word that can't fit
     * ("character" / "s"); a smaller size that keeps it whole reads better.
     */
    private fun layoutFitsWidth(layout: StaticLayout, width: Int): Boolean {
        val text = layout.text
        for (i in 0 until layout.lineCount) {
            if (layout.getLineWidth(i) > width) return false
            val end = layout.getLineEnd(i)
            if (i < layout.lineCount - 1 && end in 1 until text.length &&
                text[end - 1].isLetterOrDigit() && text[end].isLetterOrDigit()
            ) {
                return false
            }
        }
        return true
    }

    private fun buildLayout(text: String, width: Int): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1f)
            .build()
    }

    private fun sampleBackgroundColor(bitmap: Bitmap, rect: Rect): Int {
        val ring = RING_THICKNESS_PX
        val outer = Rect(
            max(0, rect.left - ring),
            max(0, rect.top - ring),
            min(bitmap.width, rect.right + ring),
            min(bitmap.height, rect.bottom + ring),
        )
        val inner = Rect(
            max(0, rect.left),
            max(0, rect.top),
            min(bitmap.width, rect.right),
            min(bitmap.height, rect.bottom),
        )
        if (outer.width() <= 0 || outer.height() <= 0) return Color.WHITE

        val maxSamples = MAX_SAMPLES_PER_BLOCK
        val perimeter = max(1, 2 * (outer.width() + outer.height()))
        val stride = max(1, perimeter / maxSamples)

        val reds = IntArray(maxSamples)
        val greens = IntArray(maxSamples)
        val blues = IntArray(maxSamples)
        var n = 0

        var idx = 0
        for (y in outer.top until outer.bottom) {
            for (x in outer.left until outer.right) {
                val isInRing = x < inner.left || x >= inner.right ||
                    y < inner.top || y >= inner.bottom
                if (!isInRing) continue
                if (idx % stride == 0 && n < maxSamples) {
                    val px = bitmap.getPixel(x, y)
                    reds[n] = Color.red(px)
                    greens[n] = Color.green(px)
                    blues[n] = Color.blue(px)
                    n++
                }
                idx++
            }
        }

        if (n == 0) return Color.WHITE

        return Color.rgb(median(reds, n), median(greens, n), median(blues, n))
    }

    private fun dilate(rect: Rect, by: Int, bitmap: Bitmap): Rect = Rect(
        max(0, rect.left - by),
        max(0, rect.top - by),
        min(bitmap.width, rect.right + by),
        min(bitmap.height, rect.bottom + by),
    )

    /**
     * Pick the translated-text color. Prefer the original ink color so black
     * text stays black and a colored caption keeps its hue, but only if it has
     * enough luminance contrast against the (inpainted) background to stay
     * legible; otherwise fall back to plain black/white by background luminance.
     */
    private fun chooseTextColor(bgColor: Int, inkColor: Int?): Int {
        if (inkColor != null) {
            val contrast = kotlin.math.abs(luminance(inkColor) - luminance(bgColor))
            if (contrast >= MIN_TEXT_CONTRAST) return inkColor
        }
        return if (luminance(bgColor) < 0.5) Color.WHITE else Color.BLACK
    }

    /**
     * Push-pull (image-pyramid) inpainting over [region] of [bitmap]. Within
     * each [holes] box we detect the actual ink pixels (local Otsu threshold)
     * and treat only those as unknown, so the inter-glyph background is never
     * touched. The known pixels are downsampled into a Gaussian-ish pyramid
     * ignoring holes (the "pull"), then the pyramid is collapsed back down
     * filling holes from coarser levels (the "push"). The result reproduces the
     * low-frequency content of the surrounding background — flat colors, smooth
     * gradients, and the average tone of screentone.
     *
     * Returned bitmap is **alpha-masked**: opaque only at reconstructed ink
     * pixels, transparent elsewhere, so it can be blitted whole without a
     * box-edge seam. Returns null if the region is empty.
     *
     * Coordinates in [holes] are in source-bitmap space; offset into
     * region-local space here.
     */
    private fun inpaintPatch(bitmap: Bitmap, region: Rect, holes: List<Rect>): InpaintResult? {
        val w = region.width()
        val h = region.height()
        if (w <= 0 || h <= 0) return null

        val px = IntArray(w * h)
        bitmap.getPixels(px, 0, w, region.left, region.top, w, h)

        // Per-pixel luminance, used for ink/background separation.
        val lum = IntArray(w * h) { luminance255(px[it]) }

        // Detect ink pixels inside each box. Falls back to whole-box holes when
        // the box doesn't look like clean high-contrast text. inkAccum gathers
        // the original ink color [rSum, gSum, bSum, count] from the reliable
        // boxes so we can reproduce it as the translated text color.
        val isHole = BooleanArray(w * h)
        val inkAccum = LongArray(4)
        for (hole in holes) markInkHoles(isHole, px, lum, region, hole, w, h, inkAccum)
        // Grow the ink mask to swallow the anti-alias halo around glyphs. A fixed
        // 1px left faint glyph outlines ("ghosts") on large lettering, so it
        // scales with the glyph size (the holes' short side).
        val glyph = holes.map { min(it.width(), it.height()) }.sorted().let { it[it.size / 2] }
        val inkDilate = max(INK_DILATE_MIN_PX, (glyph * INK_DILATE_RATIO).toInt())
        dilateMask(isHole, w, h, inkDilate)

        // Level 0: color channels + weight (1 = known, 0 = hole).
        var lvl = PyramidLevel(w, h)
        for (i in px.indices) {
            val c = px[i]
            lvl.r[i] = Color.red(c).toFloat()
            lvl.g[i] = Color.green(c).toFloat()
            lvl.b[i] = Color.blue(c).toFloat()
            lvl.wt[i] = if (isHole[i]) 0f else 1f
        }

        // Pull: build coarser levels until 1x1 (or cap), ignoring zero-weight px.
        val pyramid = ArrayList<PyramidLevel>()
        pyramid.add(lvl)
        var guard = 0
        while ((lvl.w > 1 || lvl.h > 1) && guard++ < MAX_PYRAMID_LEVELS) {
            lvl = pull(lvl)
            pyramid.add(lvl)
        }

        // Push: collapse coarse → fine, filling holes from the parent level.
        for (i in pyramid.size - 2 downTo 0) push(pyramid[i], pyramid[i + 1])

        val out = IntArray(w * h)
        val base = pyramid[0]
        // Robust background color = mean of the known (non-hole) original px.
        var bgR = 0L
        var bgG = 0L
        var bgB = 0L
        var bgN = 0L
        for (i in out.indices) {
            val alpha = if (isHole[i]) 0xFF else 0
            out[i] = Color.argb(
                alpha,
                base.r[i].toInt().coerceIn(0, 255),
                base.g[i].toInt().coerceIn(0, 255),
                base.b[i].toInt().coerceIn(0, 255),
            )
            if (!isHole[i]) {
                val c = px[i]
                bgR += Color.red(c)
                bgG += Color.green(c)
                bgB += Color.blue(c)
                bgN++
            }
        }
        val bgColor = if (bgN > 0) {
            Color.rgb((bgR / bgN).toInt(), (bgG / bgN).toInt(), (bgB / bgN).toInt())
        } else {
            Color.WHITE
        }
        val inkColor = if (inkAccum[3] > 0) {
            val n = inkAccum[3]
            Color.rgb((inkAccum[0] / n).toInt(), (inkAccum[1] / n).toInt(), (inkAccum[2] / n).toInt())
        } else {
            null
        }
        return InpaintResult(
            patch = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888),
            bgColor = bgColor,
            inkColor = inkColor,
        )
    }

    /**
     * Mark the ink pixels inside one text [hole] box as holes in [isHole].
     * Uses Otsu's method on luminance to split the box into two classes and
     * decides which class is background by looking at the box's border ring
     * (the dilation margin, which is background by construction). If the box
     * isn't cleanly bimodal — low contrast, or an implausible ink fraction
     * (e.g. screentone read as "ink") — it falls back to marking the whole box,
     * preserving the original box-inpaint behavior for the hard cases.
     */
    private fun markInkHoles(
        isHole: BooleanArray,
        px: IntArray,
        lum: IntArray,
        region: Rect,
        hole: Rect,
        w: Int,
        h: Int,
        inkAccum: LongArray,
    ) {
        val l = max(0, hole.left - region.left)
        val t = max(0, hole.top - region.top)
        val rr = min(w, hole.right - region.left)
        val bb = min(h, hole.bottom - region.top)
        if (rr <= l || bb <= t) return

        fun markWholeBox() {
            for (y in t until bb) {
                val row = y * w
                for (x in l until rr) isHole[row + x] = true
            }
        }

        val area = (rr - l) * (bb - t)
        if (area < MIN_INK_BOX_AREA) {
            markWholeBox()
            return
        }

        // Otsu threshold over the box's luminance histogram.
        val hist = IntArray(256)
        for (y in t until bb) {
            val row = y * w
            for (x in l until rr) hist[lum[row + x]]++
        }
        val thr = otsuThreshold(hist, area)

        // Border ring mean tells us which side of the threshold is background.
        var borderSum = 0L
        var borderN = 0
        for (x in l until rr) {
            borderSum += lum[t * w + x]
            borderN++
            borderSum += lum[(bb - 1) * w + x]
            borderN++
        }
        for (y in t until bb) {
            borderSum += lum[y * w + l]
            borderN++
            borderSum += lum[y * w + (rr - 1)]
            borderN++
        }
        val borderMean = if (borderN > 0) (borderSum / borderN).toInt() else 255
        val bgIsBright = borderMean >= thr

        // Classify and gather stats for the reliability check.
        var inkN = 0
        var inkSum = 0L
        var bgN = 0
        var bgSum = 0L
        for (y in t until bb) {
            val row = y * w
            for (x in l until rr) {
                val v = lum[row + x]
                val isInk = if (bgIsBright) v < thr else v >= thr
                if (isInk) {
                    inkN++
                    inkSum += v
                } else {
                    bgN++
                    bgSum += v
                }
            }
        }
        val inkFrac = inkN.toFloat() / area
        val contrast = if (inkN > 0 && bgN > 0) {
            kotlin.math.abs((bgSum / bgN) - (inkSum / inkN)).toInt()
        } else {
            0
        }

        if (contrast < MIN_INK_CONTRAST || inkFrac < MIN_INK_FRAC || inkFrac > MAX_INK_FRAC) {
            markWholeBox()
            return
        }

        for (y in t until bb) {
            val row = y * w
            for (x in l until rr) {
                val v = lum[row + x]
                val isInk = if (bgIsBright) v < thr else v >= thr
                if (isInk) {
                    isHole[row + x] = true
                    val c = px[row + x]
                    inkAccum[0] += Color.red(c)
                    inkAccum[1] += Color.green(c)
                    inkAccum[2] += Color.blue(c)
                    inkAccum[3]++
                }
            }
        }
    }

    /** Otsu's between-class-variance threshold over a 256-bin histogram. */
    private fun otsuThreshold(hist: IntArray, total: Int): Int {
        var sumAll = 0.0
        for (i in 0 until 256) sumAll += i.toDouble() * hist[i]
        var sumB = 0.0
        var wB = 0
        var best = 0.0
        var thr = 127
        for (i in 0 until 256) {
            wB += hist[i]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += i.toDouble() * hist[i]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) {
                best = between
                thr = i
            }
        }
        return thr
    }

    /** In-place morphological dilation of a boolean mask by [r] (square). */
    private fun dilateMask(mask: BooleanArray, w: Int, h: Int, r: Int) {
        if (r <= 0) return
        val src = mask.copyOf()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                if (src[i]) continue
                var hit = false
                var dy = -r
                loop@ while (dy <= r) {
                    val yy = y + dy
                    if (yy in 0 until h) {
                        var dx = -r
                        while (dx <= r) {
                            val xx = x + dx
                            if (xx in 0 until w && src[yy * w + xx]) {
                                hit = true
                                break@loop
                            }
                            dx++
                        }
                    }
                    dy++
                }
                if (hit) mask[i] = true
            }
        }
    }

    /** Rec.601 luma, 0..255, alpha ignored. */
    private fun luminance255(color: Int): Int =
        (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)).toInt()

    /** Weighted 2x2 downsample; zero-weight (hole) pixels contribute nothing. */
    private fun pull(src: PyramidLevel): PyramidLevel {
        val nw = (src.w + 1) / 2
        val nh = (src.h + 1) / 2
        val dst = PyramidLevel(nw, nh)
        for (y in 0 until nh) {
            for (x in 0 until nw) {
                var sw = 0f
                var sr = 0f
                var sg = 0f
                var sb = 0f
                for (dy in 0..1) {
                    val sy = 2 * y + dy
                    if (sy >= src.h) continue
                    for (dx in 0..1) {
                        val sx = 2 * x + dx
                        if (sx >= src.w) continue
                        val i = sy * src.w + sx
                        val cw = src.wt[i]
                        if (cw == 0f) continue
                        sw += cw
                        sr += cw * src.r[i]
                        sg += cw * src.g[i]
                        sb += cw * src.b[i]
                    }
                }
                val o = y * nw + x
                if (sw > 0f) {
                    dst.r[o] = sr / sw
                    dst.g[o] = sg / sw
                    dst.b[o] = sb / sw
                    dst.wt[o] = min(1f, sw)
                }
            }
        }
        return dst
    }

    /** Fill holes in [fine] by bilinearly upsampling the known content of [coarse]. */
    private fun push(fine: PyramidLevel, coarse: PyramidLevel) {
        for (y in 0 until fine.h) {
            for (x in 0 until fine.w) {
                val i = y * fine.w + x
                if (fine.wt[i] >= 1f) continue // known pixel — keep as-is

                // Map fine pixel center to continuous coarse coordinates.
                val fx = (x + 0.5f) / 2f - 0.5f
                val fy = (y + 0.5f) / 2f - 0.5f
                val x0 = kotlin.math.floor(fx).toInt()
                val y0 = kotlin.math.floor(fy).toInt()
                val tx = fx - x0
                val ty = fy - y0

                var sw = 0f
                var sr = 0f
                var sg = 0f
                var sb = 0f
                for (cy in 0..1) {
                    val yy = (y0 + cy).coerceIn(0, coarse.h - 1)
                    val wy = if (cy == 0) 1f - ty else ty
                    for (cx in 0..1) {
                        val xx = (x0 + cx).coerceIn(0, coarse.w - 1)
                        val wx = if (cx == 0) 1f - tx else tx
                        val ci = yy * coarse.w + xx
                        val cw = coarse.wt[ci] * wx * wy
                        if (cw <= 0f) continue
                        sw += cw
                        sr += cw * coarse.r[ci]
                        sg += cw * coarse.g[ci]
                        sb += cw * coarse.b[ci]
                    }
                }
                if (sw <= 0f) continue
                val a = fine.wt[i] // 0 for full holes; partial for half-known
                fine.r[i] = a * fine.r[i] + (1f - a) * (sr / sw)
                fine.g[i] = a * fine.g[i] + (1f - a) * (sg / sw)
                fine.b[i] = a * fine.b[i] + (1f - a) * (sb / sw)
                fine.wt[i] = 1f
            }
        }
    }

    private fun unionOfRects(rects: List<Rect>): Rect {
        val first = rects.first()
        var l = first.left
        var t = first.top
        var r = first.right
        var b = first.bottom
        for (i in 1 until rects.size) {
            val cur = rects[i]
            l = min(l, cur.left)
            t = min(t, cur.top)
            r = max(r, cur.right)
            b = max(b, cur.bottom)
        }
        return Rect(l, t, r, b)
    }

    private fun median(values: IntArray, size: Int): Int {
        val copy = values.copyOf(size)
        copy.sort()
        return copy[size / 2]
    }

    private fun luminance(color: Int): Double {
        val r = Color.red(color) / 255.0
        val g = Color.green(color) / 255.0
        val b = Color.blue(color) / 255.0
        return sqrt(0.299 * r * r + 0.587 * g * g + 0.114 * b * b)
    }

    companion object {
        // Z (px) lifting the overlay above the page image. The image view sits
        // at Z=0, so any positive value wins the draw order; kept comfortably
        // above 0 to survive any future elevation on sibling views.
        private const val OVERLAY_TRANSLATION_Z = 100f
        private const val RING_THICKNESS_PX = 4
        private const val MAX_SAMPLES_PER_BLOCK = 256

        // Grow each text box before erasing so glyph anti-alias fringe is covered.
        private const val HOLE_DILATE_PX = 2

        // Surrounding background context fed to the inpaint, in source pixels.
        private const val INPAINT_MARGIN_PX = 14

        // Safety cap on pyramid depth (a 4k page needs ~12 levels to reach 1px).
        private const val MAX_PYRAMID_LEVELS = 16

        // Ink-mask tuning. Grow detected ink to cover the AA halo: this fraction of
        // the glyph size, and never less than the minimum.
        private const val INK_DILATE_MIN_PX = 2
        private const val INK_DILATE_RATIO = 0.06f

        // Below this box area, skip ink detection and just hole the whole box.
        private const val MIN_INK_BOX_AREA = 64

        // Reliability gates: if the box isn't cleanly bimodal text, fall back to
        // whole-box inpaint. Contrast is mean-luma gap between the two classes.
        private const val MIN_INK_CONTRAST = 45
        private const val MIN_INK_FRAC = 0.02f
        private const val MAX_INK_FRAC = 0.6f

        // Min luminance gap (0..1) for reusing the original ink color as the
        // text color; below this we fall back to plain black/white.
        private const val MIN_TEXT_CONTRAST = 0.25

        // Contrasting text outline (halo) so glyphs stay readable on any
        // background. Stroke width = textSize × ratio (full width; the fill pass
        // covers the inner half, leaving ~half as the visible halo).
        private const val OUTLINE_RATIO = 0.18f
        private const val OUTLINE_MIN_PX = 3f

        // Temporary visual diagnostic for the webtoon-overlay drift investigation.
        // Flip to false once we're satisfied.
        private const val DEBUG_OUTLINES = false

        // Cyan outlines around each detected line bbox — for confirming ML Kit
        // sees all the text and lines aren't being merged/missed wrongly.
        private const val DEBUG_DETECTED_BOXES = false

        // Text-box growth into free bubble background (see growIntoBackground).
        private const val TEXT_GROW_MAX = 1.6f // max size per dimension vs. the ink box
        private const val VERTICAL_GROW_MAX_X = 3f // vertical source: room to widen for English
        private const val GROW_STEP_FRACTION = 0.15f // step, × the box's short side
        private const val GROW_SAMPLE_STRIDE = 2
        private const val GROW_LUMA_TOLERANCE = 40

        // Strict on purpose: an outline crossing a long strip is only a few % of it.
        private const val GROW_MIN_BACKGROUND_FRAC = 0.985f

        // Translated text size bounds.
        private const val MIN_TEXT_SP = 9f
        private const val MAX_TEXT_TO_GLYPH = 0.9f // × the original glyph size
        private const val FALLBACK_MAX_TEXT_DP = 32f
    }
}
