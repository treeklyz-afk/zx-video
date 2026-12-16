package com.zx.video

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var loadingContainer: LinearLayout
    private lateinit var loadingText: TextView
    private lateinit var logPreview: TextView
    private lateinit var retryBtn: Button
    private var starting = false
    private var pendingDownload: (() -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var loggerDialog: AlertDialog? = null
    private var loggerText: TextView? = null

    companion object {
        private const val REQUEST_WRITE_STORAGE = 9021
        private const val TAG = "ZX_APP"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        loadingContainer = findViewById(R.id.loadingContainer)
        loadingText = findViewById(R.id.loadingText)
        logPreview = findViewById(R.id.logPreview)
        retryBtn = findViewById(R.id.retryBtn)

        setupWebView()
        retryBtn.setOnClickListener { startEngineAndLoad() }
        findViewById<Button>(R.id.loadingLogsBtn).setOnClickListener { showLoggerScreen() }
        findViewById<Button>(R.id.floatingLogsBtn).setOnClickListener { showLoggerScreen() }
        logPreview.text = ZxRunner.getLogs(this).takeLast(900)

        startEngineAndLoad()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                ZxRunner.log(this@MainActivity, "WebView page finished: ${url ?: "(unknown URL)"}")
                loadingContainer.visibility = View.GONE
                webView.visibility = View.VISIBLE
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val message = "WebView main-frame error ${error?.errorCode}: ${error?.description} URL=${request.url}"
                    ZxRunner.log(this@MainActivity, message)
                    loadingText.text = "Dashboard load error: ${error?.description ?: "unknown error"}"
                    logPreview.text = ZxRunner.getLogs(this@MainActivity).takeLast(900)
                    loadingContainer.visibility = View.VISIBLE
                    retryBtn.text = "Reload Dashboard"
                    retryBtn.visibility = View.VISIBLE
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: android.webkit.WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) {
                    ZxRunner.log(this@MainActivity, "Dashboard HTTP ${errorResponse?.statusCode} ${errorResponse?.reasonPhrase} at ${request.url}")
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage?): Boolean {
                val entry = "WebView console ${message?.messageLevel()}: ${message?.message()} @ ${message?.sourceId()}:${message?.lineNumber()}"
                ZxRunner.log(this@MainActivity, entry)
                Log.d("ZX_WEB", entry)
                return true
            }
        }

        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val safeName = guessed.replace(Regex("[^\\p{L}\\p{N}._() -]"), "_").trim().ifBlank { "ZXVideo-download" }
            val redactedUrl = try { Uri.parse(url).buildUpon().clearQuery().fragment(null).build().toString() } catch (_: Exception) { "(invalid URL)" }
            ZxRunner.log(this, "Download requested: name=$safeName mime=$mimeType url=$redactedUrl")
            queueVideoDownload(url, userAgent, mimeType, safeName)
        })
    }

    private fun startEngineAndLoad() {
        if (starting) return
        starting = true
        retryBtn.isEnabled = false
        retryBtn.visibility = View.GONE
        loadingContainer.visibility = View.VISIBLE
        webView.visibility = View.INVISIBLE
        loadingText.text = "Starting embedded ZX engine...\nThis can take up to 90 seconds on first launch."
        logPreview.text = ZxRunner.getLogs(this).takeLast(900)

        Thread({
            val ok = ZxRunner.start(this) { line ->
                mainHandler.post {
                    logPreview.text = ZxRunner.getLogs(this).takeLast(900)
                    loggerText?.text = ZxRunner.getLogs(this).takeLast(180_000)
                    if (!okToUpdate()) return@post
                    if (line.contains("Readiness probe")) loadingText.text = "Starting engine...\n${line.substringAfter("] ", line).take(100)}"
                }
            }
            mainHandler.post {
                starting = false
                retryBtn.isEnabled = true
                if (ok) {
                    ZxRunner.log(this, "Loading dashboard at ${ZxRunner.BASE_URL}")
                    loadingText.text = "Engine ready. Loading dashboard..."
                    webView.loadUrl(ZxRunner.BASE_URL)
                } else {
                    val reason = ZxRunner.lastError.ifBlank { "See the engine log for the last status." }
                    loadingText.text = "ZX engine failed to start.\n$reason"
                    logPreview.text = ZxRunner.getLogs(this).takeLast(1200)
                    retryBtn.text = "Retry Start"
                    retryBtn.visibility = View.VISIBLE
                }
            }
        }, "zx-startup").start()
    }

    private fun okToUpdate(): Boolean = !isFinishing && !isDestroyed

    private fun showLoggerScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            setBackgroundColor(0xFF090B14.toInt())
        }
        val title = TextView(this).apply {
            text = "ZX ENGINE LOGS"
            textSize = 20f
            setTextColor(0xFFB996FF.toInt())
            setPadding(0, 0, 0, dp(6))
        }
        val subtitle = TextView(this).apply {
            text = "App-private log file: files/zx-engine.log"
            textSize = 12f
            setTextColor(0xFF9BA7C2.toInt())
            setPadding(0, 0, 0, dp(10))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFF111522.toInt())
        }
        val body = TextView(this).apply {
            text = ZxRunner.getLogs(this@MainActivity).ifBlank { "No logs yet. Tap Retry Start to collect startup diagnostics." }
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(0xFFE1E6F2.toInt())
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        loggerText = body
        scroll.addView(body, ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        fun addAction(label: String, action: () -> Unit) {
            val button = Button(this).apply {
                text = label
                textSize = 11f
                setTextColor(0xFFFFFFFF.toInt())
                backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF503C7A.toInt())
                setOnClickListener { action() }
            }
            buttons.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        }
        addAction("Copy") {
            val logs = ZxRunner.getLogs(this)
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("ZX engine logs", logs))
            Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
        }
        addAction("Share") {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "ZX Video engine diagnostics")
                putExtra(Intent.EXTRA_TEXT, ZxRunner.getLogs(this@MainActivity).takeLast(100_000))
            }
            startActivity(Intent.createChooser(share, "Share ZX engine logs"))
        }
        addAction("Clear") {
            ZxRunner.clearLogs(this)
            body.text = ZxRunner.getLogs(this).ifBlank { "Logs cleared." }
            logPreview.text = body.text.takeLast(900)
        }
        addAction("Refresh") {
            body.text = ZxRunner.getLogs(this).ifBlank { "No logs yet." }
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        root.addView(title)
        root.addView(subtitle)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buttons)
        val dialog = AlertDialog.Builder(this)
            .setView(root)
            .setNegativeButton("Close", null)
            .create()
        loggerDialog = dialog
        dialog.setOnDismissListener {
            loggerDialog = null
            loggerText = null
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun queueVideoDownload(url: String, userAgent: String, mimeType: String?, fileName: String) {
        if (android.os.Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = { enqueueVideoDownload(url, userAgent, mimeType, fileName) }
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_WRITE_STORAGE)
            return
        }
        enqueueVideoDownload(url, userAgent, mimeType, fileName)
    }

    private fun enqueueVideoDownload(url: String, userAgent: String, mimeType: String?, fileName: String) {
        try {
            val uri = Uri.parse(url)
            val request = DownloadManager.Request(uri)
            mimeType?.let { request.setMimeType(it) }
            if (userAgent.isNotBlank()) request.addRequestHeader("User-Agent", userAgent)
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let {
                request.addRequestHeader("Cookie", it)
            }
            request.setTitle(fileName)
            request.setDescription("ZX Video download")
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            request.setAllowedOverMetered(true)
            request.setAllowedOverRoaming(false)
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "ZXVideo/$fileName")
            val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = manager.enqueue(request)
            ZxRunner.log(this, "DownloadManager queued id=$id file=Downloads/ZXVideo/$fileName")
            Toast.makeText(this, "Download started: $fileName", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            ZxRunner.log(this, "Download enqueue failed: ${e.javaClass.name}: ${e.message ?: "no detail"}")
            Log.e(TAG, "Download enqueue failed", e)
            Toast.makeText(this, "Download failed: ${e.localizedMessage ?: e.javaClass.simpleName}. Open Logs for details.", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated by Android; retained for API 24-28 storage permission flow")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_WRITE_STORAGE) {
            val action = pendingDownload
            pendingDownload = null
            if (grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                ZxRunner.log(this, "Legacy shared-storage permission granted for Downloads")
                action?.invoke()
            } else {
                ZxRunner.log(this, "Legacy shared-storage permission denied; download was not queued")
                Toast.makeText(this, "Storage permission is needed to save in Downloads.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        if (this::webView.isInitialized) webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (this::webView.isInitialized) webView.onResume()
    }

    override fun onDestroy() {
        loggerDialog?.dismiss()
        if (this::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        ZxRunner.stop(this)
        super.onDestroy()
    }
}
