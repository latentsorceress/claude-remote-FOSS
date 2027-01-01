package com.claudefoss.coderemote

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.WebView
import android.widget.Toast
import androidx.core.net.toUri
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/**
 * Saves downloads started by the page, letting the user choose where each one
 * goes with Android's own file picker (which also needs no storage permission).
 *
 * blob: URLs exist only inside the page, so assets/crsave.js sends their bytes
 * over the JavaScript bridge. claude.ai's own files are fetched by the page
 * too, so the login applies. Everything else on https is fetched here.
 *
 * Success and failure both show a message, so a download never fails silently.
 * [DownloadNotifier] shows progress and lets the user open the finished file.
 */
class FileSaver(context: Context, private val openPicker: (Intent) -> Unit) {

    private val app = context.applicationContext
    private val cache = File(app.cacheDir, "downloads")
    private val main = Handler(Looper.getMainLooper())
    private val requests = ConcurrentHashMap<String, Request>()

    private class Request(
        val url: String,
        val userAgent: String?,
        val disposition: String?,
        val mimeType: String?,
        val requestedAt: Long
    ) {
        @Volatile var target: Target? = null
        @Volatile var failed = false
    }

    /** When the user last touched the page; see [Target.requestedAt]. */
    private var lastTouch = 0L

    fun onUserInteraction() {
        lastTouch = SystemClock.elapsedRealtime()
    }

    /** Must be called on the main thread, from the WebView's download listener. */
    fun download(
        page: WebView, url: String, userAgent: String?, disposition: String?, mimeType: String?
    ) {
        val request = Request(url, userAgent, disposition, mimeType, lastTouch)
        // Say something if the picker can't open straight away, so the tap
        // doesn't look ignored.
        main.postDelayed({
            if (!pickerOpen && resumed && (request.target?.let { it in active && it.destination == null } ?: !request.failed)) {
                report("Preparing download…")
            }
        }, 700)
        val sameSite = url.toUri().let { it.scheme == "https" && it.host == (page.url ?: "").toUri().host }
        when {
            url.startsWith("blob:") || sameSite -> askPage(page, request)
            url.startsWith("data:") -> page.evaluateJavascript(
                "window.__crName?window.__crName(${JSONObject.quote(url)}):''"
            ) { quoted ->
                val name = runCatching { org.json.JSONArray("[$quoted]").getString(0) }.getOrDefault("")
                thread { saveDataUrl(request, name) }
            }
            url.startsWith("https:") -> thread { saveHttps(request) }
            else -> report("Can't download this kind of link")
        }
    }

    private fun askPage(page: WebView, request: Request) {
        val token = UUID.randomUUID().toString()
        requests[token] = request
        page.evaluateJavascript(
            "window.__crSave&&window.__crSave('$token',${JSONObject.quote(request.url)})", null
        )
        if (request.url.startsWith("blob:")) {
            // No frame recognised the blob: say so instead of doing nothing.
            main.postDelayed({
                val waiting = synchronized(request) { request.target == null }
                if (waiting && requests.remove(token) != null) reportFailure("Download failed: file no longer available")
            }, 5000)
        }
    }

    // --- Called from crsave.js on the WebView's bridge thread ---

    fun begin(token: String, name: String, mimeType: String, disposition: String, size: Long): Boolean {
        val request = requests[token] ?: return false
        synchronized(request) {
            if (request.target != null) return false
            return try {
                request.target = open(request, name, mimeType, disposition, size, fromPage = true)
                true
            } catch (e: Exception) {
                requests.remove(token)
                fail(e)
                false
            }
        }
    }

    fun chunk(token: String, base64: String): Boolean {
        val target = requests[token]?.target ?: return false
        return try {
            target.write(Base64.decode(base64, Base64.DEFAULT))
            true
        } catch (e: Exception) {
            requests.remove(token)
            abandon(target)
            fail(e)
            false
        }
    }

    fun end(token: String) {
        val target = requests.remove(token)?.target ?: return
        finish(target)
    }

    fun failed(token: String, reason: String) {
        val request = requests.remove(token) ?: return
        request.failed = true
        DebugLogger.log(TAG, "page could not read the file: $reason")
        val target = request.target
        target?.let { abandon(it) }
        // The page's fetch can be refused (e.g. a redirect to a storage host);
        // a direct request may still work.
        if (target == null && request.url.startsWith("https:")) thread { saveHttps(request) }
        else reportFailure("Download failed")
    }

