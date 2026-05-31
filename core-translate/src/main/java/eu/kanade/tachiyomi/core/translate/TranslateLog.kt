package eu.kanade.tachiyomi.core.translate

import android.util.Log

/**
 * Diagnostic logging for the translate pipeline, compiled out of release
 * builds. The message lambda is only evaluated when [BuildConfig.DEBUG] is
 * true, so the (often large) diagnostic strings cost nothing in production.
 *
 * Use this for verbose/diagnostic output. Genuine errors should still go
 * through [Log.e] / `logcat` so they survive in release builds.
 */
internal inline fun tlog(tag: String, message: () -> String) {
    if (BuildConfig.DEBUG) Log.d(tag, message())
}
