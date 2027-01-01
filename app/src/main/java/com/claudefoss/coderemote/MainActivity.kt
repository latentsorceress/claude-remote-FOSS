package com.claudefoss.coderemote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.speech.RecognizerIntent
import android.webkit.JavascriptInterface
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.claudefoss.coderemote.databinding.ActivityMainBinding

/**
 * This app has no logic of its own beyond loading https://claude.ai/code in a
 * WebView and keeping navigation inside that site. All chat, sessions, and
 * Remote Control behaviour belong entirely to that web app, served by
 * Anthropic. This wrapper adds: persistent login (cookies survive restarts),
 * file upload / download plumbing, camera permission forwarding, a user
 * agent with the WebView-only "; wv)" marker removed (some sites disable
 * camera features specifically for that marker), edge-to-edge inset handling
 * so content isn't drawn under the status/nav bars, and treating any other
 * domain as "open externally" so this never becomes a general-purpose
 * browser.
 *
 * Voice: WebView's sandboxed renderer can't reach the audio HAL on some
 * custom ROMs, so the page's own mic doesn't work. Instead assets/crmic.js
 * (injected into claude.ai pages) adds a mic button on the Code page and
 * redirects the page's own Dictate button; both call [NativeBridge.dictate],
 * which launches Android's speech-recognizer UI and types the result into
 * the message box. No RECORD_AUDIO is needed: the recognizer app holds it.
 *
 * No Google Play Services, Firebase, Play Billing, Play Integrity, or
 * analytics/crash-reporting of any kind are linked into this app.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private val saveLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            fileSaver.onPicked(result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK })
        }
    private val fileSaver: FileSaver by lazy { FileSaver(this) { saveLauncher.launch(it) } }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            if (callback == null) return@registerForActivityResult
            val data = result.data
            if (result.resultCode != Activity.RESULT_OK || data == null) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }
            val uris = mutableListOf<Uri>()
            data.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            }
            data.data?.let { uris.add(it) }
            callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        }

    private val speechLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val text = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                .takeIf { result.resultCode == Activity.RESULT_OK } ?: ""
            binding.webView.evaluateJavascript(
                "window.__crDictated&&window.__crDictated(${org.json.JSONObject.quote(text)})",
                null
            )
        }

    /** Bridge for the injected scripts: crmic.js (dictation) and crsave.js (downloads). */
    private inner class NativeBridge {
        @JavascriptInterface
        fun dictate() {
            DebugLogger.log("ClaudeFossMic", "dictate() called from page")
            runOnUiThread {
                // The bridge is visible to every frame in the WebView; only
                // act while the top-level page is claude.ai.
                if (!isAllowedHost((binding.webView.url ?: "").toUri().host)) return@runOnUiThread
                try {
                    speechLauncher.launch(
                        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                    )
                } catch (_: Exception) {
                    android.widget.Toast.makeText(
                        this@MainActivity, "No speech recognizer installed",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    binding.webView.evaluateJavascript("window.__crDictated&&window.__crDictated('')", null)
                }
            }
        }

        @JavascriptInterface
        fun log(text: String) {
            if (BuildConfig.DEBUG) DebugLogger.log("ClaudeFossMic", text.take(4000))
        }

        // Each call needs the one-time token FileSaver issued for a download,
        // so frames can't write files on their own.
        @JavascriptInterface
        fun saveBegin(token: String, name: String, mimeType: String, disposition: String, size: Double): Boolean =
            fileSaver.begin(token, name, mimeType, disposition, size.toLong())

        @JavascriptInterface
        fun saveChunk(token: String, base64: String): Boolean = fileSaver.chunk(token, base64)

        @JavascriptInterface
        fun saveEnd(token: String) = fileSaver.end(token)

        @JavascriptInterface
        fun saveFailed(token: String, reason: String) = fileSaver.failed(token, reason)
    }

    private val runtimePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            // Whatever the user chose, hand the same decision back to the page by
            // re-deriving it from the OS permission state.
            pendingPermissionRequest?.let { grantOrDenyFromSystemState(it) }
            pendingPermissionRequest = null
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // Refusing is fine: the download goes on, just without notifications.
            fileSaver.held = false
        }

    private fun download(
        page: WebView, url: String, userAgent: String?, disposition: String?, mimeType: String?
    ) {
        // Asked with the first download, when the reason is obvious. Android
        // itself stops showing the question after it was refused twice.
        if (Build.VERSION.SDK_INT >= 33 && !fileSaver.held &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            fileSaver.held = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        fileSaver.download(page, url, userAgent, disposition, mimeType)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fileSaver.restoreState(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Debug builds only: lets Chrome on a USB-connected computer open
        // chrome://inspect and get DevTools into this WebView.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        // Optional on-device log file (debug builds, off by default; see
        // DebugLogger.WRITE_FILE).
        DebugLogger.init(applicationContext)
        DebugLogger.currentFileName()?.let {
            android.widget.Toast.makeText(
                this, "Debug log: Download/$it", android.widget.Toast.LENGTH_LONG
            ).show()
        }

        // Android 15+ forces edge-to-edge drawing (content can extend behind the
        // status/nav bars) regardless of target SDK. Without this, the page's
        // own top content was being drawn underneath the status bar. Padding
        // the root view by the system bar insets keeps everything on screen.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            // With decorFitsSystemWindows(false), windowSoftInputMode="adjustResize"
            // no longer resizes the window for the keyboard on its own — that's
            // only handled automatically pre-edge-to-edge. Padding the bottom by
            // whichever is larger (nav bar vs. keyboard) reproduces the same
            // "push content up above the keyboard" behaviour by hand.
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        val webView = binding.webView
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        // No file:// / content:// access needed: this is a pure web client.
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        // Some sites specifically detect and restrict the generic Android
        // WebView user agent (it carries a "; wv)" marker Chrome itself doesn't
        // send) and disable mic/camera-gated features for it. Stripping just
        // that marker makes this look like an ordinary mobile Chrome browser;
        // nothing else about the UA string changes.
        val defaultUa = settings.userAgentString
        val patchedUa = defaultUa.replace("; wv)", ")")
        settings.userAgentString = patchedUa
        DebugLogger.log("ClaudeFossWebView", "User-Agent: $patchedUa (was: $defaultUa)")

        webView.addJavascriptInterface(NativeBridge(), "CRNative")
        installInjectedShims(webView)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url
                return if (isAllowedHost(url.host)) {
                    false // let the WebView itself load it
                } else {
                    openExternally(url)
                    true
                }
            }

            // If the renderer is killed (e.g. out of memory), recreate the
            // Activity instead of letting the whole app crash.
            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                DebugLogger.log("ClaudeFossWebView", "render process gone, crashed=${detail.didCrash()}")
                recreate()
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                fileSaver.onPageGone()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                binding.progressBar.visibility = View.GONE
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                DebugLogger.log(
                    "ClaudeFossWebView",
                    "onReceivedError mainFrame=${request.isForMainFrame} url=${request.url} " +
                        "code=${error.errorCode} desc=${error.description}"
                )
                if (request.isForMainFrame) {
                    binding.errorView.visibility = View.VISIBLE
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.progressBar.progress = newProgress
                binding.progressBar.visibility =
                    if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = params.createIntent()
                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                DebugLogger.log(
                    "ClaudeFossWebView",
                    "onPermissionRequest origin=${request.origin} resources=${request.resources.joinToString()}"
                )
                // Only ever forward camera, and only after Android's own
                // runtime permission has been granted by the user. No audio:
                // WebView's sandboxed renderer can't reach the audio HAL on
                // at least some custom-ROM builds, so granting RECORD_AUDIO
                // would just enable a mic permission prompt for a feature
                // that can't actually work — see the class doc comment.
                val wanted = request.resources.filter {
                    it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                }
                if (wanted.isEmpty()) {
                    DebugLogger.log("ClaudeFossWebView", "onPermissionRequest: denying, nothing we handle was asked for")
                    request.deny()
                    return
                }
                pendingPermissionRequest = request
                val needed = mutableListOf<String>()
                if (wanted.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
                    !hasPermission(Manifest.permission.CAMERA)
                ) needed += Manifest.permission.CAMERA

                if (needed.isEmpty()) {
                    grantOrDenyFromSystemState(request)
                    pendingPermissionRequest = null
                } else {
                    runtimePermissionLauncher.launch(needed.toTypedArray())
                }
            }

            // Pop-ups (e.g. an auth flow opened via window.open) are loaded in the
            // same WebView rather than spawning a second window.
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(view.context)
                // Without this, a popup window (e.g. a Code session opened via
                // window.open) falls back to the default WebChromeClient, which
                // silently denies every permission request. Reusing this same
                // client gives popups the identical permission/file-chooser/
                // console handling as the main view.
                popup.webChromeClient = this
                installInjectedShims(popup)
                // Files opened in a new window belong to the opening page, so
                // that page is the one asked for the bytes.
                popup.setDownloadListener { url, userAgent, disposition, mimeType, _ ->
                    download(view, url, userAgent, disposition, mimeType)
                }
                popup.webViewClient = object : WebViewClient() {
                    override fun onRenderProcessGone(
                        v: WebView,
                        detail: RenderProcessGoneDetail
                    ): Boolean = true

                    override fun shouldOverrideUrlLoading(
                        v: WebView,
                        request: WebResourceRequest
                    ): Boolean {
                        val url = request.url
                        if (isAllowedHost(url.host)) {
                            view.loadUrl(url.toString())
                        } else {
                            openExternally(url)
                        }
                        return true
                    }
                }
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                window.destroy()
            }

            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                DebugLogger.log(
                    "ClaudeFossWebView",
                    "${message.messageLevel()}: ${message.message()} " +
                        "(${message.sourceId()}:${message.lineNumber()})"
                )
                return true
            }
        }

        webView.setDownloadListener(
            DownloadListener { url, userAgent, disposition, mimeType, _ ->
                download(webView, url, userAgent, disposition, mimeType)
            }
        )

        binding.retryButton.setOnClickListener {
            binding.errorView.visibility = View.GONE
            webView.loadUrl(getString(R.string.home_url))
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        )

        // After a recreate() or process death the Activity gets a saved
        // state; restore the page from it, and fall back to the home page if
        // there is nothing to restore (otherwise the screen stays blank).
        val restored = savedInstanceState?.let { webView.restoreState(it) }
        if (restored == null) {
            webView.loadUrl(getString(R.string.home_url))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.webView.saveState(outState)
        fileSaver.saveState(outState)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        fileSaver.onUserInteraction()
    }

    override fun onResume() {
        super.onResume()
        fileSaver.setResumed(true)
    }

    override fun onPause() {
        super.onPause()
        fileSaver.setResumed(false)
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        super.onDestroy()
        fileSaver.onDestroyed()
        DebugLogger.close()
    }

    // console.error(someError) flattens an Error/plain object to the useless
    // string "[object Object]" by the time it reaches onConsoleMessage.
    // Injecting this before any page script runs (main view and popups both)
    // surfaces the actual name/message/stack instead, without changing real
    // behaviour — the original console.error still runs right after.
    private fun installInjectedShims(target: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        WebViewCompat.addDocumentStartJavaScript(
            target,
            """
            (function() {
                var orig = console.error;
                console.error = function() {
                    try {
                        for (var i = 0; i < arguments.length; i++) {
                            var a = arguments[i];
                            if (a instanceof Error) {
                                orig('ERRDETAIL name=' + a.name + ' message=' + a.message + ' stack=' + a.stack);
                            } else if (a && typeof a === 'object') {
                                try {
                                    orig('ERRDETAIL obj=' + JSON.stringify(a));
                                } catch (e2) {
                                    orig('ERRDETAIL obj=[unserializable] ' + Object.prototype.toString.call(a));
                                }
                            }
                        }
                    } catch (e) {}
                    return orig.apply(console, arguments);
                };
            })();
            """.trimIndent(),
            setOf("*")
        )
        // Hands in-memory files to FileSaver (see assets/crsave.js). All
        // origins, because artifacts run in frames on another domain.
        WebViewCompat.addDocumentStartJavaScript(
            target,
            assets.open("crsave.js").bufferedReader().use { it.readText() },
            setOf("*")
        )
        // Mic button in the message box (see assets/crmic.js).
        WebViewCompat.addDocumentStartJavaScript(
            target,
            assets.open("crmic.js").bufferedReader().use { it.readText() },
            setOf("https://claude.ai")
        )
    }

    private fun isAllowedHost(host: String?): Boolean {
        val suffix = getString(R.string.allowed_host_suffix)
        return host != null && (host == suffix || host.endsWith(".$suffix"))
    }

    private fun openExternally(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
            // No app can handle it; nothing sensible to do, so drop it silently
            // rather than crash.
        }
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun grantOrDenyFromSystemState(request: PermissionRequest) {
        val granted = request.resources.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> hasPermission(Manifest.permission.CAMERA)
                else -> false
            }
        }
        if (granted.isNotEmpty()) {
            DebugLogger.log("ClaudeFossWebView", "WebView permission GRANTED: ${granted.joinToString()}")
            request.grant(granted.toTypedArray())
        } else {
            DebugLogger.log(
                "ClaudeFossWebView",
                "WebView permission DENIED (OS-level permission not held): ${request.resources.joinToString()}"
            )
            request.deny()
        }
    }
}
