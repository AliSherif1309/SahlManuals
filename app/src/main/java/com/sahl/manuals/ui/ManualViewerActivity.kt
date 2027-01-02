package com.sahl.manuals.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.sahl.manuals.R
import com.sahl.manuals.data.ManualBookmark
import com.sahl.manuals.data.ManualPrefs
import com.sahl.manuals.databinding.ActivityManualViewerBinding
import com.sahl.manuals.server.LocalManualServer
import com.sahl.manuals.server.ManualServerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class ManualViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityManualViewerBinding
    private lateinit var prefs: ManualPrefs

    private lateinit var manualId: String
    private lateinit var manualTitle: String
    private lateinit var zipUriString: String
    private lateinit var entryPath: String
    private var resumePath: String? = null
    private var pendingFindQuery: String? = null

    private var serverPort: Int = -1
    private var homeUrl: String = ""
    private var defaultUserAgent: String = ""
    private var isDesktopView: Boolean = false
    private var isFullscreenReading: Boolean = false

    private var customVideoView: View? = null
    private var customVideoCallback: WebChromeClient.CustomViewCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityManualViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = ManualPrefs(this)
        manualId = intent.getStringExtra(EXTRA_MANUAL_ID) ?: ""
        manualTitle = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.app_name)
        zipUriString = intent.getStringExtra(EXTRA_ZIP_URI) ?: ""
        entryPath = intent.getStringExtra(EXTRA_ENTRY_PATH) ?: ""
        resumePath = intent.getStringExtra(EXTRA_RESUME_PATH)
        pendingFindQuery = intent.getStringExtra(EXTRA_INITIAL_FIND_QUERY)?.takeIf { it.isNotBlank() }

        if (zipUriString.isBlank() || entryPath.isBlank()) {
            Toast.makeText(this, R.string.error_open_manual, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        applyWindowInsets()
        setupToolbar()
        setupFindBar()
        setupWebView()
        setupBackNavigation()

        binding.exitFullscreenFab.setOnClickListener {
            setFullscreenReading(false)
        }

        startServerAndLoad()
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.viewerRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.viewerAppBar.updatePadding(
                top = if (isFullscreenReading) 0 else bars.top,
                left = bars.left,
                right = bars.right
            )
            binding.manualWebView.updatePadding(
                left = bars.left,
                right = bars.right,
                bottom = if (ime.bottom > 0) ime.bottom else (if (isFullscreenReading) 0 else bars.bottom)
            )
            binding.exitFullscreenFab.updatePadding(bottom = 0)
            val params = binding.exitFullscreenFab.layoutParams as? android.view.ViewGroup.MarginLayoutParams
            if (params != null) {
                val baseMargin = (16 * resources.displayMetrics.density).toInt()
                params.bottomMargin = baseMargin + bars.bottom
                params.rightMargin = baseMargin + bars.right
                binding.exitFullscreenFab.layoutParams = params
            }
            insets
        }
    }

    private fun setupToolbar() {
        binding.viewerToolbar.title = manualTitle
        binding.viewerToolbar.setNavigationOnClickListener {
            finish()
        }
        binding.viewerToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_bookmark -> {
                    handleBookmarkClick()
                    true
                }
                R.id.action_copy_citation -> {
                    copyFsrCitation()
                    true
                }
                R.id.action_home -> {
                    if (homeUrl.isNotBlank()) {
                        binding.manualWebView.loadUrl(homeUrl)
                        prefs.setLastVisitedPath(manualId, null)
                    }
                    true
                }
                R.id.action_find -> {
                    toggleFindBar(show = binding.findBar.visibility != View.VISIBLE)
                    true
                }
                R.id.action_desktop_view -> {
                    isDesktopView = !isDesktopView
                    item.isChecked = isDesktopView
                    applyDesktopViewMode()
                    true
                }
                R.id.action_fullscreen -> {
                    setFullscreenReading(!isFullscreenReading)
                    item.isChecked = isFullscreenReading
                    true
                }
                R.id.action_reload -> {
                    binding.manualWebView.reload()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupFindBar() {
        binding.findEditText.doAfterTextChanged { text ->
            val query = text?.toString().orEmpty()
            if (query.isEmpty()) {
                binding.manualWebView.clearMatches()
                binding.findCountText.setText(R.string.find_count_zero)
            } else {
                binding.manualWebView.findAllAsync(query)
            }
        }

        binding.findEditText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                binding.manualWebView.findNext(true)
                true
            } else {
                false
            }
        }

        binding.findPrevButton.setOnClickListener {
            binding.manualWebView.findNext(false)
        }
        binding.findNextButton.setOnClickListener {
            binding.manualWebView.findNext(true)
        }
        binding.findCloseButton.setOnClickListener {
            toggleFindBar(show = false)
        }
    }

    private fun toggleFindBar(show: Boolean) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        if (show) {
            binding.findBar.visibility = View.VISIBLE
            binding.findEditText.requestFocus()
            imm?.showSoftInput(binding.findEditText, InputMethodManager.SHOW_IMPLICIT)
        } else {
            binding.findBar.visibility = View.GONE
            binding.findEditText.text?.clear()
            binding.manualWebView.clearMatches()
            binding.findCountText.setText(R.string.find_count_zero)
            imm?.hideSoftInputFromWindow(binding.findEditText.windowToken, 0)
        }
    }

    private fun applyDesktopViewMode() {
        val settings = binding.manualWebView.settings
        if (isDesktopView) {
            settings.userAgentString = DESKTOP_USER_AGENT
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.textZoom = 85
        } else {
            settings.userAgentString = defaultUserAgent
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.textZoom = 100
        }
        binding.manualWebView.reload()
    }

    private fun setFullscreenReading(enabled: Boolean) {
        isFullscreenReading = enabled
        val controller = WindowCompat.getInsetsController(window, binding.viewerRoot)
        if (enabled) {
            binding.viewerAppBar.visibility = View.GONE
            binding.exitFullscreenFab.visibility = View.VISIBLE
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            binding.viewerAppBar.visibility = View.VISIBLE
            binding.exitFullscreenFab.visibility = View.GONE
            binding.viewerToolbar.menu.findItem(R.id.action_fullscreen)?.isChecked = false
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(binding.viewerRoot)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.manualWebView
        val settings = webView.settings
        defaultUserAgent = settings.userAgentString

        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.setSupportMultipleWindows(true)
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        webView.setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            if (isDoneCounting) {
                binding.findCountText.text = if (numberOfMatches == 0) {
                    getString(R.string.find_count_zero)
                } else {
                    getString(R.string.find_count_format, activeMatchOrdinal + 1, numberOfMatches)
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return handleTargetUrl(request.url.toString())
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                updateBookmarkIcon()
                val query = pendingFindQuery
                if (!query.isNullOrBlank()) {
                    pendingFindQuery = null
                    binding.findBar.visibility = View.VISIBLE
                    binding.findEditText.setText(query)
                    binding.findEditText.setSelection(query.length)
                    binding.manualWebView.findAllAsync(query)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                updateBookmarkIcon()
            }
        }

        webView.setDownloadListener { url, _, _, mimeType, _ ->
            val parsed = try {
                Uri.parse(url)
            } catch (_: Exception) {
                null
            } ?: return@setDownloadListener
            val scheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = parsed.host?.lowercase(Locale.ROOT).orEmpty()
            val isLocalServer = (scheme == "http" && host == "127.0.0.1" && parsed.port == serverPort)
            val isPdf = mimeType.equals("application/pdf", ignoreCase = true) ||
                parsed.encodedPath.orEmpty().lowercase(Locale.ROOT).endsWith(".pdf")

            if (isLocalServer && isPdf) {
                val relativePath = extractRelativePathFromUrl(parsed.encodedPath.orEmpty())
                if (relativePath != null) {
                    extractAndOpenPdf(relativePath)
                }
            } else if (scheme == "http" || scheme == "https") {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, parsed))
                } catch (_: ActivityNotFoundException) {
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress in 1..99) {
                    binding.pageProgress.visibility = View.VISIBLE
                    binding.pageProgress.progress = newProgress
                } else {
                    binding.pageProgress.visibility = View.GONE
                }
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                // Capture target="_blank" URL using a temporary WebView and route through our handler
                val dummy = WebView(this@ManualViewerActivity)
                dummy.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        dummyView: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        val target = request.url.toString()
                        val handled = handleTargetUrl(target)
                        if (!handled) {
                            binding.manualWebView.loadUrl(target)
                        }
                        dummyView.destroy()
                        return true
                    }
                }
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = dummy
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customVideoView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customVideoView = view
                customVideoCallback = callback
                binding.fullscreenVideoContainer.addView(view)
                binding.fullscreenVideoContainer.visibility = View.VISIBLE
                binding.viewerContent.visibility = View.GONE
                val controller = WindowCompat.getInsetsController(window, binding.viewerRoot)
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }

            override fun onHideCustomView() {
                exitCustomVideoView()
            }
        }
    }

    private fun exitCustomVideoView() {
        val videoView = customVideoView ?: return
        binding.fullscreenVideoContainer.removeView(videoView)
        binding.fullscreenVideoContainer.visibility = View.GONE
        binding.viewerContent.visibility = View.VISIBLE
        customVideoView = null
        customVideoCallback?.onCustomViewHidden()
        customVideoCallback = null
        if (!isFullscreenReading) {
            WindowCompat.getInsetsController(window, binding.viewerRoot)
                .show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun handleTargetUrl(url: String): Boolean {
        val parsed = try {
            Uri.parse(url)
        } catch (_: Exception) {
            return false
        }
        val scheme = parsed.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = parsed.host?.lowercase(Locale.ROOT).orEmpty()

        val isLocalServer = (scheme == "http" && host == "127.0.0.1" && parsed.port == serverPort)
        if (isLocalServer) {
            val path = parsed.encodedPath.orEmpty()
            if (path.lowercase(Locale.ROOT).endsWith(".pdf")) {
                val relativePath = extractRelativePathFromUrl(path)
                if (relativePath != null) {
                    extractAndOpenPdf(relativePath)
                    return true
                }
            }
            return false
        }

        if (scheme == "http" || scheme == "https" || scheme == "mailto" || scheme == "tel") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, parsed))
            } catch (_: ActivityNotFoundException) {
            }
            return true
        }

        return false
    }

    private fun extractRelativePathFromUrl(encodedPath: String): String? {
        val prefix = "/m/"
        if (!encodedPath.startsWith(prefix)) return null
        val afterPrefix = encodedPath.substring(prefix.length)
        val slash = afterPrefix.indexOf('/')
        if (slash <= 0) return null
        val rawRelative = afterPrefix.substring(slash + 1)
        val decoded = LocalManualServer.percentDecodeUtf8(rawRelative)
        return LocalManualServer.normalizeRelativePath(decoded)
    }

    private fun extractAndOpenPdf(relativePath: String) {
        Toast.makeText(this, R.string.extracting_pdf, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val pdfFile = withContext(Dispatchers.IO) {
                try {
                    ManualServerManager.extractEntryToPdfCache(
                        this@ManualViewerActivity,
                        manualId,
                        relativePath
                    )
                } catch (_: Exception) {
                    null
                }
            }

            if (pdfFile == null || !pdfFile.exists()) {
                Toast.makeText(this@ManualViewerActivity, R.string.error_open_pdf, Toast.LENGTH_LONG).show()
                return@launch
            }

            try {
                val contentUri = FileProvider.getUriForFile(
                    this@ManualViewerActivity,
                    "$packageName.fileprovider",
                    pdfFile
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(contentUri, "application/pdf")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this@ManualViewerActivity, R.string.no_pdf_viewer, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                Toast.makeText(this@ManualViewerActivity, R.string.error_open_pdf, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.findBar.visibility == View.VISIBLE -> toggleFindBar(show = false)
                    customVideoView != null -> exitCustomVideoView()
                    binding.manualWebView.canGoBack() -> binding.manualWebView.goBack()
                    else -> finish()
                }
            }
        })
    }

    private fun startServerAndLoad() {
        binding.pageProgress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val srv = withContext(Dispatchers.IO) {
                try {
                    ManualServerManager.activateManual(this@ManualViewerActivity, manualId, zipUriString)
                } catch (_: Exception) {
                    null
                }
            }

            if (srv == null) {
                Toast.makeText(this@ManualViewerActivity, R.string.error_open_manual, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }

            serverPort = srv.port
            homeUrl = srv.buildUrl(manualId, entryPath)

            val savedResume = resumePath
            val initialUrl = if (!savedResume.isNullOrBlank()) {
                "${srv.baseUrl}/m/${LocalManualServer.encodePathSegment(manualId)}/$savedResume"
            } else {
                homeUrl
            }
            binding.manualWebView.loadUrl(initialUrl)
        }
    }

    override fun onPause() {
        super.onPause()
        saveCurrentRelativeUrl()
        binding.manualWebView.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.manualWebView.onResume()
    }

    private fun currentRelativePath(): String? {
        if (serverPort <= 0) return null
        val currentUrl = binding.manualWebView.url ?: return null
        val expectedPrefix = "http://127.0.0.1:$serverPort/m/${LocalManualServer.encodePathSegment(manualId)}/"
        if (currentUrl.startsWith(expectedPrefix)) {
            return currentUrl.substring(expectedPrefix.length).takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun currentPageTitle(): String {
        val raw = binding.manualWebView.title?.trim().orEmpty()
        return if (raw.isNotBlank() && !raw.startsWith("http://127.0.0.1")) {
            raw
        } else {
            currentRelativePath()?.substringAfterLast('/')?.substringBeforeLast('.')?.replace('_', ' ')
                ?: manualTitle
        }
    }

    private fun updateBookmarkIcon() {
        val item = binding.viewerToolbar.menu.findItem(R.id.action_bookmark) ?: return
        val rel = currentRelativePath() ?: resumePath ?: entryPath
        val bookmarked = prefs.isBookmarked(manualId, rel)
        item.setIcon(if (bookmarked) R.drawable.ic_star_filled else R.drawable.ic_star_outline)
        item.setTitle(if (bookmarked) R.string.action_bookmark_remove else R.string.action_bookmark)
    }

    private fun handleBookmarkClick() {
        val rel = currentRelativePath() ?: resumePath ?: entryPath
        val existing = prefs.getBookmark(manualId, rel)
        if (existing != null) {
            showBookmarkNoteDialog(existing)
        } else {
            val created = ManualBookmark(
                manualId = manualId,
                manualTitle = manualTitle,
                zipUriString = zipUriString,
                entryPath = entryPath,
                pagePath = rel,
                pageTitle = currentPageTitle(),
            )
            prefs.saveBookmark(created)
            updateBookmarkIcon()
            Snackbar.make(binding.viewerRoot, R.string.bookmark_added, Snackbar.LENGTH_LONG)
                .setAction(R.string.bookmark_add_note) {
                    showBookmarkNoteDialog(created)
                }
                .show()
        }
    }

    private fun showBookmarkNoteDialog(bookmark: ManualBookmark) {
        val noteInput = EditText(this).apply {
            hint = getString(R.string.bookmark_note_hint)
            setText(bookmark.note)
            setSelection(text.length)
            setSingleLine(false)
            maxLines = 4
        }
        val container = FrameLayout(this).apply {
            val padH = (20 * resources.displayMetrics.density).toInt()
            val padV = (8 * resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, 0)
            addView(noteInput)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.bookmark_dialog_title)
            .setMessage("${bookmark.pageTitle}\n${bookmark.pagePath}")
            .setView(container)
            .setPositiveButton(R.string.bookmark_save) { _, _ ->
                prefs.saveBookmark(
                    bookmark.copy(
                        note = noteInput.text?.toString()?.trim().orEmpty(),
                        pageTitle = bookmark.pageTitle.ifBlank { currentPageTitle() },
                    )
                )
                updateBookmarkIcon()
                Toast.makeText(this, R.string.bookmark_updated, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.bookmark_delete) { _, _ ->
                prefs.removeBookmark(bookmark.manualId, bookmark.pagePath)
                updateBookmarkIcon()
                Toast.makeText(this, R.string.bookmark_removed, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.bookmark_cancel, null)
            .show()
    }

    private fun copyFsrCitation() {
        val rel = currentRelativePath() ?: resumePath ?: entryPath
        val pageTitle = currentPageTitle()
        val citation = "$manualTitle — $pageTitle ($rel)"
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("FSR Citation", citation))
        Toast.makeText(this, R.string.citation_copied, Toast.LENGTH_SHORT).show()
    }

    private fun saveCurrentRelativeUrl() {
        val rel = currentRelativePath() ?: return
        prefs.setLastVisitedPath(manualId, rel)
    }

    override fun onDestroy() {
        binding.manualWebView.apply {
            stopLoading()
            destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MANUAL_ID = "extra_manual_id"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_ZIP_URI = "extra_zip_uri"
        const val EXTRA_ENTRY_PATH = "extra_entry_path"
        const val EXTRA_RESUME_PATH = "extra_resume_path"
        const val EXTRA_INITIAL_FIND_QUERY = "extra_initial_find_query"

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }
}
