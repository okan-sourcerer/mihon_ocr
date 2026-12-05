package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.PointF
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.core.translate.TranslationEngine
import eu.kanade.tachiyomi.core.translate.TranslationModelNotReadyException
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.overlay.TranslationOverlayView
import eu.kanade.tachiyomi.ui.reader.overlay.decodeOcrBitmap
import eu.kanade.tachiyomi.ui.reader.overlay.tlog
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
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
 * View of the ViewPager that contains a page of a chapter.
 */
@SuppressLint("ViewConstructor")
class PagerPageHolder(
    readerThemedContext: Context,
    val viewer: PagerViewer,
    val page: ReaderPage,
) : ReaderPageImageView(readerThemedContext), ViewPagerAdapter.PositionableView {

    /**
     * Item that identifies this view. Needed by the adapter to not recreate views.
     */
    override val item
        get() = page

    /**
     * Loading progress bar to indicate the current progress.
     */
    private var progressIndicator: ReaderProgressIndicator? = null // = ReaderProgressIndicator(readerThemedContext)

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    private val scope = MainScope()

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    private var translationOverlay: TranslationOverlayView? = null
    private var translationJob: Job? = null

    /**
     * Set after a successful `updateBlocks` call. Used to deduplicate
     * auto-triggers — both `onPageSelected` and `onImageLoaded` will fire
     * for the same page, and ML Kit's repeated runs return inconsistent
     * results. Manual refresh (clears this) is the only way to re-run.
     */
    private var translatedFor: ReaderPage? = null

    /** Size of the bitmap OCR ran on; overlay boxes are in its coordinates. */
    private var ocrBitmapWidth = 0
    private var ocrBitmapHeight = 0

    init {
        loadJob = scope.launch { loadPageAndProcessStatus() }
    }

    /**
     * Decodes the current page bitmap, runs OCR + translation, and posts the
     * results to the [TranslationOverlayView] drawn above the image.
     *
     * Re-decodes from [page]'s stream rather than reading pixels out of the
     * [SubsamplingScaleImageView] because SSIV uses tiled decoding — the full
     * bitmap is not guaranteed to be in memory.
     *
     * @param force when true, runs OCR even if this page already has a
     * successful translation posted. Use for manual refresh or first-time
     * toggle-on. Auto-triggers (onPageSelected, onImageLoaded) should pass
     * false to avoid overwriting good results with inconsistent retries.
     */
    fun triggerTranslation(targetLang: String = "en", force: Boolean = false) {
        if (!force && translatedFor === page) return
        translationJob?.cancel()
        val overlay = ensureOverlay()
        overlay.showLoading()
        val launchedFor = page
        translationJob = scope.launch {
            try {
                val streamFn = page.stream ?: return@launch
                val ssiv = getSubsamplingView() ?: return@launch

                // Decode off the main thread to avoid freezing the UI. OCR the
                // same processed (split/rotated, border-cropped) image the SSIV
                // shows, or the overlay lands in the wrong place.
                val bitmap = withContext(Dispatchers.IO) {
                    runCatching {
                        val source = streamFn().use { process(item, Buffer().readFrom(it), notifySplit = false) }
                        decodeOcrBitmap(context, source, viewer.config.imageCropBorders)
                    }.getOrNull()
                } ?: return@launch
                ocrBitmapWidth = bitmap.width
                ocrBitmapHeight = bitmap.height

                val blocks = try {
                    TranslationEngine.recognizeAndTranslate(
                        bitmap,
                        targetLang,
                        viewer.activity.viewModel.translateSourceLang(),
                    )
                } catch (e: TranslationModelNotReadyException) {
                    viewer.activity.viewModel.notifyTranslateModelMissing(e.sourceLang)
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logcat(LogPriority.WARN, t) { "translate failed" }
                    emptyList()
                }

                if (blocks.isEmpty()) return@launch

                val matrix = ssiv.computeSourceToViewMatrix() ?: run {
                    tlog("TranslateOverlay") {
                        "post-OCR matrix is null — SSIV not ready (isReady=${ssiv.isReady}); " +
                            "${blocks.size} blocks discarded"
                    }
                    return@launch
                }
                overlay.updateBlocks(blocks, bitmap, matrix)
                translatedFor = launchedFor
            } finally {
                overlay.hideLoading()
            }
        }
    }

    fun clearTranslation() {
        translationJob?.cancel()
        translationJob = null
        translatedFor = null
        translationOverlay?.clear()
    }

    private fun ensureOverlay(): TranslationOverlayView {
        return translationOverlay ?: TranslationOverlayView(context).also {
            translationOverlay = it
            addView(
                it,
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
    }

    /**
     * Map OCR-bitmap coordinates to view coordinates. Scales by the OCR bitmap's
     * own size rather than the SSIV's source size, so a bitmap decoded at a
     * different resolution than the displayed one still lines up.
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
     * Called when this view is detached from the window. Unsubscribes any active subscription.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loadJob?.cancel()
        loadJob = null
        translationJob?.cancel()
        translationJob = null
        translationOverlay?.clear()
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(context)
            addView(progressIndicator)
        }
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
    private suspend fun loadPageAndProcessStatus() {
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
                            progressIndicator?.setProgress(value)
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
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading.
     */
    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        progressIndicator?.setProgress(0)

        val streamFn = page.stream ?: return

        try {
            val buffer = withContext(Dispatchers.IO) { streamFn().use { Buffer().readFrom(it) } }
            // Splitting, merging and sampling the background decode the image, which is CPU work
            val (source, isAnimated, background) = withContext(Dispatchers.Default) {
                val source = process(item, buffer)
                val isAnimated = ImageUtil.isAnimatedAndSupported(source)
                val background = if (!isAnimated && viewer.config.automaticBackground) {
                    ImageUtil.chooseBackground(context, source.peek().inputStream())
                } else {
                    null
                }
                Triple(source, isAnimated, background)
            }
            withContext(Dispatchers.Main) {
                setImage(
                    source,
                    isAnimated,
                    Config(
                        zoomDuration = viewer.config.doubleTapAnimDuration,
                        minimumScaleType = viewer.config.imageScaleType,
                        cropBorders = viewer.config.imageCropBorders,
                        zoomStartPosition = viewer.config.imageZoomType,
                        landscapeZoom = viewer.config.landscapeZoom,
                    ),
                )
                if (!isAnimated) {
                    pageBackground = background
                }
                removeErrorLayout()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withContext(Dispatchers.Main) {
                setError(e)
            }
        }
    }

    /**
     * @param notifySplit false for a re-process (translation OCR) of a page that
     * was already displayed, so a double page isn't announced as split twice.
     */
    private fun process(page: ReaderPage, imageSource: BufferedSource, notifySplit: Boolean = true): BufferedSource {
        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (!viewer.config.dualPageSplit) {
            return imageSource
        }

        if (page is InsertPage) {
            return splitInHalf(imageSource)
        }

        val isDoublePage = ImageUtil.isWideImage(imageSource)
        if (!isDoublePage) {
            return imageSource
        }

        if (notifySplit) onPageSplit(page)

        return splitInHalf(imageSource)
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

    private fun splitInHalf(imageSource: BufferedSource): BufferedSource {
        var side = when {
            viewer is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.RIGHT
            viewer !is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.LEFT
            viewer is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.LEFT
            viewer !is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.RIGHT
            else -> error("We should choose a side!")
        }

        if (viewer.config.dualPageInvert) {
            side = when (side) {
                ImageUtil.Side.RIGHT -> ImageUtil.Side.LEFT
                ImageUtil.Side.LEFT -> ImageUtil.Side.RIGHT
            }
        }

        return ImageUtil.splitInHalf(imageSource, side)
    }

    private fun onPageSplit(page: ReaderPage) {
        val newPage = InsertPage(page)
        viewer.onPageSplit(page, newPage)
    }

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        progressIndicator?.hide()
        showErrorLayout(error)
    }

    override fun onImageLoaded() {
        super.onImageLoaded()
        progressIndicator?.hide()
        // If translate is on and we either never triggered (page wasn't ready
        // when the user arrived) or our previous trigger no-op'd on null
        // stream, fire it now that the bitmap is genuinely available.
        if (viewer.activity.viewModel.translateEnabled.value) {
            triggerTranslation()
        }
    }

    /**
     * Called when an image fails to decode.
     */
    override fun onImageLoadError(error: Throwable?) {
        super.onImageLoadError(error)
        setError(error)
    }

    /**
     * Called when an image is zoomed in/out.
     */
    override fun onScaleChanged(newScale: Float) {
        super.onScaleChanged(newScale)
        viewer.activity.hideMenu()
        // Keep the translation overlay aligned while zooming. Unlike webtoon
        // (where the whole list scales uniformly), the pager zooms the page's own
        // SSIV, so its source→view matrix changes — re-map the overlay to it.
        // setMatrix only re-maps existing items, so this is a no-op pre-OCR.
        remapOverlay()
    }

    override fun onCenterChanged() {
        super.onCenterChanged()
        // Panning a zoomed page moves the image under a stationary overlay.
        remapOverlay()
    }

    private fun remapOverlay() {
        val overlay = translationOverlay ?: return
        val matrix = getSubsamplingView()?.computeSourceToViewMatrix() ?: return
        overlay.setMatrix(matrix)
    }

    private fun showErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), this, true)
            errorLayout?.actionRetry?.viewer = viewer
            errorLayout?.actionRetry?.setOnClickListener {
                page.chapter.pageLoader?.retryPage(page)
            }
        }

        val imageUrl = page.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.viewer = viewer
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source

                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        errorLayout?.root?.isVisible = true
        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.root?.isVisible = false
        errorLayout = null
    }
}