    // --- Direct downloads ---

    private fun saveDataUrl(request: Request, name: String) {
        var target: Target? = null
        try {
            val comma = request.url.indexOf(',')
            if (comma < 0) throw IOException("bad data URL")
            val header = request.url.substring(5, comma)
            val body = Uri.decode(request.url.substring(comma + 1))
            val bytes = if (header.endsWith(";base64")) Base64.decode(body, Base64.DEFAULT) else body.toByteArray()
            target = open(request, name, header.substringBefore(';'), "", bytes.size.toLong())
            target.write(bytes)
            finish(target)
        } catch (e: Exception) {
            target?.let { abandon(it) }
            fail(e)
        }
    }

    private fun saveHttps(request: Request) {
        var target: Target? = null
        var connection: HttpURLConnection? = null
        try {
            var url = URL(request.url)
            var hops = 0
            while (true) {
                // Redirects are followed by hand so each host only ever gets
                // its own cookies, never claude.ai's session.
                if (url.protocol != "https") throw IOException("not https")
                val c = url.openConnection() as HttpURLConnection
                connection = c
                c.instanceFollowRedirects = false
                c.connectTimeout = 15000
                c.readTimeout = 30000
                request.userAgent?.let { c.setRequestProperty("User-Agent", it) }
                CookieManager.getInstance().getCookie(url.toString())?.let { c.setRequestProperty("Cookie", it) }
                val code = c.responseCode
                val location = c.getHeaderField("Location")
                if (code in 300..399 && location != null) {
                    if (++hops > 10) throw IOException("too many redirects")
                    url = URL(url, location)
                    c.disconnect()
                    continue
                }
                if (code != 200) throw IOException("HTTP $code")
                val type = c.contentType?.substringBefore(';')?.trim() ?: request.mimeType
                target = open(request, "", type.orEmpty(), c.getHeaderField("Content-Disposition").orEmpty(), c.contentLengthLong)
                c.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        target.write(buffer, n)
                    }
                }
                finish(target)
                return
            }
        } catch (e: Exception) {
            // If it was already given up on, that has been reported.
            if (target?.discarded != true) {
                target?.let { abandon(it) }
                fail(e)
            }
        } finally {
            connection?.disconnect()
        }
    }

    // --- Writing the file ---

    /**
     * A download being collected in the app's cache. The user is asked where
     * to put it as soon as its name is certain, while it is still arriving.
     */
    private class Target(
        val file: File,
        var name: String,
        val mimeType: String,
        /** Last touch before the download: everything a run of taps starts shares it, roughly. */
        val requestedAt: Long,
        /** Size in bytes, or 0 if not known. */
        val total: Long,
        /** Sent by the page, so it ends with the page. */
        val fromPage: Boolean
    ) {
        @Volatile var received = 0L
        /** Uptime, which stands still while the device sleeps. */
        @Volatile var lastReceivedAt = SystemClock.uptimeMillis()
        @Volatile var discarded = false

        /** The name before any correction, used to recognise repeats. */
        val originalName = name
        private val stream: OutputStream = file.outputStream()
        private val digest = MessageDigest.getInstance("SHA-256")
        var hash = ""

        // Main thread only.
        var complete = false
        var destination: Uri? = null

        fun write(bytes: ByteArray, size: Int = bytes.size) {
            stream.write(bytes, 0, size)
            digest.update(bytes, 0, size)
            received += size
            lastReceivedAt = SystemClock.uptimeMillis()
        }

        fun close() {
            stream.close()
            hash = digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun discard() {
            discarded = true
            runCatching { stream.close() }
            file.delete()
        }
    }

    /**
     * The name comes from the link, then the server, then the address. The
     * declared type is only used when none of those has an extension: servers
     * often call an APK "text/plain". (URLUtil.guessFileName trusts the type
     * instead, and renames app.apk to app.txt.)
     */
    private fun open(
        request: Request, linkName: String, declaredType: String, disposition: String,
        size: Long, fromPage: Boolean = false
    ): Target {
        val type = declaredType.substringBefore(';').trim()
            .ifEmpty { request.mimeType.orEmpty() }.ifEmpty { "application/octet-stream" }
        val name = linkName
            .ifBlank { nameFromDisposition(disposition) }
            .ifBlank { nameFromDisposition(request.disposition.orEmpty()) }
            .ifBlank { nameFromUrl(request.url) }
            .ifBlank { "claude-${System.currentTimeMillis()}" }
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trimStart('.').takeLast(120).ifBlank { "download" }
        cache.mkdirs()
        val target = Target(
            File(cache, UUID.randomUUID().toString()), name, type, request.requestedAt,
            size.coerceAtLeast(0), fromPage
        )
        main.post {
            active.add(target)
            scheduleProgress()
            askNext()
        }
        return target
    }

    private fun nameFromDisposition(header: String): String {
        Regex("filename\\*\\s*=\\s*[^']*'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(header)
            ?.let { return Uri.decode(it.groupValues[1].trim()) }
        val match = Regex("filename\\s*=\\s*(?:\"([^\"]*)\"|([^;]+))", RegexOption.IGNORE_CASE).find(header)
            ?: return ""
        return match.groupValues[1].ifEmpty { match.groupValues[2].trim() }
    }

    /** A file name in the address, or "" if nothing there looks like one. */
    private fun nameFromUrl(url: String): String {
        if (!url.startsWith("https:")) return ""
        val uri = url.toUri()
        val candidates = listOf("filename", "file_name", "name", "path").map { uri.getQueryParameter(it) } +
            uri.lastPathSegment
        return candidates.filterNotNull().map { it.substringAfterLast('/') }
            .firstOrNull { it.matches(Regex(".+\\.[A-Za-z0-9]{1,10}")) }.orEmpty()
    }

    /** The extension the file's own bytes call for, or null if not recognised. */
    private fun extensionFromContent(file: File): String? {
        val head = ByteArray(12)
        val size = file.inputStream().use { it.read(head) }
        if (size < 4) return null
        val text = String(head, 0, size, Charsets.ISO_8859_1)
        return when {
            text.startsWith("PK\u0003\u0004") -> {
                val isApk = runCatching {
                    ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null }
                }.getOrDefault(false)
                if (isApk) "apk" else "zip"
            }
            text.startsWith("\u0089PNG") -> "png"
            text.startsWith("\u00FF\u00D8\u00FF") -> "jpg"
            text.startsWith("GIF8") -> "gif"
            text.startsWith("RIFF") && text.endsWith("WEBP") -> "webp"
            text.startsWith("%PDF") -> "pdf"
            else -> null
        }
    }

    private fun extensionOf(name: String) = name.substringAfterLast('.', "").lowercase()

    /** Whether the content is needed to settle the name. */
    private fun isNameCertain(name: String) = extensionOf(name) !in listOf("", "txt", "bin")

    /** Adds a missing extension, and corrects .txt/.bin on a file that is clearly something else. */
    private fun finalName(target: Target): String {
        val name = target.name
        if (isNameCertain(name)) return name
        val current = extensionOf(name)
        val actual = extensionFromContent(target.file)
        if (actual != null) {
            val stem = if (current.isEmpty()) name else name.substringBeforeLast('.')
            return if (stem.endsWith(".$actual", ignoreCase = true)) stem else "$stem.$actual"
        }
        if (current.isNotEmpty()) return name
        return MimeTypeMap.getSingleton().getExtensionFromMimeType(target.mimeType)?.let { "$name.$it" } ?: name
    }

    private fun finish(target: Target) {
        try {
            target.close()
            val name = finalName(target)
            main.post { onComplete(target, name) }
        } catch (e: Exception) {
            abandon(target)
            fail(e)
        }
    }

    // --- Asking where to save (main thread only) ---

    private class Answered(val target: Target, val at: Long)

    /** Every download not yet saved, oldest first. */
    private val active = mutableListOf<Target>()
    private val answered = ArrayDeque<Answered>()
    private var asking: Target? = null
    private var pickerOpen = false
    @Volatile private var resumed = false

    /** Set while another dialog is up, so the picker doesn't open on top of it. */
    var held = false
        set(value) {
            field = value
            if (!value) askNext()
        }

    /** Android only lets a visible app open the picker, so wait until it is. */
    fun setResumed(value: Boolean) {
        resumed = value
        if (value) {
            DownloadNotifier.cancelWaiting(app)
            askNext()
        }
    }

    // --- Progress notification (main thread only) ---

    /** Files on their way from the cache to the chosen place. */
    private val saving = mutableListOf<Target>()
    private val progressTick = Runnable { updateProgress() }

    // The first update is delayed too, so a small file doesn't flash by.
    private fun scheduleProgress() {
        main.removeCallbacks(progressTick)
        main.postDelayed(progressTick, 500)
    }

    private fun updateProgress() {
        // A page can stop sending without a word, e.g. when a frame is removed.
        val now = SystemClock.uptimeMillis()
        interrupt(active.filter { it.fromPage && !it.complete && now - it.lastReceivedAt > STALLED_MS })
        // Not shown: cancelled in the picker, waiting for an answer, or
        // possibly a repeat of one that is shown. (One that has a place counts
        // as dealt with, so it would look like a repeat of itself.)
        val shown = active.filter {
            !it.complete && it.destination != Uri.EMPTY && (it.destination != null || isRepeat(it) == Repeat.NO)
        } + saving
        DownloadNotifier.progress(app, this, shown.map { DownloadNotifier.Item(it.name, it.received, it.total) })
        if (active.any { !it.complete } || saving.isNotEmpty()) scheduleProgress()
    }

    /** The page was left or reloaded: whatever it was still sending has stopped. */
    fun onPageGone() = interrupt(active.filter { it.fromPage && !it.complete })

    /** The Activity is gone, and with it the page and the chance to ask where to save. */
    fun onDestroyed() =
        interrupt(active.filter { !it.complete && (it.fromPage || it.destination == null) })

    private fun interrupt(targets: List<Target>) {
        if (targets.isEmpty()) return
        requests.values.removeAll { it.target in targets }
        targets.forEach { abandon(it) }
        // One the user already cancelled is nobody's loss.
        if (targets.any { it.destination != Uri.EMPTY }) reportFailure("Download interrupted, please try again")
    }

    private fun onComplete(target: Target, name: String) {
        if (target.discarded) return
        target.name = name
        target.complete = true
        if (target.destination != null) save(target) else askNext()
    }

    /** The download failed; the caller reports it. */
    private fun abandon(target: Target) {
        target.discard()
        main.post {
            active.remove(target)
            // Its content is unknown, so nothing can be a repeat of it.
            answered.removeAll { it.target === target }
            target.destination?.let { deleteDocument(it) }
            askNext()
        }
    }

    private enum class Repeat { YES, NO, UNKNOWN }

    /**
     * Tapping again while a file is on its way starts it again, and asking
     * once per tap looks like a save screen that won't close. A download is a
     * repeat if it was requested before an identical one was dealt with.
     */
    private fun isRepeat(target: Target): Repeat {
        val earlier = active.takeWhile { it !== target }
            .filter { it.originalName == target.originalName }
            .map { it.hash }
        val dealtWith = answered
            .filter { it.target.originalName == target.originalName && it.at > target.requestedAt }
            .map { it.target.hash }
        val hashes = earlier + dealtWith
        return when {
            hashes.isEmpty() -> Repeat.NO
            target.complete && target.hash in hashes -> Repeat.YES
            !target.complete || "" in hashes -> Repeat.UNKNOWN
            else -> Repeat.NO
        }
    }

    private fun askNext() {
        for (target in active.filter { it !== asking && it.destination == null }) {
            if (isRepeat(target) == Repeat.YES) {
                active.remove(target)
                target.discard()
            }
        }
        if (!resumed && !pickerOpen) {
            active.firstOrNull { it.complete && it.destination == null }
                ?.let { DownloadNotifier.waiting(app, it.name) }
        }
        if (!resumed || held || pickerOpen) return
        val next = active.firstOrNull {
            it.destination == null && (it.complete || isNameCertain(it.name)) && isRepeat(it) == Repeat.NO
        } ?: return
        asking = next
        pickerOpen = true
        // The picker adds an extension when the type doesn't match the name
        // ("a.png.txt"), so the type has to follow the name.
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extensionOf(next.name))
            ?: "application/octet-stream"
        try {
            openPicker(
                Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(type)
                    .putExtra(Intent.EXTRA_TITLE, next.name)
            )
        } catch (e: Exception) {
            asking = null
            pickerOpen = false
            active.remove(next)
            next.discard()
            fail(e)
            askNext()
        }
    }

    /** The chosen place, or null if the user backed out. */
    fun onPicked(uri: Uri?) {
        // Without this the right to use the file ends with the Activity: it
        // couldn't be written, removed after a failure, or opened later.
        if (uri != null) runCatching { app.contentResolver.takePersistableUriPermission(uri, READ_WRITE) }
        restored?.let { (file, name) ->
            restored = null
            pickerOpen = false
            if (uri == null) file.delete() else thread { copyTo(file, uri, name) }
            return
        }
        val target = asking
        asking = null
        pickerOpen = false
        if (target != null && target in active) {
            answered.add(Answered(target, SystemClock.elapsedRealtime()))
            if (answered.size > 20) answered.removeFirst()
        }
        when {
            target == null || target !in active -> {
                // It failed, or the app was restarted, while the picker was open.
                if (uri != null) {
                    deleteDocument(uri)
                    if (target == null) report("Download interrupted, please try again")
                }
            }
            // Keep receiving a cancelled file: its hash identifies repeats.
            uri == null -> if (target.complete) {
                active.remove(target)
                target.discard()
            } else target.destination = Uri.EMPTY
            else -> {
                target.destination = uri
                if (target.complete) save(target) else report("Downloading ${target.name}…")
            }
        }
        askNext()
    }

    private fun save(target: Target) {
        active.remove(target)
        val uri = target.destination
        if (uri == null || uri == Uri.EMPTY) target.discard()
        else {
            saving.add(target)
            scheduleProgress()
            thread {
                copyTo(target.file, uri, target.name)
                main.post {
                    saving.remove(target)
                    updateProgress()
                }
            }
        }
        askNext()
    }

    private fun deleteDocument(uri: Uri) {
        if (uri == Uri.EMPTY) return
        thread {
            runCatching { DocumentsContract.deleteDocument(app.contentResolver, uri) }
            runCatching { app.contentResolver.releasePersistableUriPermission(uri, READ_WRITE) }
        }
    }

    private fun copyTo(file: File, uri: Uri, name: String) {
        val resolver = app.contentResolver
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("could not open the file")
            out.use { o -> file.inputStream().use { it.copyTo(o) } }
            // The name may have been changed in the picker.
            val saved = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull()
            // Reading stays allowed, for the notification.
            runCatching {
                resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            val finalName = saved ?: name
            report("Saved $finalName")
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extensionOf(finalName))
                ?: runCatching { resolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
            DownloadNotifier.finished(app, finalName, uri, type)
        } catch (e: Exception) {
            deleteDocument(uri)
            fail(e)
        } finally {
            file.delete()
        }
    }

    /** The app can be killed while the picker is open; keep a file that had fully arrived. */
    fun saveState(out: Bundle) {
        out.putBoolean(STATE_ASKING, pickerOpen)
        asking?.takeIf { it.complete }?.let { out.putStringArray(STATE, arrayOf(it.file.path, it.name)) }
    }

    private var restored: Pair<File, String>? = null

    fun restoreState(state: Bundle?) {
        pickerOpen = state?.getBoolean(STATE_ASKING) == true
        restored = state?.getStringArray(STATE)?.let { File(it[0]) to it[1] }
        DownloadNotifier.clearStale(app)
        // Anything else is left over from a run that was killed.
        cache.listFiles()?.filter { it != restored?.first }?.forEach { it.delete() }
    }

    private fun fail(e: Exception) {
        DebugLogger.log(TAG, "download failed: $e")
        reportFailure("Download failed: ${e.message ?: e.javaClass.simpleName}")
    }

    /** A message on screen is easily missed from another app, so leave a notification there. */
    private fun reportFailure(text: String) {
        report(text)
        if (!resumed) DownloadNotifier.failed(app, text)
    }

    private fun report(text: String) {
        DebugLogger.log(TAG, text)
        main.post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }
    }

    private companion object {
        const val TAG = "ClaudeFossSave"
        const val READ_WRITE =
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        const val STALLED_MS = 120_000L
        const val STATE = "downloads"
        const val STATE_ASKING = "downloads_asking"
    }
}
