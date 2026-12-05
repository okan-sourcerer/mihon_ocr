package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.content.res.Resources
import android.graphics.Matrix
import android.graphics.PointF
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.overlay.TranslationOverlayView
import eu.kanade.tachiyomi.ui.reader.overlay.decodeOcrBitmap
import eu.kanade.tachiyomi.ui.reader.overlay.tlog
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.dpToPx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Holder of the webtoon reader for a single page of a chapter.
 *
 * @param frame the root view for this holder.
 * @param viewer the webtoon viewer.
 * @constructor creates a new webtoon holder.
 */
class WebtoonPageHolder(
    private val frame: ReaderPageImageView,
    viewer: WebtoonViewer,
) : WebtoonBaseHolder(frame, viewer) {

    /**
     * Loading progress bar to indicate the current progress.
     */
    private val progressIndicator = createProgressIndicator()

    /**
     * Progress bar container. Needed to keep a minimum height size of the holder, otherwise the
     * adapter would create more views to fill the screen, which is not wanted.
     */
    private lateinit var progressContainer: ViewGroup

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    /**
     * Getter to retrieve the height of the recycler view.
     */
    private val parentHeight
        get() = viewer.recycler.height

    /**
     * Page of a chapter.
     */
    private var page: ReaderPage? = null

    private val scope = MainScope()

    /**
     * Job for loading the page.
     */
    private var loadJob: Job? = null

    private var translationOverlay: TranslationOverlayView? = null
    private var translationJob: Job? = null

    /**
     * Page this holder has a *successful* translation posted for. Mirrors
     * [eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder.translatedFor].
     * Used to dedup the toggle/refresh re-fires without blocking a re-attempt
     * for a page that was skipped (e.g. OCR empty, or matrix not ready).
     */
    private var translatedFor: ReaderPage? = null

    /** Size of the bitmap OCR ran on; overlay boxes are in its coordinates. */
    private var ocrBitmapWidth = 0
    private var ocrBitmapHeight = 0

    /**
     * OCR result waiting for a usable source→view matrix. OCR can finish while
     * the SSIV is still being laid out (chapter transitions / first page),
     * where [computeSourceToViewMatrix] returns null. Rather than discard the
     * expensive result, we stash it here and push it from [pushFreshMatrix]
     * (called by the layout listener and the settle ticks) the moment the SSIV
     * is ready. Cleared once pushed.
     */
    private var pendingBlocks: List<eu.kanade.tachiyomi.core.translate.TranslatedBlock>? = null
    private var pendingBitmap: android.graphics.Bitmap? = null

    /**
     * Re-pushes a fresh source→view matrix to the overlay whenever the SSIV
     * is laid out. RecyclerView preloads pages while they're offscreen, so the
     * matrix captured at OCR-completion time can be stale by the time the user
     * actually views the page. This listener keeps the overlay in sync.
     */
    private val ssivLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        pushFreshMatrix()
    }

    private val matrixSettleRunnable = Runnable { pushFreshMatrix() }

    private fun pushFreshMatrix() {
        // If we have an OCR result still waiting for a matrix, prefer pushing
        // that (it installs items); otherwise just re-map the existing overlay.
        if (pendingBlocks != null) {
            tryPushPending()
            return
        }
        val overlay = translationOverlay ?: return
        val matrix = computeSourceToViewMatrix() ?: return
        overlay.setMatrix(matrix)
    }

    /**
     * Push the stashed OCR result to the overlay once the SSIV is ready. No-op
     * while the matrix is still unavailable — a later layout/settle tick will
     * call this again. Clears the pending state on success.
     */
    private fun tryPushPending() {
        val blocks = pendingBlocks ?: return
        val bitmap = pendingBitmap ?: return
        val activePage = page ?: return
        val matrix = computeSourceToViewMatrix() ?: return
        val overlay = ensureOverlay()
        overlay.updateBlocks(blocks, bitmap, matrix)
        overlay.hideLoading()
        translatedFor = activePage
        val bmpW = bitmap.width
        val bmpH = bitmap.height
        pendingBlocks = null
        pendingBitmap = null
        tlog("TranslateOverlay") { "pushed pending translation (${blocks.size} blocks)" }
        // Offer this page's clusters for cross-page bubble stitching. The
        // coordinator pairs edge-touching clusters with adjacent pages and, if a
        // split bubble is found, calls back into [applyStitch]. Safe to re-submit
        // (already-stitched fragments are skipped), so stitch re-pushes don't loop.
        viewer.stitchCoordinator.submit(activePage, blocks, bmpW, bmpH, this)
    }

    /**
     * Apply a cross-page stitch result: one fragment's text/alignment changed.
     * Only text + alignment differ (geometry is identical), so we update the
     * existing overlay items in place — no bitmap re-decode and, critically, no
     * matrix re-snapshot (which previously shifted the whole overlay by ~the
     * fragment's distance from the page top).
     */
    fun applyStitch(forPage: ReaderPage, updatedBlocks: List<eu.kanade.tachiyomi.core.translate.TranslatedBlock>) {
        if (page !== forPage) return
        translationOverlay?.updateStitchedText(updatedBlocks)
    }

    /**
     * After OCR completes we have one matrix snapshot — but at chapter
     * transitions the RecyclerView keeps doing layout/animation work that
     * affects the page's effective scale for hundreds of ms afterwards.
     * The bounds-only [OnLayoutChangeListener] misses these. Schedule a few
     * settle re-pushes to converge on the final position.
     */
    private fun scheduleMatrixSettle() {
        frame.removeCallbacks(matrixSettleRunnable)
        for (delay in MATRIX_SETTLE_DELAYS_MS) {
            frame.postDelayed(matrixSettleRunnable, delay)
        }
    }

    init {
        refreshLayoutParams()

        frame.onImageLoaded = { onImageDecoded() }
        frame.onImageLoadError = { error -> setError(error) }
        frame.onScaleChanged = {
            viewer.activity.hideMenu()
            // The SSIV fires this when it finalizes its fit scale/center after
            // the image becomes ready. The overlay's matrix snapshot may have
            // been taken during the transient (image briefly vertically centered
            // before the WRAP_CONTENT frame shrinks to it), leaving it offset —
            // re-sync here so the overlay tracks the page's final position.
            pushFreshMatrix()
        }
    }

    /**
     * Binds the given [page] with this view holder, subscribing to its state.
     */
    fun bind(page: ReaderPage) {
        // Drop the previous page's stitch state before rebinding.
        viewer.stitchCoordinator.forget(this.page)
        this.page = page
        loadJob?.cancel()
        loadJob = scope.launch { loadPageAndProcessStatus() }
        // Drop translation state from the previous page so we don't briefly
        // render stale overlays before the new page's OCR fires.
        translationJob?.cancel()
        translationJob = null
        translatedFor = null
        pendingBlocks = null
        pendingBitmap = null
        frame.getPageContentView()?.removeOnLayoutChangeListener(ssivLayoutListener)
        frame.removeCallbacks(matrixSettleRunnable)
        translationOverlay?.clear()
        translationOverlay?.hideLoading()
        refreshLayoutParams()
    }

    private fun refreshLayoutParams() {
        frame.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (!viewer.isContinuous) {
                bottomMargin = 15.dpToPx
            }

            marginEnd = viewer.recycler.sidePaddingPixels
            marginStart = viewer.recycler.sidePaddingPixels
        }
    }

    /**
     * Called when the view is recycled and added to the view pool.
     */
    override fun recycle() {
        loadJob?.cancel()
        loadJob = null

        viewer.stitchCoordinator.forget(page)
        translationJob?.cancel()
        translationJob = null
        translatedFor = null
        pendingBlocks = null
        pendingBitmap = null
        frame.getPageContentView()?.removeOnLayoutChangeListener(ssivLayoutListener)
        frame.removeCallbacks(matrixSettleRunnable)
        translationOverlay?.clear()
        translationOverlay?.hideLoading()

        removeErrorLayout()
        frame.recycle()
        progressIndicator.setProgress(0)
        progressContainer.isVisible = true
    }

    /**
     * Decodes the bound page, runs OCR + translation on the active provider,
     * and posts results to this holder's [TranslationOverlayView]. Mirrors
     * [eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder.triggerTranslation].
     */
    fun triggerTranslation(targetLang: String = "en", force: Boolean = false) {
        val activePage = page ?: return
        if (!force) {
            // Already have a good translation for this page → nothing to do.
            // A *failed*/skipped page leaves translatedFor null, so it stays
            // eligible for re-attempt (e.g. when scrolled back into view).
            if (translatedFor === activePage) return
            // An attempt is already running for this page — don't cancel and
            // restart it. The scroll re-trigger fires this method repeatedly;
            // without this guard OCR would never finish during a long scroll.
            if (translationJob?.isActive == true) return
        }
        // Pin the page identity at launch time so a recycle/rebind during the
        // ~1-3s OCR window can't paint stale translations onto a different page.
        val launchPageId = activePage.identityKey()
        translationJob?.cancel()
        val overlay = ensureOverlay()
        overlay.showLoading()
        translationJob = scope.launch {
            try {
                val streamFn = activePage.stream ?: return@launch
                val pageView = frame.getPageContentView() ?: return@launch

                // Decode off the main thread — webtoon pages are huge and a
                // main-thread decode freezes the UI (badly so on emulators).
                // OCR the same processed (split/rotated, border-cropped) image
                // the frame shows, or the overlay lands in the wrong place.
                // Only the subsampling view crops borders; strips are drawn uncropped
                val cropBorders = viewer.config.imageCropBorders && frame.getSubsamplingView() != null
                val bitmap = withContext(Dispatchers.IO) {
                    runCatching {
                        val source = streamFn().use { process(Buffer().readFrom(it)) }
                        decodeOcrBitmap(context, source, cropBorders)
                    }.getOrNull()
                } ?: return@launch
                // Holder may have rebound during the (now suspending) decode.
                if (page?.identityKey() != launchPageId) return@launch

                // ML Kit Japanese (especially) sometimes returns 0 blocks on a
                // page that visibly has text — internal nondeterminism. Retry
                // a few times with backoff before giving up. Pages that really
                // have no text just spend the extra attempts and finish empty.
                var blocks: List<eu.kanade.tachiyomi.core.translate.TranslatedBlock> = emptyList()
                for (attempt in 0 until MAX_OCR_ATTEMPTS) {
                    if (attempt > 0) {
                        tlog("TranslateOverlay") { "OCR returned empty, retry $attempt" }
                        kotlinx.coroutines.delay(RETRY_BACKOFF_MS * attempt)
                        // Cancellation check on retry — if holder was rebound
                        // during backoff, stop.
                        if (page?.identityKey() != launchPageId) return@launch
                    }
                    blocks = try {
                        TranslationEngine.recognizeAndTranslate(
                            bitmap,
                            targetLang,
                            viewer.activity.viewModel.translateSourceLang(),
                        )
                    } catch (e: eu.kanade.tachiyomi.core.translate.TranslationModelNotReadyException) {
                        // No point retrying — the model just isn't installed.
                        viewer.activity.viewModel.notifyTranslateModelMissing(e.sourceLang)
                        return@launch
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        logcat(LogPriority.WARN, t) { "translate failed" }
                        emptyList()
                    }
                    if (blocks.isNotEmpty()) break
                }

                if (blocks.isEmpty()) return@launch

                // Post-OCR, before touching the overlay, verify the holder is
                // still bound to the same page we started OCR on. If not, drop
                // the result on the floor — the new page will trigger its own.
                if (page?.identityKey() != launchPageId) {
                    tlog("TranslateOverlay") { "dropping stale translation (page rebound during OCR)" }
                    return@launch
                }

                // Stash the result and install the matrix-push hooks. The push
                // itself happens in tryPushPending() once the SSIV has a usable
                // matrix — which may be NOW, or only after the chapter-
                // transition layout settles. We never discard a finished OCR
                // result just because the matrix isn't ready this instant; the
                // layout listener + settle ticks below will push it when it is.
                pendingBlocks = blocks
                pendingBitmap = bitmap
                ocrBitmapWidth = bitmap.width
                ocrBitmapHeight = bitmap.height
                pageView.removeOnLayoutChangeListener(ssivLayoutListener)
                pageView.addOnLayoutChangeListener(ssivLayoutListener)
                scheduleMatrixSettle()
                tryPushPending()
            } finally {
                // Keep the spinner up while a result is still pending a matrix;
                // tryPushPending() hides it once actually drawn.
                if (pendingBlocks == null) overlay.hideLoading()
            }
        }
    }

    /** Stable per-page identity. Same object instance across rebinds for the same page. */
    private fun ReaderPage.identityKey(): Any = this

    companion object {
        /**
         * Delays at which to re-push the source→view matrix after OCR finishes.
         * Chapter transitions can keep doing settling layout work for ~1-3s
         * after the page is "ready"; these catch positions that would
         * otherwise stay stale until the user scrolls.
         */
        private val MATRIX_SETTLE_DELAYS_MS = longArrayOf(150L, 500L, 1500L, 3000L)

        /** Maximum OCR attempts before accepting an empty result. */
        private const val MAX_OCR_ATTEMPTS = 3

        /** Backoff between OCR retries (multiplied by attempt number). */
        private const val RETRY_BACKOFF_MS = 250L
    }

    fun clearTranslation() {
        viewer.stitchCoordinator.forget(page)
        translationJob?.cancel()
        translationJob = null
        translatedFor = null
        pendingBlocks = null
        pendingBitmap = null
        frame.getPageContentView()?.removeOnLayoutChangeListener(ssivLayoutListener)
        frame.removeCallbacks(matrixSettleRunnable)
        translationOverlay?.clear()
        translationOverlay?.hideLoading()
    }

    private fun ensureOverlay(): TranslationOverlayView {
        return translationOverlay ?: TranslationOverlayView(context).also {
            translationOverlay = it
            frame.addView(it, MATCH_PARENT, MATCH_PARENT)
        }
    }

    /**
     * Maps OCR bitmap coordinates onto the frame the overlay is drawn in. Webtoon pages
     * normally draw through a [WebtoonStripImageView], which scales the page uniformly
     * to its own width from its top-left corner; the subsampling view is still used
     * when a page isn't drawn as strips.
     */
    private fun computeSourceToViewMatrix(): Matrix? {
        frame.getSubsamplingView()?.let { return it.computeSourceToViewMatrix() }
        val strip = frame.getStripView() ?: return null
        if (strip.width == 0 || strip.height == 0 || ocrBitmapWidth <= 0) return null
        val scale = strip.width.toFloat() / ocrBitmapWidth
        return Matrix().apply {
            postScale(scale, scale)
            postTranslate(strip.left.toFloat(), strip.top.toFloat())
        }
    }

    /**
     * Map OCR-bitmap coordinates to view coordinates. Scales by the OCR bitmap's
     * own size rather than the SSIV's source size: a long strip shown through
     * Coil is decoded down-sampled to the view, while OCR runs at full size.
     */
    private fun SubsamplingScaleImageView.computeSourceToViewMatrix(): Matrix? {
        if (!isReady || ocrBitmapWidth <= 0 || ocrBitmapHeight <= 0) return null
        val origin = sourceToViewCoord(PointF(0f, 0f)) ?: return null
        val far = sourceToViewCoord(PointF(sWidth.toFloat(), sHeight.toFloat())) ?: return null
        val sx = (far.x - origin.x) / ocrBitmapWidth
        val sy = (far.y - origin.y) / ocrBitmapHeight
        return Matrix().apply {
            postScale(sx, sy)
            postTranslate(origin.x, origin.y)
        }
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if there is no page or the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
    private suspend fun loadPageAndProcessStatus() {
        val page = page ?: return
        val loader = page.chapter.pageLoader ?: return
        supervisorScope {
            launch(Dispatchers.IO) {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                when (state) {
                    Page.State.Queue -> setQueued()
                    Page.State.LoadPage -> setLoading()
                    Page.State.DownloadImage -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            progressIndicator.setProgress(value)
                        }
                    }
                    Page.State.Ready -> setImage()
                    is Page.State.Error -> setError(state.error)
                }
            }
        }
    }

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading
     */
    private fun setDownloading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        progressIndicator.setProgress(0)

        val streamFn = page?.stream ?: return

        try {
            val buffer = withContext(Dispatchers.IO) { streamFn().use { Buffer().readFrom(it) } }
            // Splitting and merging decode the image, which is CPU work
            val (source, isAnimated) = withContext(Dispatchers.Default) {
                val source = process(buffer)
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                Pair(source, isAnimated)
            }
            withContext(Dispatchers.Main) {
                frame.setImage(
                    source,
                    isAnimated,
                    ReaderPageImageView.Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = SubsamplingScaleImageView.SCALE_TYPE_FIT_WIDTH,
                        cropBorders = viewer.config.imageCropBorders,
                    ),
                )
                removeErrorLayout()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withContext(Dispatchers.Main) {
                setError(e)
            }
        }
    }

    private fun process(imageSource: BufferedSource): BufferedSource {
        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (viewer.config.dualPageSplit) {
            val isDoublePage = ImageUtil.isWideImage(imageSource)
            if (isDoublePage) {
                val upperSide = if (viewer.config.dualPageInvert) ImageUtil.Side.LEFT else ImageUtil.Side.RIGHT
                return ImageUtil.splitAndMerge(imageSource, upperSide)
            }
        }

        return imageSource
    }

    private fun rotateDualPage(imageSource: BufferedSource): BufferedSource {
        val isDoublePage = ImageUtil.isWideImage(imageSource)
        return if (isDoublePage) {
            val rotation = if (viewer.config.dualPageRotateToFitInvert) -90f else 90f
            ImageUtil.rotateImage(imageSource, rotation)
        } else {
            imageSource
        }
    }

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        progressContainer.isVisible = false
        initErrorLayout(error)
    }

    /**
     * Called when the image is decoded and going to be displayed.
     */
    private fun onImageDecoded() {
        progressContainer.isVisible = false
        removeErrorLayout()
        if (viewer.activity.viewModel.translateEnabled.value) {
            triggerTranslation()
        }
    }

    /**
     * Creates a new progress bar.
     */
    private fun createProgressIndicator(): ReaderProgressIndicator {
        progressContainer = FrameLayout(context)
        frame.addView(progressContainer, MATCH_PARENT, parentHeight)

        val progress = ReaderProgressIndicator(context).apply {
            updateLayoutParams<FrameLayout.LayoutParams> {
                updateMargins(top = parentHeight / 4)
            }
        }
        progressContainer.addView(progress)
        return progress
    }

    /**
     * Initializes a button to retry pages.
     */
    private fun initErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), frame, true)
            errorLayout?.root?.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, (parentHeight * 0.8).toInt())
            errorLayout?.actionRetry?.setOnClickListener {
                page?.let { it.chapter.pageLoader?.retryPage(it) }
            }
        }

        val imageUrl = page?.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source

                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.let {
            frame.removeView(it.root)
            errorLayout = null
        }
    }
}
