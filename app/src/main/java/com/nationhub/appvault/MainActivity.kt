package com.nationhub.appvault

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.webkit.DownloadListener
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var loadingPanel: LinearLayout
    private lateinit var errorPanel: LinearLayout
    private lateinit var pageProgress: ProgressBar
    private lateinit var downloadManager: DownloadManager
    private data class DownloadTask(
        val extension: String,
        val expectedSha256: String = "",
        val expectedPackageName: String = "",
        val expectedVersionCode: Long = 0L
    )
    private val downloadTasks = java.util.concurrent.ConcurrentHashMap<Long, DownloadTask>()
    private var pageHasError = false
    private var nativeProgressPanel: LinearLayout? = null
    private var nativeProgressBar: ProgressBar? = null
    private var nativeProgressLabel: TextView? = null
    private var activeDownloadId: Long = -1L
    private var downloadProgressThread: Thread? = null
    @Volatile private var progressStatus = "idle"
    @Volatile private var progressReceived = 0L
    @Volatile private var progressTotal = 0L

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val completedId = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: return
            val task = downloadTasks.remove(completedId) ?: return
            val extension = task.extension
            val uri = downloadManager.getUriForDownloadedFile(completedId) ?: run {
                Toast.makeText(this@MainActivity, "Download failed. Please try again.", Toast.LENGTH_LONG).show()
                return
            }
            val lowerName = extension.lowercase()
            if (lowerName == "aab") {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("AAB conversion required")
                    .setMessage("Android App Bundle (.aab) files cannot be installed directly. Nationestore must first convert this bundle into installable APK files using Google's bundletool on a trusted build server. This file has not been installed.")
                    .setPositiveButton("OK", null).show()
            } else if (lowerName in listOf("xapk", "apks", "apkm")) {
                AndroidPackageInstaller.scanAndInstall(this@MainActivity, uri) { message ->
                    runOnUiThread {
                        AlertDialog.Builder(this@MainActivity).setTitle("Nationestore Security Shield")
                            .setMessage(message)
                            .setPositiveButton("Continue") { _, _ -> AndroidPackageInstaller.installArchive(this@MainActivity, uri) }
                            .setNegativeButton("Cancel", null).show()
                    }
                }
            } else {
                ApkSecurityScanner.scan(this@MainActivity, uri) { report ->
                    val failures = mutableListOf<String>()
                    if (!report.isInstallAllowed) failures += report.summary
                    if (task.expectedSha256.isNotBlank() && !report.sha256.equals(task.expectedSha256, ignoreCase = true)) {
                        failures += "SHA-256 fingerprint does not match Nationestore Shield."
                    }
                    if (task.expectedPackageName.isNotBlank() && report.packageName != task.expectedPackageName) {
                        failures += "The APK package identity does not match the store listing."
                    }
                    if (task.expectedVersionCode > 0 && report.versionCode != task.expectedVersionCode) {
                        failures += "The APK version code does not match the selected release."
                    }
                    runOnUiThread {
                        if (failures.isNotEmpty()) {
                            reportDownloadProgress("failed", progressReceived, progressTotal)
                            AlertDialog.Builder(this@MainActivity).setTitle("Nationestore Shield blocked installation")
                                .setMessage((failures + report.summary).distinct().joinToString("\n\n"))
                                .setPositiveButton("OK", null).show()
                        } else {
                            reportDownloadProgress("completed", progressReceived, progressTotal)
                            Toast.makeText(this@MainActivity, "Shield checks passed. Opening the Android installer.", Toast.LENGTH_SHORT).show()
                            openAndroidInstaller(uri)
                        }
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(9, 17, 31)
        window.navigationBarColor = Color.rgb(9, 17, 31)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = 0

        downloadManager = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        buildInterface()
        configureWebView()

        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        androidx.core.content.ContextCompat.registerReceiver(
            this, downloadReceiver, filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            loadStore()
        }
    }

    private fun buildInterface() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(9, 17, 31)) }
        webView = WebView(this).apply { visibility = View.INVISIBLE }
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))

        pageProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        root.addView(pageProgress, FrameLayout.LayoutParams(-1, dp(3), Gravity.TOP))

        loadingPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            setBackgroundColor(Color.rgb(9, 17, 31))
        }
        val brand = TextView(this).apply {
            text = "NATIONESTORE"
            textSize = 27f
            setTextColor(Color.WHITE)
            letterSpacing = 0.16f
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Discover. Download. Enjoy."
            textSize = 14f
            setTextColor(Color.rgb(177, 190, 209))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(28))
        }
        val spinner = ProgressBar(this).apply { isIndeterminate = true }
        loadingPanel.addView(brand)
        loadingPanel.addView(subtitle)
        loadingPanel.addView(spinner, LinearLayout.LayoutParams(dp(34), dp(34)))
        root.addView(loadingPanel, FrameLayout.LayoutParams(-1, -1))

        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(30), dp(30), dp(30), dp(30))
            setBackgroundColor(Color.rgb(9, 17, 31))
            visibility = View.GONE
        }
        val errorTitle = TextView(this).apply {
            text = "You’re offline or the store can’t be reached"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val errorMessage = TextView(this).apply {
            text = "Check your internet connection, then try again."
            textSize = 14f
            setTextColor(Color.rgb(177, 190, 209))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(22))
        }
        val retry = Button(this).apply {
            text = "Try again"
            setOnClickListener { loadStore() }
        }
        errorPanel.addView(errorTitle)
        errorPanel.addView(errorMessage)
        errorPanel.addView(retry)
        root.addView(errorPanel, FrameLayout.LayoutParams(-1, -1))

        val progressPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(9, 17, 31))
            setPadding(dp(20), dp(12), dp(20), dp(12))
            visibility = View.GONE
        }
        val progressLabel = TextView(this).apply {
            text = "Downloading · 0% · 0.0 MB"
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        progressPanel.addView(progressLabel)
        progressPanel.addView(progressBar)
        nativeProgressPanel = progressPanel
        nativeProgressLabel = progressLabel
        nativeProgressBar = progressBar
        root.addView(progressPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun configureWebView() {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.loadsImagesAutomatically = true
        webView.settings.javaScriptCanOpenWindowsAutomatically = false
        webView.settings.setSupportMultipleWindows(false)
        webView.settings.allowFileAccess = false
        webView.settings.allowContentAccess = true
        webView.addJavascriptInterface(StoreBridge(), "NationestoreAndroid")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                pageHasError = false
                showLoading()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                hideBase44BadgeInNativeApp()
                if (!pageHasError) {
                    loadingPanel.visibility = View.GONE
                    errorPanel.visibility = View.GONE
                    webView.visibility = View.VISIBLE
                    pageProgress.visibility = View.GONE
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                if (request?.isForMainFrame == true) showError()
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    pageProgress.visibility = View.VISIBLE
                    pageProgress.progress = newProgress
                } else {
                    pageProgress.visibility = View.GONE
                }
            }
        }
        webView.setDownloadListener(DownloadListener { url, _, contentDisposition, mimeType, _ ->
            val path = Uri.parse(url).path.orEmpty().lowercase()
            val disposition = contentDisposition.orEmpty().lowercase()
            val extension = when {
                ".xapk" in path || "xapk" in disposition || "/xapk/" in path -> "xapk"
                ".apks" in path || "apks" in disposition -> "apks"
                ".apkm" in path || "apkm" in disposition -> "apkm"
                ".aab" in path || "aab" in disposition -> "aab"
                else -> "apk"
            }
            if (extension in listOf("apk", "xapk", "apks", "apkm", "aab")) enqueueApkDownload(url, contentDisposition, extension)
            else Toast.makeText(this, "Unsupported download format.", Toast.LENGTH_SHORT).show()
        })
    }

    /**
     * Hides only the Base44 promotional badge inside the Android WebView.
     * This does not modify the website itself or remove other site content.
     */
    private fun hideBase44BadgeInNativeApp() {
        val script = """
            (function() {
              function hideBadge() {
                var pattern = /(?:made|built|powered)\s+with\s+base44/i;
                var nodes = document.querySelectorAll('a,button,div,span,[role="link"]');
                nodes.forEach(function(node) {
                  var text = (node.innerText || node.textContent || '').trim();
                  if (!text || text.length > 100 || !pattern.test(text)) return;
                  var target = node;
                  for (var i = 0; i < 4 && target.parentElement; i++) {
                    var style = window.getComputedStyle(target);
                    var rect = target.getBoundingClientRect();
                    if (style.position === 'fixed' || /badge|branding|watermark/i.test((target.className || '') + ' ' + (target.id || ''))) break;
                    if (rect.width > 360 || rect.height > 100) break;
                    target = target.parentElement;
                  }
                  target.style.setProperty('display', 'none', 'important');
                  target.setAttribute('aria-hidden', 'true');
                });
              }
              hideBadge();
              if (!window.__nationestoreBadgeObserver) {
                window.__nationestoreBadgeObserver = new MutationObserver(hideBadge);
                window.__nationestoreBadgeObserver.observe(document.documentElement, { childList: true, subtree: true });
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    private fun loadStore() {
        val appUrl = BuildConfig.APPVAULT_BASE_URL
        if (appUrl.contains("REPLACE-WITH-PUBLISHED")) {
            showError()
            Toast.makeText(this, "The published Nationestore website URL still needs to be connected.", Toast.LENGTH_LONG).show()
            return
        }
        pageHasError = false
        showLoading()
        webView.loadUrl(appUrl)
    }

    private fun showLoading() {
        errorPanel.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        loadingPanel.visibility = View.VISIBLE
    }

    private fun showError() {
        pageHasError = true
        loadingPanel.visibility = View.GONE
        webView.visibility = View.GONE
        pageProgress.visibility = View.GONE
        errorPanel.visibility = View.VISIBLE
    }

    private fun enqueueApkDownload(
        url: String,
        contentDisposition: String?,
        extension: String,
        requestedFileName: String? = null,
        expectedSha256: String = "",
        expectedPackageName: String = "",
        expectedVersionCode: Long = 0L
    ) {
        val parsed = Uri.parse(url)
        if (parsed.scheme != "https") {
            Toast.makeText(this, "For safety, app downloads must use a secure HTTPS link.", Toast.LENGTH_LONG).show()
            return
        }
        val safeRequestedName = requestedFileName.orEmpty().replace(Regex("[^a-zA-Z0-9._-]"), "-").take(120)
        val fileName = if (safeRequestedName.endsWith(".$extension", ignoreCase = true)) safeRequestedName else "nationestore-${System.currentTimeMillis()}.$extension"
        val request = DownloadManager.Request(parsed)
            .setTitle("Nationestore app download")
            .setDescription("Downloading app package for security checks")
            .setMimeType(if (extension == "apk") "application/vnd.android.package-archive" else "application/octet-stream")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, fileName)
        val downloadId = downloadManager.enqueue(request)
        downloadTasks[downloadId] = DownloadTask(extension, expectedSha256, expectedPackageName, expectedVersionCode)
        startDownloadProgress(downloadId)
        Toast.makeText(this, "Download started. You’ll be asked to review the security check before installation.", Toast.LENGTH_LONG).show()
    }

    /** Shows the download percentage in the app and reports it to the website inside the WebView. */
    private fun startDownloadProgress(id: Long) {
        activeDownloadId = id
        runOnUiThread {
            nativeProgressPanel?.visibility = View.VISIBLE
            nativeProgressBar?.progress = 0
            nativeProgressLabel?.text = "Downloading \u00b7 0% \u00b7 0.0 MB"
        }
        reportDownloadProgress("downloading", 0, 0)
        downloadProgressThread?.interrupt()
        downloadProgressThread = Thread {
            try {
                while (activeDownloadId == id) {
                    var finished = false
                    val cursor = downloadManager.query(DownloadManager.Query().setFilterById(id))
                    if (cursor != null) {
                        if (cursor.moveToFirst()) {
                            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                            val received = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                            val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                            val percent = if (total > 0) ((received * 100) / total).toInt().coerceIn(0, 100) else 0
                            when (status) {
                                DownloadManager.STATUS_SUCCESSFUL -> {
                                    finished = true
                                    reportDownloadProgress("completed", received, total)
                                    runOnUiThread {
                                        nativeProgressBar?.progress = 100
                                        nativeProgressLabel?.text = "Download complete \u00b7 100% \u00b7 ${mbLabel(received)}"
                                    }
                                    Thread.sleep(1500)
                                    runOnUiThread { nativeProgressPanel?.visibility = View.GONE }
                                }
                                DownloadManager.STATUS_FAILED -> {
                                    finished = true
                                    reportDownloadProgress("failed", received, total)
                                    runOnUiThread { nativeProgressLabel?.text = "Download failed" }
                                    Thread.sleep(2000)
                                    runOnUiThread { nativeProgressPanel?.visibility = View.GONE }
                                }
                                else -> {
                                    runOnUiThread {
                                        nativeProgressBar?.progress = percent
                                        nativeProgressLabel?.text = "Downloading \u00b7 $percent% \u00b7 ${mbLabel(received)} of ${mbLabel(total)}"
                                    }
                                    reportDownloadProgress("downloading", received, total)
                                }
                            }
                        }
                        cursor.close()
                    }
                    if (finished) break
                    Thread.sleep(400)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun mbLabel(bytes: Long): String {
        if (bytes <= 0) return "unknown size"
        return String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun reportDownloadProgress(status: String, received: Long, total: Long) {
        progressStatus = status
        progressReceived = received
        progressTotal = total
        val percent = if (total > 0) ((received * 100) / total).toInt().coerceIn(0, 100) else 0
        val script = "window.NationestoreDownload&&window.NationestoreDownload.onProgress&&window.NationestoreDownload.onProgress({status:'$status',received:$received,total:$total,percent:$percent});"
        runOnUiThread { if (::webView.isInitialized) webView.evaluateJavascript(script, null) }
    }

    /** Methods the Nationestore page inside the WebView calls. */
    inner class StoreBridge {
        @android.webkit.JavascriptInterface
        fun downloadApk(url: String, fileName: String): Boolean {
            if (!url.startsWith("https://")) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "For safety, app downloads must use a secure HTTPS link.", Toast.LENGTH_LONG).show()
                }
                return false
            }
            val lower = fileName.lowercase()
            val extension = when {
                lower.endsWith(".xapk") -> "xapk"
                lower.endsWith(".apks") -> "apks"
                lower.endsWith(".apkm") -> "apkm"
                lower.endsWith(".aab") -> "aab"
                else -> "apk"
            }
            runOnUiThread { enqueueApkDownload(url, null, extension) }
            return true
        }

        @android.webkit.JavascriptInterface
        fun installApk(payload: String): Boolean {
            return try {
                val data = JSONObject(payload)
                val url = data.optString("url")
                val parsed = Uri.parse(url)
                val allowedHost = Uri.parse(BuildConfig.APPVAULT_BASE_URL).host
                val fileName = data.optString("fileName", "nationestore.apk")
                val sha256 = data.optString("sha256")
                val packageName = data.optString("packageName")
                val versionCode = data.optLong("versionCode", 0L)
                val hashIsValid = sha256.isBlank() || sha256.matches(Regex("(?i)^[a-f0-9]{64}$"))
                if (parsed.scheme != "https" || parsed.host != allowedHost ||
                    !parsed.path.orEmpty().startsWith("/api/public-routes/apk/") ||
                    !hashIsValid || packageName.isBlank()
                ) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "The APK download request failed Nationestore's security checks.", Toast.LENGTH_LONG).show()
                    }
                    false
                } else {
                    runOnUiThread {
                        enqueueApkDownload(url, null, "apk", fileName, sha256, packageName, versionCode)
                    }
                    true
                }
            } catch (_: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Invalid secure install request.", Toast.LENGTH_LONG).show()
                }
                false
            }
        }

        @android.webkit.JavascriptInterface
        fun getDownloadProgress(): String {
            val percent = if (progressTotal > 0) ((progressReceived * 100) / progressTotal).toInt().coerceIn(0, 100) else 0
            return "{\"status\":\"" + progressStatus + "\",\"received\":" + progressReceived +
                ",\"total\":" + progressTotal + ",\"percent\":" + percent + "}"
        }
    }

    private fun openAndroidInstaller(uri: Uri) {
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (installIntent.resolveActivity(packageManager) != null) startActivity(installIntent)
        else Toast.makeText(this, "Android package installer is unavailable on this device.", Toast.LENGTH_LONG).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Deprecated in Android API 33")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        try { unregisterReceiver(downloadReceiver) } catch (_: IllegalArgumentException) { }
        downloadProgressThread?.interrupt()
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }
}
