package com.claudefoss.coderemote

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Debug-build-only logger. Lines go to Logcat and, if [WRITE_FILE] is
 * enabled, also to a plain text file in the device's public Downloads
 * folder, so diagnostics are available without a USB cable.
 *
 * A complete no-op in release builds (page console output and URLs are never
 * written to Logcat there). File output uses the MediaStore Downloads
 * collection only, never arbitrary paths.
 */
object DebugLogger {
    private const val LOGCAT_TAG = "ClaudeFossWebView"

    /**
     * Writing the log to a .txt in Downloads is switched off. Flip to true
     * (debug builds only) when you need an on-device log without a cable.
     * Logcat output is unaffected.
     */
    private const val WRITE_FILE = false
    private var writer: OutputStreamWriter? = null
    private var fileName: String? = null

    @Synchronized
    fun init(context: Context) {
        // File output goes through MediaStore.Downloads, which needs API 29+.
        if (!WRITE_FILE || !BuildConfig.DEBUG || writer != null ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        ) return
        try {
            // MediaStore appends an extension matching the declared MIME type,
            // so naming this ".log" would end up as "...log.txt" on disk.
            val name = "claude-foss-debug-" +
                SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) +
                ".txt"
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            val stream = resolver.openOutputStream(uri, "wa") ?: return
            writer = OutputStreamWriter(stream)
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            fileName = name

            log(LOGCAT_TAG, "===== Code Remote (Unofficial) debug log =====")
            log(LOGCAT_TAG, "File: Download/$name")
            log(LOGCAT_TAG, "App version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            log(LOGCAT_TAG, "Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        } catch (e: Exception) {
            Log.e(LOGCAT_TAG, "DebugLogger.init failed", e)
        }
    }

    @Synchronized
    fun log(tag: String, message: String) {
        if (!BuildConfig.DEBUG) return
        Log.d(tag, message)
        val w = writer ?: return
        try {
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            w.write("$ts [$tag] $message\n")
            w.flush()
        } catch (e: Exception) {
            Log.e(LOGCAT_TAG, "DebugLogger.log write failed", e)
        }
    }

    @Synchronized
    fun close() {
        try {
            writer?.flush()
            writer?.close()
        } catch (_: Exception) {
        }
        writer = null
    }

    /** Download/filename.log, or null if logging to file isn't active. */
    fun currentFileName(): String? = fileName
}
