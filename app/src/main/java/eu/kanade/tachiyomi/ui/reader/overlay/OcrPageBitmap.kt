package eu.kanade.tachiyomi.ui.reader.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.davemorrissey.labs.subscaleview.decoder.Decoder
import okio.BufferedSource

/**
 * Decode the page bitmap OCR runs on so its pixel grid matches what the viewer
 * displays. [source] must be the *processed* page (after dual-page split /
 * rotate), and [cropBorders] whether the view showing it crops borders: the
 * subsampling view crops inside its own [Decoder], which shifts its source
 * coordinates, so decoding through that same decoder lands on the same grid.
 * Decoding the raw stream instead put every overlay box off by the crop offset
 * (or the other half of a split spread).
 *
 * Falls back to [BitmapFactory] (uncropped) if that decoder fails.
 */
internal fun decodeOcrBitmap(context: Context, source: BufferedSource, cropBorders: Boolean): Bitmap? {
    val decoded = runCatching {
        val decoder = Decoder(cropBorders)
        try {
            val size = decoder.init(context) { source.peek().inputStream() }
            decoder.decodeRegion(Rect(0, 0, size.x, size.y), 1)
        } finally {
            decoder.recycle()
        }
    }.getOrNull()
    if (decoded != null) return decoded
    tlog("TranslateOverlay") { "region decode failed (cropBorders=$cropBorders) → BitmapFactory" }
    return runCatching { BitmapFactory.decodeStream(source.peek().inputStream()) }.getOrNull()
}
