package eu.kanade.tachiyomi.ui.reader.overlay

import android.util.Log
import eu.kanade.tachiyomi.BuildConfig

/**
 * Diagnostic logging for the reader translate overlay / triggers, compiled out
 * of release builds. The message lambda is only evaluated when
 * [BuildConfig.DEBUG] is true, so diagnostic strings cost nothing in
 * production. Genuine errors should still go through `logcat` / [Log.e].
 */
internal inline fun tlog(tag: String, message: () -> String) {
    if (BuildConfig.DEBUG) Log.d(tag, message())
}
