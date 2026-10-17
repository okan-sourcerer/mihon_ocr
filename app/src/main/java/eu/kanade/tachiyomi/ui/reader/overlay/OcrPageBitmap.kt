package eu.kanade.tachiyomi.ui.reader.overlay

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import okio.BufferedSource
import tachiyomi.decoder.ImageDecoder

/**
 * Decode the page bitmap OCR runs on so its pixel grid matches what the viewer
 * displays. [source] must be the *processed* page (after dual-page split /
 * rotate), and [cropBorders] the viewer's setting: the reader decodes through
 * the same native [ImageDecoder], whose border crop shifts the SSIV's source
 * coordinates. Decoding the raw stream instead put every overlay box off by the
 * crop offset (or the other half of a split spread).
 *
 * Falls back to [BitmapFactory] (uncropped) if the native decoder fails.
 */
internal fun decodeOcrBitmap(source: BufferedSource, cropBorders: Boolean): Bitmap? {
    val native = runCatching {
        ImageDecoder.newInstance(source.peek().inputStream(), cropBorders)?.let { decoder ->
            try {
                decoder.decode()
            } finally {
                decoder.recycle()
            }
        }
    }.getOrNull()
    if (native != null) return native
    tlog("TranslateOverlay") { "native decode failed (cropBorders=$cropBorders) → BitmapFactory" }
    return runCatching { BitmapFactory.decodeStream(source.peek().inputStream()) }.getOrNull()
}
